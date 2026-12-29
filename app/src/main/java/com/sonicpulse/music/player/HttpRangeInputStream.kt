package com.sonicpulse.music.player

import android.util.Log
import com.sonicpulse.music.data.NetworkClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration.Companion.milliseconds

interface SeekableMediaSource : Closeable {
    val mediaSize: Long?
    val streamFailure: Throwable?
    fun readAtMediaPosition(position: Long, buffer: ByteArray, offset: Int, length: Int): Int
    fun seekToMediaPosition(position: Long): Long

    /** Stops network activity but keeps downloaded data; the next read resumes it. */
    fun suspendDownload() {}
}

class HttpMediaStatusException(
    val httpStatusCode: Int,
) : IOException("Direct media range returned HTTP $httpStatusCode")

private class HttpRangeProtocolException(
    message: String,
    val retryable: Boolean = false,
) : IOException(message)

class HttpRangeInputStream(
    private val httpClient: OkHttpClient = NetworkClient.directMediaHttpClient,
    url: String,
    requestHeaders: Map<String, String>,
    mediaSize: Long = 0L,
    private val chunkSize: Int = DEFAULT_CHUNK_SIZE,
    initialChunkSize: Int = STARTUP_PROBE_CHUNK_SIZE,
    private val startupRequestTimeoutMs: Long = DEFAULT_STARTUP_REQUEST_TIMEOUT_MS,
    private val requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
    private val prefetchAhead: Boolean = true,
    private val targetRequestDurationMs: Long? = 10_000L,
    private val renewUrl: (suspend () -> Pair<String, Map<String, String>>?)? = null,
    private val tempDirectory: java.io.File? = null,
    private val onCompleteCacheFile: ((java.io.File) -> Unit)? = null,
) : InputStream(), SeekableMediaSource {

    private class MediaRequest(
        val url: String,
        val headers: Map<String, String>,
    )

    private val probeFloorSize = minOf(initialChunkSize.coerceAtLeast(STARTUP_PROBE_CHUNK_SIZE), chunkSize)

    @Volatile
    private var mediaRequest = MediaRequest(url, requestHeaders)
    private val renewalLock = Mutex()
    private var renewalsLeft = MAX_URL_RENEWALS

    private val prefetchScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val chunkSemaphore = Semaphore(MAX_CONCURRENT_CHUNK_REQUESTS)
    private var position = 0L
    private val chunkCache = LinkedHashMap<Long, ByteArray>(MAX_CACHED_CHUNKS, 0.75f, true)
    private var pinnedZeroChunk: ByteArray? = null
    private val inFlightChunks = mutableMapOf<Long, Deferred<ByteArray>>()
    private var activeChunkStart = -1L
    private var activeChunkBytes = byteArrayOf()
    private var nextDemandChunkSize = probeFloorSize
    private var demandChunkLimit = if (targetRequestDurationMs != null) maxOf(nextDemandChunkSize, chunkSize / 2) else chunkSize
    private var hasFetchedChunk = false
    private var prefetchJob: Job? = null
    private val activeCalls = mutableSetOf<Call>()

    // Lightweight sequential disk capture so Direct tracks populate DirectAudioCache once complete
    private val captureLock = Any()
    private var captureFile: java.io.File? = null
    private var captureRaf: java.io.RandomAccessFile? = null
    private var captureWrittenEnd: Long = 0L
    private var captureCommitted = false

    @Volatile
    private var closed = false

    @Volatile
    private var mediaSizeValue: Long = mediaSize

    override val mediaSize: Long?
        get() = mediaSizeValue.takeIf { it > 0L }

    @Volatile
    private var failure: Throwable? = null

    override val streamFailure: Throwable?
        get() = failure

    init {
        if (mediaSizeValue <= 0L) {
            val clen = mediaLengthPattern.find(url)?.groupValues?.get(1)?.toLongOrNull()
            if (clen != null && clen > 0L) {
                mediaSizeValue = clen
            }
        }
    }

    override fun read(): Int {
        val b = ByteArray(1)
        return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = readAtMediaPosition(position, buffer, offset, length)
        if (count > 0) {
            synchronized(this) { position += count }
        }
        return count
    }

    override fun readAtMediaPosition(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        checkBounds(buffer, offset, length)
        if (closed) return -1
        val total = mediaSizeValue
        if (length == 0) return 0
        if (total > 0L && position >= total) return -1

        synchronized(this) {
            val cacheOffset = (position - activeChunkStart).toInt()
            if (position in activeChunkStart until activeChunkStart + activeChunkBytes.size) {
                val count = minOf(
                    length.toLong(),
                    (activeChunkBytes.size - cacheOffset).toLong(),
                    if (total > 0L) total - position else Long.MAX_VALUE
                ).toInt()
                if (count > 0) {
                    activeChunkBytes.copyInto(buffer, offset, cacheOffset, cacheOffset + count)
                    return count
                }
            }
        }

        val (start, bytes) = fetchChunk(position)

        synchronized(this) {
            if (closed) return -1
            activeChunkStart = start
            activeChunkBytes = bytes
            if (prefetchAhead && !closed) {
                triggerPrefetchLoop(start, bytes.size.toLong())
            }
            val currentTotal = mediaSizeValue
            val cacheOffset = (position - activeChunkStart).toInt()
            val count = minOf(
                length.toLong(),
                (activeChunkBytes.size - cacheOffset).toLong(),
                if (currentTotal > 0L) currentTotal - position else Long.MAX_VALUE
            ).toInt()
            if (count <= 0) return -1
            activeChunkBytes.copyInto(buffer, offset, cacheOffset, cacheOffset + count)
            return count
        }
    }

    override fun seekToMediaPosition(position: Long): Long {
        val total = mediaSizeValue
        val bounded = if (total > 0L) position.coerceIn(0L, total) else position.coerceAtLeast(0L)
        synchronized(this) {
            this.position = bounded
            if (bounded < activeChunkStart || bounded >= activeChunkStart + activeChunkBytes.size) {
                prefetchJob?.cancel()
                activeChunkBytes = byteArrayOf()
                activeChunkStart = -1L
                nextDemandChunkSize = probeFloorSize
            }
        }
        return bounded
    }

    override fun suspendDownload() {
        synchronized(this) { prefetchJob?.cancel() }
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
        }
        prefetchScope.cancel()
        synchronized(activeCalls) { activeCalls.toList() }.forEach(Call::cancel)
        synchronized(inFlightChunks) {
            inFlightChunks.values.toList().forEach { it.cancel() }
            inFlightChunks.clear()
        }
        synchronized(this) {
            synchronized(chunkCache) {
                chunkCache.clear()
                pinnedZeroChunk = null
            }
            prefetchJob?.cancel()
            activeChunkBytes = byteArrayOf()
            activeChunkStart = -1L
        }
        synchronized(captureLock) {
            runCatching { captureRaf?.close() }
            captureRaf = null
            runCatching { captureFile?.delete() }
            captureFile = null
        }
    }

    private suspend fun getOrDownloadChunk(
        start: Long,
        sizeToFetch: Int,
        acquirePermit: Boolean = true,
    ): ByteArray = coroutineScope {
        val cached = synchronized(chunkCache) {
            if (start == 0L && pinnedZeroChunk != null) pinnedZeroChunk else chunkCache[start]
        }
        if (cached != null) return@coroutineScope cached

        val candidate = async(Dispatchers.IO, start = CoroutineStart.LAZY) {
            downloadChunkSuspend(start, sizeToFetch, acquirePermit).also { putChunk(start, it) }
        }
        val deferred = synchronized(inFlightChunks) {
            inFlightChunks[start]?.takeUnless { it.isCancelled } ?: candidate.also { pending ->
                inFlightChunks[start] = pending
                pending.invokeOnCompletion {
                    synchronized(inFlightChunks) {
                        if (inFlightChunks[start] === pending) inFlightChunks.remove(start)
                    }
                }
            }
        }
        if (deferred !== candidate) candidate.cancel()
        deferred.start()
        try {
            deferred.await()
        } catch (cancelled: CancellationException) {
            if (closed || !coroutineContext.isActive || deferred === candidate) throw cancelled
            getOrDownloadChunk(start, sizeToFetch, acquirePermit)
        }
    }

    private fun cachedChunkAt(position: Long): Pair<Long, ByteArray>? =
        synchronized(chunkCache) {
            val zero = pinnedZeroChunk
            if (zero != null && position >= 0L && position < zero.size) {
                return@synchronized 0L to zero
            }
            val entry = chunkCache.entries.firstOrNull { (start, bytes) ->
                position >= start && position - start < bytes.size
            } ?: return@synchronized null
            entry.key to entry.value
        }

    private fun fetchChunk(requestedPosition: Long): Pair<Long, ByteArray> {
        cachedChunkAt(requestedPosition)?.let { return it }

        val effectiveSize = synchronized(this) {
            val sequential = activeChunkStart >= 0L && requestedPosition == activeChunkStart + activeChunkBytes.size
            if (!sequential && hasFetchedChunk) {
                prefetchJob?.cancel()
                nextDemandChunkSize = probeFloorSize
            }
            hasFetchedChunk = true
            nextDemandChunkSize = minOf(nextDemandChunkSize, demandChunkLimit)
            nextDemandChunkSize
        }

        val bytes = runBlocking { getOrDownloadChunk(requestedPosition, effectiveSize, acquirePermit = false) }
        synchronized(this) {
            if (nextDemandChunkSize == effectiveSize) {
                nextDemandChunkSize = minOf(demandChunkLimit.toLong(), effectiveSize.toLong() * 2L).toInt()
            }
        }
        return requestedPosition to bytes
    }

    private fun triggerPrefetchLoop(currentStart: Long, currentChunkLen: Long) {
        prefetchJob?.cancel()
        val total = mediaSizeValue
        val prefetchStarts = mutableListOf<Long>()
        var nextStart = currentStart + currentChunkLen
        for (i in 0 until 2) {
            if (total > 0L && nextStart >= total) break
            val isCached = synchronized(chunkCache) { chunkCache.containsKey(nextStart) }
            if (!isCached) prefetchStarts.add(nextStart)
            nextStart += chunkSize.toLong()
        }
        if (prefetchStarts.isNotEmpty()) {
            prefetchJob = prefetchScope.launch {
                for (start in prefetchStarts) {
                    if (closed) break
                    try {
                        getOrDownloadChunk(start, chunkSize)
                    } catch (_: CancellationException) {
                        break
                    } catch (_: Exception) {
                        break
                    }
                    if (prefetchStarts.size > 1) delay(50.milliseconds)
                }
            }
        }
    }

    private fun putChunk(start: Long, bytes: ByteArray) {
        synchronized(chunkCache) {
            if (closed) return
            if (start == 0L) {
                pinnedZeroChunk = bytes
            }
            chunkCache[start] = bytes
            while (chunkCache.size > MAX_CACHED_CHUNKS) {
                val it = chunkCache.entries.iterator()
                it.next()
                it.remove()
            }
        }
        captureSequentialChunk(start, bytes)
    }

    private fun captureSequentialChunk(start: Long, bytes: ByteArray) {
        val dir = tempDirectory ?: return
        val callback = onCompleteCacheFile ?: return
        val total = mediaSizeValue
        if (total <= 8_192L || total > 32L * 1024L * 1024L || bytes.isEmpty()) return
        synchronized(captureLock) {
            if (closed || captureCommitted) return
            // Only write if this chunk extends our contiguous prefix from byte 0
            if (start > captureWrittenEnd) return
            val chunkEnd = start + bytes.size
            if (chunkEnd <= captureWrittenEnd) return
            try {
                if (captureRaf == null) {
                    val file = java.io.File.createTempFile("sp_http_cache_", ".tmp", dir)
                    captureFile = file
                    captureRaf = java.io.RandomAccessFile(file, "rw")
                }
                val raf = captureRaf ?: return
                val offsetInChunk = (captureWrittenEnd - start).toInt().coerceAtLeast(0)
                val lenToWrite = bytes.size - offsetInChunk
                if (lenToWrite > 0) {
                    raf.seek(captureWrittenEnd)
                    raf.write(bytes, offsetInChunk, lenToWrite)
                    captureWrittenEnd += lenToWrite
                }
                if (captureWrittenEnd >= total) {
                    captureCommitted = true
                    runCatching { raf.close() }
                    captureRaf = null
                    val doneFile = captureFile
                    captureFile = null
                    if (doneFile != null) {
                        runCatching { callback(doneFile) }
                        runCatching { doneFile.delete() }
                    }
                }
            } catch (_: Exception) {
                runCatching { captureRaf?.close() }
                captureRaf = null
                runCatching { captureFile?.delete() }
                captureFile = null
                captureCommitted = true
            }
        }
    }

    private suspend fun downloadChunkSuspend(
        start: Long,
        sizeToFetch: Int = chunkSize,
        acquirePermit: Boolean = true,
    ): ByteArray {
        val total = mediaSizeValue
        var end = if (total > 0L) minOf(start + sizeToFetch.toLong() - 1L, total - 1L) else start + sizeToFetch.toLong() - 1L
        var expected = (end - start + 1L).toInt()
        val timeoutMs = if (activeChunkStart < 0L) startupRequestTimeoutMs else requestTimeoutMs
        var lastError: Throwable? = null

        for (attempt in 0..MAX_TRANSIENT_RETRIES) {
            if (closed) break
            val reqSnapshot = mediaRequest
            var bodyDurationMs = 0L
            try {
                val bytes = withContext(Dispatchers.IO) {
                    if (acquirePermit) chunkSemaphore.acquire()
                    try {
                        val request = Request.Builder()
                            .url(reqSnapshot.url)
                            .apply {
                                reqSnapshot.headers.forEach { (k, v) -> header(k, v) }
                            }
                            .header("Accept", "*/*")
                            .header("Accept-Encoding", "identity")
                            .header("Range", "bytes=$start-$end")
                            .build()
                        val call = httpClient.newCall(request)
                        call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
                        synchronized(activeCalls) {
                            check(!closed) { "Direct media stream is closed" }
                            activeCalls += call
                        }
                        try {
                            call.executeCancellable { response ->
                                if (response.code != 200 && response.code != 206) {
                                    throw HttpMediaStatusException(response.code)
                                }
                                val parsedTotal: Long?
                                val responseSize: Long
                                if (response.code == 206) {
                                    val range = response.header("Content-Range")
                                        ?.let { contentRangePattern.matchEntire(it.trim()) }
                                        ?.groupValues
                                        ?: throw HttpRangeProtocolException("Missing Content-Range")
                                    val first = range[1].toLongOrNull()
                                    val last = range[2].toLongOrNull()
                                    parsedTotal = range[3].toLongOrNull()
                                    if (first != start || last == null || last < start || last > end) {
                                        throw HttpRangeProtocolException("Mismatched Content-Range")
                                    }
                                    responseSize = last - start + 1L
                                } else {
                                    parsedTotal = null
                                    responseSize = total.takeIf { it > 0L } ?: -1L
                                }
                                val source = response.body.source()
                                val bodyStart = System.nanoTime()
                                if (source.request(expected.toLong() + 1L)) {
                                    throw HttpRangeProtocolException("Response exceeded requested range")
                                }
                                val data = source.buffer.readByteArray()
                                bodyDurationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - bodyStart)
                                if (data.isEmpty() || (responseSize >= 0L && data.size.toLong() != responseSize)) {
                                    throw HttpRangeProtocolException("Truncated range response", retryable = true)
                                }
                                val verifiedTotal = parsedTotal ?: data.size.toLong().takeIf { response.code == 200 }
                                if (verifiedTotal != null && verifiedTotal > 0L) {
                                    mediaSizeValue = verifiedTotal
                                }
                                data
                            }
                        } finally {
                            synchronized(activeCalls) { activeCalls -= call }
                        }
                    } finally {
                        if (acquirePermit) chunkSemaphore.release()
                    }
                }

                targetRequestDurationMs?.let { targetMs ->
                    synchronized(this) {
                        demandChunkLimit = (bytes.size.toDouble() * targetMs / bodyDurationMs.coerceAtLeast(1L))
                            .coerceIn(probeFloorSize.toDouble(), chunkSize.toDouble())
                            .toInt()
                    }
                }
                failure = null
                return bytes
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                if (closed) break
                if (targetRequestDurationMs != null && e is InterruptedIOException) {
                    expected = minOf(expected, STARTUP_PROBE_CHUNK_SIZE)
                    end = start + expected - 1L
                    synchronized(this) {
                        demandChunkLimit = expected
                        nextDemandChunkSize = minOf(nextDemandChunkSize, demandChunkLimit)
                    }
                }
                if (e is HttpMediaStatusException && e.httpStatusCode == 403 && renewUrlAfter(reqSnapshot.url)) {
                    return downloadChunkSuspend(start, sizeToFetch, acquirePermit)
                }
                val isFatal = e is HttpMediaStatusException && e.httpStatusCode in setOf(400, 401, 403, 404, 410, 416)
                if (isFatal || (e is HttpRangeProtocolException && !e.retryable)) {
                    failure = e
                    throw e
                }
                if (attempt < MAX_TRANSIENT_RETRIES && !closed) {
                    val backoffMs = (200L shl attempt).coerceAtMost(2_000L)
                    delay(backoffMs.milliseconds)
                }
            }
        }

        val finalError = when (lastError) {
            is IOException -> lastError
            null -> IOException("Direct media range request closed or failed")
            else -> IOException("Direct media range request failed", lastError)
        }
        failure = finalError
        throw finalError
    }

    private suspend fun renewUrlAfter(failedUrl: String): Boolean {
        val renew = renewUrl ?: return false
        return renewalLock.withLock {
            if (mediaRequest.url != failedUrl) return@withLock true
            if (closed || renewalsLeft <= 0) return@withLock false
            renewalsLeft--
            val renewed = try {
                renew()
            } catch (e: CancellationException) {
                renewalsLeft++
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "URL renewal failed: ${e::class.simpleName}: ${e.message}")
                null
            } ?: return@withLock false
            if (closed) return@withLock false
            mediaRequest = MediaRequest(renewed.first, renewed.second)
            Log.w(TAG, "Renewed media URL seamlessly after HTTP 403")
            true
        }
    }

    private suspend fun Call.executeCancellable(readResponse: (Response) -> ByteArray): ByteArray =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancel() }
            try {
                val bytes = execute().use(readResponse)
                if (continuation.isActive) continuation.resume(bytes)
            } catch (error: Throwable) {
                if (continuation.isActive) continuation.resumeWithException(error)
            }
        }

    companion object {
        private const val TAG = "HttpRangeInputStream"
        private val mediaLengthPattern = Regex("[?&]clen=([0-9]+)")
        private val contentRangePattern = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+|\\*)")
        private const val STARTUP_PROBE_CHUNK_SIZE = 16_384
        private const val DEFAULT_CHUNK_SIZE = 1_048_576
        private const val DEFAULT_STARTUP_REQUEST_TIMEOUT_MS = 15_000L
        private const val DEFAULT_REQUEST_TIMEOUT_MS = 20_000L
        private const val MAX_CONCURRENT_CHUNK_REQUESTS = 2
        private const val MAX_CACHED_CHUNKS = 8
        private const val MAX_URL_RENEWALS = 2
        private const val MAX_TRANSIENT_RETRIES = 3
    }
}

internal fun checkBounds(buffer: ByteArray, offset: Int, length: Int) {
    if (offset < 0 || length < 0 || length > buffer.size - offset) {
        throw IndexOutOfBoundsException("offset=$offset length=$length size=${buffer.size}")
    }
}
