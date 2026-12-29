package com.sonicpulse.music.player

import com.metrolist.innertubex.sabr.ExperimentalSabrApi
import com.metrolist.innertubex.sabr.SabrAudioStream
import com.metrolist.innertubex.sabr.SabrBootstrap
import com.metrolist.innertubex.sabr.SabrChunk
import com.metrolist.innertubex.sabr.SabrFailureKind
import com.metrolist.innertubex.sabr.SabrProtocolException
import com.metrolist.innertubex.sabr.SabrVideoStream
import com.metrolist.innertubex.sabr.findSabrProtocolException
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalSabrApi::class)
fun sabrAudioPlaybackChunks(
    httpClient: HttpClient,
    bootstrap: SabrBootstrap,
    playbackPositionMs: (() -> Long)?,
    initialPlayerTimeMs: Long,
    tokenSupplier: (suspend () -> ByteArray?)? = null,
    onAttestationPending: (() -> Unit)? = null,
): Flow<SabrChunk> = flow {
    val tokenAvailable = AtomicBoolean(bootstrap.poToken?.isNotEmpty() == true)
    val trackedSupplier = tokenSupplier?.let { supplier ->
        suspend {
            supplier()?.also { if (it.isNotEmpty() && it.size <= 16 * 1024) tokenAvailable.set(true) }
        }
    }
    emitAll(
        SabrAudioStream(
            httpClient = httpClient,
            bootstrap = bootstrap,
            maxRequestsWithoutProgress = 3,
            playbackPositionMs = playbackPositionMs,
            requestRetryDelay = { delay(it) },
            initialPlayerTimeMs = initialPlayerTimeMs,
            tokenSupplier = trackedSupplier,
        ).chunks().catch { error ->
            if (tokenAvailable.get() && error is SabrProtocolException && error.kind == SabrFailureKind.ATTESTATION_REQUIRED) {
                onAttestationPending?.invoke()
            }
            throw error
        }
    )
}

@OptIn(ExperimentalSabrApi::class)
fun sabrVideoPlaybackChunks(
    httpClient: HttpClient,
    bootstrap: SabrBootstrap,
    playbackPositionMs: (() -> Unit)? = null,
    playbackClockMs: (() -> Long)?,
    initialPlayerTimeMs: Long,
    tokenSupplier: (suspend () -> ByteArray?)? = null,
    onAttestationPending: (() -> Unit)? = null,
): Flow<SabrChunk> = flow {
    playbackPositionMs?.invoke()
    val tokenAvailable = AtomicBoolean(bootstrap.poToken?.isNotEmpty() == true)
    val trackedSupplier = tokenSupplier?.let { supplier ->
        suspend {
            supplier()?.also { if (it.isNotEmpty() && it.size <= 16 * 1024) tokenAvailable.set(true) }
        }
    }
    emitAll(
        SabrVideoStream(
            httpClient = httpClient,
            bootstrap = bootstrap,
            maxRequestsWithoutProgress = 3,
            playbackPositionMs = playbackClockMs,
            requestRetryDelay = { delay(it) },
            initialPlayerTimeMs = initialPlayerTimeMs,
            tokenSupplier = trackedSupplier,
        ).chunks().catch { error ->
            if (tokenAvailable.get() && error is SabrProtocolException && error.kind == SabrFailureKind.ATTESTATION_REQUIRED) {
                onAttestationPending?.invoke()
            }
            throw error
        }
    )
}

@Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
class SabrInputStream(
    override val mediaSize: Long?,
    private val streamFactory: (initialPlayerTimeMs: Long, playbackPositionMs: () -> Long) -> Flow<SabrChunk>,
    private val expectedDurationMs: Long? = null,
    private val startupTimeoutMs: Long = DEFAULT_STARTUP_TIMEOUT_MS,
    private val readTimeoutMs: Long = DEFAULT_READ_TIMEOUT_MS,
    private val seekPrerollMs: Long = DEFAULT_SEEK_PREROLL_MS,
    tempDirectory: File,
    private val externalPositionMs: (() -> Long)? = null,
    private val onCompleteCacheFile: (((File) -> Boolean) -> Boolean)? = null,
) : InputStream(), SeekableMediaSource {

    private data class SegmentTimePoint(
        val startByte: Long,
        val endByteExclusive: Long,
        val startMs: Long,
        val endMs: Long,
    )

    private val stateLock = Object()
    private val playbackPositionLock = Object()
    private val cacheCommitLock = Any()
    private var backing = CacheBacking(tempDirectory, mediaSize)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val committedToDisk = AtomicBoolean(false)

    private var playbackPositionMs = 0L

    @Volatile
    private var closed = false

    @Volatile
    private var failure: Throwable? = null

    private val cachedRanges = mutableListOf<LongRange>()
    private val cachedChunkEndTimes = mutableMapOf<Long, Long>()
    private val segmentTimeline = ArrayList<SegmentTimePoint>(64)
    private var readPosition = 0L
    private var completed = false
    private var receivedMedia = false

    @Volatile
    private var producerGeneration = 0L
    private var producer: Job? = null
    private var producerInitialPlayerTimeMs = 0L
    private var startupDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(startupTimeoutMs)

    init {
        startProducer(0L)
    }

    override val streamFailure: Throwable?
        get() = failure

    private fun currentEffectivePlaybackMs(): Long {
        val internal = synchronized(playbackPositionLock) { playbackPositionMs }
        val external = runCatching { externalPositionMs?.invoke() ?: 0L }.getOrDefault(0L).coerceAtLeast(0L)
        return maxOf(internal, external)
    }

    /**
     * Maps a byte offset inside the container to its approximate media timestamp so
     * [SabrAudioStream] / [SabrVideoStream] readahead pacing advances smoothly as ExoPlayer
     * consumes bytes (fixing the 20s readahead stall when playbackPositionMs stayed 0) and
     * mid-file seeks jump straight to the target segment.
     */
    private fun estimateTimeMsLocked(bytePosition: Long): Long {
        if (bytePosition <= 0L) return 0L
        for (i in segmentTimeline.indices.reversed()) {
            val seg = segmentTimeline[i]
            if (bytePosition in seg.startByte until seg.endByteExclusive) {
                val spanBytes = (seg.endByteExclusive - seg.startByte).coerceAtLeast(1L)
                val frac = (bytePosition - seg.startByte).toDouble() / spanBytes.toDouble()
                return (seg.startMs + ((seg.endMs - seg.startMs) * frac).toLong()).coerceAtLeast(0L)
            }
        }
        val dur = expectedDurationMs?.takeIf { it > 0L }
        val totalBytes = mediaSize?.takeIf { it > 0L }
        if (dur != null && totalBytes != null) {
            return ((bytePosition.toDouble() / totalBytes.toDouble()).coerceIn(0.0, 1.0) * dur.toDouble()).toLong()
        }
        val lastKnown = segmentTimeline.lastOrNull()
        if (lastKnown != null && lastKnown.endByteExclusive > 0L && lastKnown.endMs > 0L) {
            val bytesPerMs = lastKnown.endByteExclusive.toDouble() / lastKnown.endMs.toDouble()
            if (bytesPerMs > 0.5) {
                val est = (bytePosition.toDouble() / bytesPerMs).toLong()
                return if (dur != null) est.coerceIn(0L, dur) else est.coerceAtLeast(0L)
            }
        }
        return synchronized(playbackPositionLock) { playbackPositionMs }
    }

    private fun startIfNeeded(position: Long) {
        if (producer != null || completed || closed || failure != null) return
        val estimated = estimateTimeMsLocked(position)
        val target = (maxOf(synchronized(playbackPositionLock) { playbackPositionMs }, estimated) - seekPrerollMs)
            .coerceAtLeast(0L)
        val prefixEnd = cachedEndAt(0L)
        startProducer(if (position == 0L && prefixEnd == null) 0L else maxOf(target, cachedChunkEndTimes[prefixEnd] ?: 0L))
    }

    private fun startProducer(initialPlayerTimeMs: Long) {
        val generation = synchronized(stateLock) {
            synchronized(cacheCommitLock) {
                producerGeneration++
                failure = null
                completed = false
                producerInitialPlayerTimeMs = initialPlayerTimeMs
                if (!receivedMedia) {
                    startupDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(startupTimeoutMs)
                }
                producerGeneration
            }
        }
        producer?.cancel()
        producer = scope.launch {
            try {
                streamFactory(initialPlayerTimeMs) { currentEffectivePlaybackMs() }
                    .collect { append(generation, it) }
                val shouldCommit = synchronized(stateLock) {
                    if (closed || producerGeneration != generation) return@launch
                    val lastMediaEndMs = cachedChunkEndTimes.values.maxOrNull()
                    val minComplete = expectedDurationMs?.minus(EARLY_END_TOLERANCE_MS)?.coerceAtLeast(0L)
                    if (minComplete != null && lastMediaEndMs != null && lastMediaEndMs < minComplete) {
                        failure = IOException("SABR stream ended early at ${lastMediaEndMs}ms of ${expectedDurationMs}ms")
                    }
                    completed = true
                    stateLock.notifyAll()
                    failure == null && isFullyCached()
                }
                if (shouldCommit) commitCompleteToDiskCache()
            } catch (cancelled: CancellationException) {
                recordFailure(generation, cancelled)
            } catch (error: Throwable) {
                recordFailure(generation, error)
            }
        }
    }

    private fun commitCompleteToDiskCache() {
        val size = mediaSize ?: return
        val commitFn = onCompleteCacheFile ?: return
        if (size <= 8_192L || !committedToDisk.compareAndSet(false, true)) return
        commitFn { dest ->
            try {
                dest.outputStream().buffered().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var pos = 0L
                    while (pos < size) {
                        val count = minOf(buf.size.toLong(), size - pos).toInt()
                        synchronized(backing) {
                            if (closed) return@commitFn false
                            backing.data.seek(pos)
                            backing.data.readFully(buf, 0, count)
                        }
                        out.write(buf, 0, count)
                        pos += count
                    }
                }
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    override fun read(): Int {
        val b = ByteArray(1)
        return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        checkBounds(buffer, offset, length)
        if (length == 0) return 0
        val pos = synchronized(stateLock) { readPosition }
        val count = readAtMediaPosition(pos, buffer, offset, length)
        if (count > 0) {
            synchronized(stateLock) {
                if (readPosition == pos) readPosition += count
            }
        }
        return count
    }

    override fun readAtMediaPosition(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        checkBounds(buffer, offset, length)
        if (length == 0) return 0
        mediaSize?.let { if (position >= it) return -1 }

        val count: Int
        synchronized(stateLock) {
            val preReadEstMs = estimateTimeMsLocked(position + minOf(length, 65_536))
            synchronized(playbackPositionLock) {
                if (preReadEstMs > playbackPositionMs) playbackPositionMs = preReadEstMs
            }
            startIfNeeded(position)
            var availableEnd = cachedEndAt(position)
            val deadlineNanos = if (receivedMedia) {
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(readTimeoutMs)
            } else {
                startupDeadlineNanos
            }
            while (!closed && failure == null && availableEnd == null && !completed) {
                try {
                    val remainingNanos = deadlineNanos - System.nanoTime()
                    if (remainingNanos <= 0L) {
                        failure = SocketTimeoutException(
                            if (receivedMedia) "SABR stream stalled" else "SABR stream startup timed out"
                        )
                        completed = true
                        break
                    }
                    stateLock.wait(TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L))
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("SABR read interrupted").apply { initCause(e) }
                }
                availableEnd = cachedEndAt(position)
            }
            if (availableEnd == null) {
                if (!closed && completed && failure == null && (mediaSize != null || cachedRanges.any { it.first > position })) {
                    failure = IOException("SABR stream ended before byte $position")
                }
                failure?.let { throw IOException("SABR stream failed", it) }
            }
            if (closed || availableEnd == null) return -1
            count = minOf(length.toLong(), availableEnd - position).toInt()
            val postReadEstMs = estimateTimeMsLocked(position + count)
            synchronized(playbackPositionLock) {
                if (postReadEstMs > playbackPositionMs) playbackPositionMs = postReadEstMs
            }
        }

        synchronized(backing) {
            if (closed) return -1
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("SABR read interrupted")
            backing.data.seek(position)
            backing.data.readFully(buffer, offset, count)
        }
        return count
    }

    override fun seekToMediaPosition(position: Long): Long {
        val bounded = mediaSize?.let { position.coerceIn(0L, it) } ?: position.coerceAtLeast(0L)
        synchronized(stateLock) {
            if (closed) return bounded
            readPosition = bounded
            val seekEstMs = estimateTimeMsLocked(bounded)
            synchronized(playbackPositionLock) {
                playbackPositionMs = seekEstMs
            }
            if (failure?.findSabrProtocolException() != null) return bounded
            if (producer == null) {
                if (bounded < (mediaSize ?: Long.MAX_VALUE)) startIfNeeded(bounded)
                return bounded
            }
            if (bounded < (mediaSize ?: Long.MAX_VALUE) && !isFullyCached()) {
                val uncached = cachedEndAt(bounded) == null
                val hasInitPrefix = cachedEndAt(0L) != null
                val lastRange = cachedRanges.lastOrNull()
                val farJump = hasInitPrefix && lastRange != null &&
                    (bounded < lastRange.first || bounded > lastRange.last + 512L * 1024L)
                if (uncached && (completed || producer?.isActive != true || farJump)) {
                    val targetStartMs = if (bounded == 0L) 0L else (seekEstMs - seekPrerollMs).coerceAtLeast(0L)
                    startProducer(targetStartMs)
                }
            }
        }
        return bounded
    }

    override fun suspendDownload() {
        synchronized(stateLock) {
            if (closed || completed) return
            producerGeneration++
            producer?.cancel()
            producer = null
        }
    }

    override fun close() {
        val shouldRelease = synchronized(stateLock) {
            if (closed) return
            closed = true
            stateLock.notifyAll()
            true
        }
        scope.cancel()
        if (shouldRelease) backing.release()
    }

    private fun append(generation: Long, chunk: SabrChunk) {
        if (chunk.data.isEmpty()) return
        val endRangeExclusive = chunk.endRangeExclusive
        if (mediaSize != null && endRangeExclusive > mediaSize) {
            throw IOException("SABR stream exceeded declared media size")
        }
        synchronized(cacheCommitLock) {
            val cache = backing
            synchronized(cache) {
                if (closed || producerGeneration != generation || backing !== cache) return
                cache.data.seek(chunk.startRange)
                cache.data.write(chunk.data)
            }
        }
        val becameFull = synchronized(stateLock) {
            if (closed || producerGeneration != generation) return
            receivedMedia = true
            cachedRanges.addMergedRange(chunk.startRange until endRangeExclusive)
            val startMs = chunk.startMs
            val durationMs = chunk.durationMs
            if (!chunk.isInitialization && startMs != null && durationMs != null && startMs >= 0L && durationMs > 0L) {
                val endMs = startMs + durationMs
                cachedChunkEndTimes[endRangeExclusive] = endMs
                if (segmentTimeline.size < 1024) {
                    segmentTimeline.add(SegmentTimePoint(chunk.startRange, endRangeExclusive, startMs, endMs))
                }
            }
            cachedChunkEndTimes.keys.retainAll(cachedRanges.map { it.last + 1L }.toSet())
            val full = mediaSize != null && isFullyCached()
            if (full) completed = true
            stateLock.notifyAll()
            full
        }
        if (becameFull) commitCompleteToDiskCache()
    }

    private fun isFullyCached(): Boolean {
        val size = mediaSize ?: return false
        return (cachedEndAt(0L) ?: 0L) >= size
    }

    private fun cachedEndAt(position: Long): Long? =
        cachedRanges.firstOrNull { position in it }?.let { it.last + 1L }

    private fun recordFailure(generation: Long, error: Throwable) {
        synchronized(stateLock) {
            if (closed || producerGeneration != generation) return
            failure = error
            completed = true
            stateLock.notifyAll()
        }
    }

    private class CacheBacking(
        private val directory: File,
        private val size: Long?,
    ) {
        private val references = AtomicInteger(1)
        private var cache: Pair<File, RandomAccessFile>? = null
        val data: RandomAccessFile get() = open().second

        private fun open(): Pair<File, RandomAccessFile> {
            cache?.let { return it }
            val file = File.createTempFile("sonicpulse-sabr-", ".media", directory)
            return try {
                val raf = RandomAccessFile(file, "rw")
                runCatching { file.delete() }
                (file to raf).also { cache = it }
            } catch (e: Throwable) {
                runCatching { file.delete() }
                throw e
            }
        }

        fun release() {
            if (references.decrementAndGet() != 0) return
            synchronized(this) {
                cache?.let { (file, raf) ->
                    runCatching { raf.close() }
                    runCatching { file.delete() }
                }
                cache = null
            }
        }
    }

    companion object {
        const val DEFAULT_SEEK_PREROLL_MS = 10_000L
        private const val DEFAULT_STARTUP_TIMEOUT_MS = 15_000L
        private const val DEFAULT_READ_TIMEOUT_MS = 30_000L
        private const val EARLY_END_TOLERANCE_MS = 2_000L
    }
}

private fun MutableList<LongRange>.addMergedRange(range: LongRange) {
    if (range.isEmpty()) return
    this += range
    sortBy(LongRange::first)
    val merged = mutableListOf<LongRange>()
    forEach { current ->
        val prev = merged.lastOrNull()
        if (prev != null && current.first <= prev.last + 1L) {
            merged[merged.lastIndex] = prev.first..maxOf(prev.last, current.last)
        } else {
            merged += current
        }
    }
    clear()
    this += merged
}
