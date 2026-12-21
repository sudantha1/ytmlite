package com.sonicpulse.music.download

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.metrolist.innertubex.extraction.AudioQuality
import com.sonicpulse.music.data.AccountPrefs
import com.sonicpulse.music.data.NetworkClient
import com.sonicpulse.music.data.ResolvedAudioStream
import com.sonicpulse.music.data.SonicPulseEngine
import com.sonicpulse.music.player.DirectAudioCache
import com.sonicpulse.music.player.sabrAudioPlaybackChunks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import okhttp3.Call
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

class DownloadPausedException : CancellationException("Download paused")
class DownloadCancelledException : CancellationException("Download cancelled")
class InsufficientStorageException(message: String) : IOException(message)

/**
 * Cooperative control handle for an active download transfer.
 * Cancels all in-flight OkHttp calls immediately on pause or cancel.
 */
class DownloadTransferControl {
    private val paused = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)
    private val activeCalls = Collections.newSetFromMap(ConcurrentHashMap<Call, Boolean>())

    val isPaused: Boolean get() = paused.get()
    val isCancelled: Boolean get() = cancelled.get()

    fun registerCall(call: Call) {
        if (paused.get() || cancelled.get()) {
            call.cancel()
        } else {
            activeCalls.add(call)
        }
    }

    fun unregisterCall(call: Call) {
        activeCalls.remove(call)
    }

    fun requestPause() {
        paused.set(true)
        abortCalls()
    }

    fun requestCancel() {
        cancelled.set(true)
        abortCalls()
    }

    fun checkState() {
        if (cancelled.get()) throw DownloadCancelledException()
        if (paused.get()) throw DownloadPausedException()
    }

    private fun abortCalls() {
        activeCalls.forEach { runCatching { it.cancel() } }
        activeCalls.clear()
    }
}

data class TransferProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long,
    val etaSeconds: Long?,
)

data class DownloadedRawAudio(
    val file: File,
    val mimeType: String?,
    val sizeBytes: Long,
)

@Serializable
private data class PartialDownloadManifest(
    val totalBytes: Long,
    val chunkSize: Long,
    val completedChunks: Set<Int> = emptySet(),
    val mimeType: String? = null,
)

/**
 * High-speed resumable audio download engine modeled after Metrolist:
 * - Instant offline promotion from DirectAudioCache when already cached
 * - 4-way parallel HTTP Range chunking with strict 206 Content-Range validation
 * - Persistent chunk manifest (.meta) + .part file for genuine byte-level pause/resume
 * - Single-stream HTTP Range resume fallback when server does not support parallel 206
 * - SABR audio stream downloading with contiguous range validation
 * - Automatic URL/client refresh on 403/410 via StreamResolver
 * - Smoothed EMA download speed & ETA telemetry
 */
object DownloadTransferEngine {
    private const val TAG = "DownloadTransferEngine"
    private const val TMP_DIR_NAME = "download_tmp"
    private const val PARALLEL_WORKERS = 4
    private const val MIN_CHUNK_BYTES = 512L * 1024L
    private const val DEFAULT_CHUNK_BYTES = 1_048_576L
    private const val MAX_CHUNK_RETRIES = 3
    private const val MAX_RESOLVE_ATTEMPTS = 3
    private const val MIN_FREE_SPACE_BYTES = 16L * 1024L * 1024L
    private const val MAX_AUDIO_BYTES = 512L * 1024L * 1024L
    private const val MIN_VALID_AUDIO_BYTES = 4_096L

    fun partFile(context: Context, videoId: String): File {
        val dir = File(context.applicationContext.filesDir, TMP_DIR_NAME).apply { mkdirs() }
        val safe = videoId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return File(dir, "$safe.part")
    }

    fun manifestFile(context: Context, videoId: String): File {
        val dir = File(context.applicationContext.filesDir, TMP_DIR_NAME).apply { mkdirs() }
        val safe = videoId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return File(dir, "$safe.meta")
    }

    fun cleanupTempFiles(context: Context, videoId: String) {
        val part = partFile(context, videoId)
        val meta = manifestFile(context, videoId)
        runCatching { part.delete() }
        runCatching { meta.delete() }
        val parent = part.parentFile ?: return
        val prefix = part.nameWithoutExtension
        parent.listFiles()?.forEach { f ->
            if (f.name.startsWith(prefix) && (f.name.endsWith(".m4a") || f.name.endsWith(".opus") || f.name.endsWith(".tmp"))) {
                runCatching { f.delete() }
            }
        }
    }

    suspend fun downloadAudio(
        context: Context,
        videoId: String,
        control: DownloadTransferControl,
        onProgress: (TransferProgress) -> Unit,
    ): DownloadedRawAudio = withContext(Dispatchers.IO) {
        control.checkState()
        val destPart = partFile(context, videoId)
        val destMeta = manifestFile(context, videoId)

        // 1. Fast path: promote already-cached complete track from DirectAudioCache (zero network)
        DirectAudioCache.getCompleteFile(videoId)?.let { cached ->
            if (cached.isFile && cached.length() > MIN_VALID_AUDIO_BYTES) {
                ensureFreeSpace(destPart.parentFile, cached.length())
                cached.inputStream().buffered().use { input ->
                    destPart.outputStream().buffered().use { output ->
                        input.copyTo(output, 64 * 1024)
                    }
                }
                val size = destPart.length()
                destMeta.delete()
                onProgress(TransferProgress(size, size, 0L, 0L))
                return@withContext DownloadedRawAudio(destPart, null, size)
            }
        }

        // 2. Network download with automatic stream refresh up to MAX_RESOLVE_ATTEMPTS
        var lastError: Throwable? = null
        val quality = runCatching { AccountPrefs.audioQuality }.getOrDefault(AudioQuality.AUTO)

        for (attempt in 0 until MAX_RESOLVE_ATTEMPTS) {
            control.checkState()
            val forceRefresh = attempt > 0
            val resolved = try {
                SonicPulseEngine.streamResolver.resolve(
                    videoId = videoId,
                    forceRefresh = forceRefresh,
                    audioQuality = quality,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                if (attempt + 1 < MAX_RESOLVE_ATTEMPTS) continue else throw e
            }

            if (resolved.isHls) {
                // Report failure on HLS so StreamResolver tries direct/SABR on next attempt
                runCatching {
                    SonicPulseEngine.streamResolver.reportPlaybackFailure(
                        videoId = videoId,
                        clientName = resolved.clientName,
                        profileId = resolved.profileId,
                        httpStatus = null,
                    )
                }
                lastError = IOException("HLS-only stream cannot be saved directly")
                continue
            }

            try {
                val result = if (resolved.isSabr) {
                    downloadSabr(
                        resolved = resolved,
                        destPart = destPart,
                        destMeta = destMeta,
                        control = control,
                        onProgress = onProgress,
                    )
                } else {
                    downloadDirectHttp(
                        videoId = videoId,
                        resolved = resolved,
                        quality = quality,
                        destPart = destPart,
                        destMeta = destMeta,
                        control = control,
                        onProgress = onProgress,
                    )
                }
                SonicPulseEngine.streamResolver.reportPlaybackSuccess(resolved.profileId)
                destMeta.delete()
                return@withContext result
            } catch (e: DownloadPausedException) {
                throw e
            } catch (e: DownloadCancelledException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: InsufficientStorageException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "Download attempt ${attempt + 1} failed for $videoId: ${e.message}")
                val httpStatus = (e as? HttpStatusException)?.code
                runCatching {
                    SonicPulseEngine.streamResolver.reportPlaybackFailure(
                        videoId = videoId,
                        clientName = resolved.clientName,
                        profileId = resolved.profileId,
                        httpStatus = httpStatus,
                    )
                }
            }
        }

        throw lastError ?: IOException("Failed to download audio stream")
    }

    private suspend fun downloadDirectHttp(
        videoId: String,
        resolved: ResolvedAudioStream,
        quality: AudioQuality,
        destPart: File,
        destMeta: File,
        control: DownloadTransferControl,
        onProgress: (TransferProgress) -> Unit,
    ): DownloadedRawAudio {
        var currentStream = resolved
        val probe = probeRemoteStream(currentStream, control)
        val totalBytes = probe.totalBytes ?: currentStream.contentLengthBytes ?: 0L
        val mimeType = probe.mimeType ?: currentStream.mimeType

        if (totalBytes > MAX_AUDIO_BYTES) {
            throw IOException("Audio file exceeds maximum supported size")
        }

        val chunkSize = currentStream.rangeChunkSizeBytes
            .coerceIn(MIN_CHUNK_BYTES, DEFAULT_CHUNK_BYTES)

        // Use parallel range transfer when totalBytes is known and > 1 chunk and range is supported
        if (totalBytes > chunkSize && probe.supportsRanges) {
            ensureFreeSpace(destPart.parentFile, totalBytes)
            return downloadParallelRanges(
                videoId = videoId,
                initialStream = currentStream,
                quality = quality,
                totalBytes = totalBytes,
                chunkSize = chunkSize,
                mimeType = mimeType,
                destPart = destPart,
                destMeta = destMeta,
                control = control,
                onProgress = onProgress,
            )
        }

        // Single-stream resumable download fallback
        if (totalBytes > 0L) {
            ensureFreeSpace(destPart.parentFile, totalBytes)
        }
        return downloadSingleStream(
            stream = currentStream,
            knownTotalBytes = totalBytes,
            mimeType = mimeType,
            destPart = destPart,
            destMeta = destMeta,
            control = control,
            onProgress = onProgress,
        )
    }

    private suspend fun downloadParallelRanges(
        videoId: String,
        initialStream: ResolvedAudioStream,
        quality: AudioQuality,
        totalBytes: Long,
        chunkSize: Long,
        mimeType: String?,
        destPart: File,
        destMeta: File,
        control: DownloadTransferControl,
        onProgress: (TransferProgress) -> Unit,
    ): DownloadedRawAudio = coroutineScope {
        val totalChunks = ((totalBytes + chunkSize - 1L) / chunkSize).toInt()
        val existingManifest = readManifest(destMeta)
        val canResume = existingManifest != null &&
            existingManifest.totalBytes == totalBytes &&
            existingManifest.chunkSize == chunkSize &&
            destPart.isFile &&
            destPart.length() == totalBytes

        val completedChunks = Collections.newSetFromMap(ConcurrentHashMap<Int, Boolean>())
        if (canResume && existingManifest != null) {
            completedChunks.addAll(existingManifest.completedChunks.filter { it in 0 until totalChunks })
        } else {
            destMeta.delete()
            RandomAccessFile(destPart, "rw").use { raf ->
                raf.setLength(totalBytes)
            }
        }

        val pendingChunkIndices = (0 until totalChunks).filter { it !in completedChunks }
        val alreadyBytes = completedChunks.sumOf { idx -> chunkLength(idx, chunkSize, totalBytes) }
        val downloadedAtomic = AtomicLong(alreadyBytes)
        val speedTracker = SpeedEtaTracker(initialBytes = alreadyBytes, totalBytes = totalBytes)
        val manifestMutex = Mutex()
        val renewMutex = Mutex()
        var activeStream = initialStream

        suspend fun persistManifest() {
            manifestMutex.withLock {
                writeManifest(
                    destMeta,
                    PartialDownloadManifest(
                        totalBytes = totalBytes,
                        chunkSize = chunkSize,
                        completedChunks = completedChunks.toSet(),
                        mimeType = mimeType,
                    )
                )
            }
        }

        suspend fun renewIfNeeded(failedStream: ResolvedAudioStream, statusCode: Int): ResolvedAudioStream {
            return renewMutex.withLock {
                if (activeStream !== failedStream) return@withLock activeStream
                runCatching {
                    SonicPulseEngine.streamResolver.reportPlaybackFailure(
                        videoId = videoId,
                        clientName = failedStream.clientName,
                        profileId = failedStream.profileId,
                        httpStatus = statusCode,
                    )
                }
                val fresh = SonicPulseEngine.streamResolver.resolve(
                    videoId = videoId,
                    forceRefresh = true,
                    audioQuality = quality,
                )
                if (!fresh.isSabr && !fresh.isHls) {
                    activeStream = fresh
                    fresh
                } else {
                    throw HttpStatusException(statusCode)
                }
            }
        }

        onProgress(speedTracker.snapshot(alreadyBytes, force = true))
        val nextTaskCursor = AtomicInteger(0)
        val workerCount = minOf(PARALLEL_WORKERS, pendingChunkIndices.size.coerceAtLeast(1))

        val workers = (0 until workerCount).map {
            async(Dispatchers.IO) {
                val buffer = ByteArray(64 * 1024)
                RandomAccessFile(destPart, "rw").use { raf ->
                    while (true) {
                        control.checkState()
                        coroutineContext.ensureActive()
                        val cursor = nextTaskCursor.getAndIncrement()
                        if (cursor >= pendingChunkIndices.size) break

                        val chunkIndex = pendingChunkIndices[cursor]
                        val rangeStart = chunkIndex.toLong() * chunkSize
                        val rangeLen = chunkLength(chunkIndex, chunkSize, totalBytes)
                        val rangeEnd = rangeStart + rangeLen - 1L

                        var chunkDone = false
                        var chunkError: Throwable? = null
                        var chunkBytesCredited = 0L

                        for (retry in 0 until MAX_CHUNK_RETRIES) {
                            control.checkState()
                            val stream = activeStream
                            try {
                                val req = Request.Builder()
                                    .url(stream.url)
                                    .apply {
                                        stream.headers.forEach { (k, v) ->
                                            if (!k.equals("Range", ignoreCase = true) &&
                                                !k.equals("Accept-Encoding", ignoreCase = true)
                                            ) {
                                                header(k, v)
                                            }
                                        }
                                        header("Accept-Encoding", "identity")
                                        header("Range", "bytes=$rangeStart-$rangeEnd")
                                    }
                                    .build()

                                val call = NetworkClient.directMediaHttpClient.newCall(req)
                                control.registerCall(call)
                                try {
                                    call.execute().use { resp ->
                                        if (resp.code == 403 || resp.code == 410) {
                                            if (retry + 1 < MAX_CHUNK_RETRIES) {
                                                renewIfNeeded(stream, resp.code)
                                                continue
                                            }
                                            throw HttpStatusException(resp.code)
                                        }
                                        if (resp.code != 206) {
                                            throw HttpStatusException(resp.code)
                                        }
                                        val body = resp.body ?: throw IOException("Empty chunk body")
                                        val streamIn = body.byteStream()
                                        raf.seek(rangeStart)
                                        var written = 0L
                                        while (written < rangeLen) {
                                            control.checkState()
                                            val toRead = minOf(buffer.size.toLong(), rangeLen - written).toInt()
                                            val read = streamIn.read(buffer, 0, toRead)
                                            if (read < 0) break
                                            if (read == 0) continue
                                            raf.write(buffer, 0, read)
                                            written += read
                                            if (written > chunkBytesCredited) {
                                                val delta = written - chunkBytesCredited
                                                chunkBytesCredited = written
                                                val totalNow = downloadedAtomic.addAndGet(delta)
                                                speedTracker.maybeSample(totalNow)?.let(onProgress)
                                            }
                                        }
                                        if (written != rangeLen) {
                                            throw IOException("Short chunk read: $written/$rangeLen")
                                        }
                                        chunkDone = true
                                    }
                                } finally {
                                    control.unregisterCall(call)
                                }
                                if (chunkDone) break
                            } catch (e: DownloadPausedException) {
                                throw e
                            } catch (e: DownloadCancelledException) {
                                throw e
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                chunkError = e
                                if (retry + 1 >= MAX_CHUNK_RETRIES) throw e
                            }
                        }

                        if (!chunkDone) {
                            throw chunkError ?: IOException("Chunk $chunkIndex failed")
                        }
                        completedChunks.add(chunkIndex)
                        persistManifest()
                    }
                }
            }
        }

        workers.awaitAll()
        if (completedChunks.size != totalChunks) {
            throw IOException("Incomplete download (${completedChunks.size}/$totalChunks chunks)")
        }
        onProgress(speedTracker.snapshot(totalBytes, force = true))
        DownloadedRawAudio(destPart, mimeType, totalBytes)
    }

    private suspend fun downloadSingleStream(
        stream: ResolvedAudioStream,
        knownTotalBytes: Long,
        mimeType: String?,
        destPart: File,
        destMeta: File,
        control: DownloadTransferControl,
        onProgress: (TransferProgress) -> Unit,
    ): DownloadedRawAudio {
        destMeta.delete()
        val existingLen = if (destPart.isFile && knownTotalBytes > 0L && destPart.length() in 1L until knownTotalBytes) {
            destPart.length()
        } else {
            0L
        }

        val req = Request.Builder()
            .url(stream.url)
            .apply {
                stream.headers.forEach { (k, v) ->
                    if (!k.equals("Range", ignoreCase = true) &&
                        !k.equals("Accept-Encoding", ignoreCase = true)
                    ) {
                        header(k, v)
                    }
                }
                header("Accept-Encoding", "identity")
                if (existingLen > 0L) {
                    val rangeEnd = if (knownTotalBytes > 0L) (knownTotalBytes - 1L).toString() else ""
                    header("Range", "bytes=$existingLen-$rangeEnd")
                } else if (stream.requireBoundedRange && knownTotalBytes > 0L) {
                    header("Range", "bytes=0-${knownTotalBytes - 1L}")
                }
            }
            .build()

        val call = NetworkClient.directMediaHttpClient.newCall(req)
        control.registerCall(call)
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw HttpStatusException(resp.code)
                }
                val isAppending = existingLen > 0L && resp.code == 206
                val startOffset = if (isAppending) existingLen else 0L
                val body = resp.body ?: throw IOException("Empty response body")
                val contentLen = body.contentLength().takeIf { it > 0L }
                val totalBytes = when {
                    knownTotalBytes > 0L -> knownTotalBytes
                    contentLen != null -> startOffset + contentLen
                    else -> 0L
                }
                val resolvedMime = resp.header("Content-Type")?.substringBefore(';')?.trim() ?: mimeType

                val speedTracker = SpeedEtaTracker(initialBytes = startOffset, totalBytes = totalBytes)
                onProgress(speedTracker.snapshot(startOffset, force = true))

                RandomAccessFile(destPart, "rw").use { raf ->
                    if (isAppending) {
                        raf.seek(startOffset)
                    } else {
                        raf.setLength(0L)
                        raf.seek(0L)
                    }
                    val buffer = ByteArray(64 * 1024)
                    val input = body.byteStream()
                    var downloaded = startOffset
                    while (true) {
                        control.checkState()
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        raf.write(buffer, 0, read)
                        downloaded += read
                        if (downloaded > MAX_AUDIO_BYTES) {
                            throw IOException("Audio exceeds max supported size")
                        }
                        speedTracker.maybeSample(downloaded)?.let(onProgress)
                    }
                    if (downloaded < MIN_VALID_AUDIO_BYTES) {
                        throw IOException("Downloaded audio is too small ($downloaded bytes)")
                    }
                    if (totalBytes > 0L && downloaded != totalBytes) {
                        throw IOException("Incomplete download ($downloaded/$totalBytes bytes)")
                    }
                    onProgress(speedTracker.snapshot(downloaded, force = true))
                    return DownloadedRawAudio(destPart, resolvedMime, downloaded)
                }
            }
        } finally {
            control.unregisterCall(call)
        }
    }

    private suspend fun downloadSabr(
        resolved: ResolvedAudioStream,
        destPart: File,
        destMeta: File,
        control: DownloadTransferControl,
        onProgress: (TransferProgress) -> Unit,
    ): DownloadedRawAudio {
        val bootstrap = resolved.sabrBootstrap ?: throw IOException("Missing SABR bootstrap")
        val expectedTotal = bootstrap.contentLengthBytes ?: resolved.contentLengthBytes ?: 0L
        if (expectedTotal > 0L) {
            ensureFreeSpace(destPart.parentFile, expectedTotal)
        }
        destMeta.delete()

        val speedTracker = SpeedEtaTracker(initialBytes = 0L, totalBytes = expectedTotal)
        onProgress(speedTracker.snapshot(0L, force = true))

        var written = 0L
        destPart.outputStream().buffered(64 * 1024).use { output ->
            sabrAudioPlaybackChunks(
                httpClient = SonicPulseEngine.httpClient,
                bootstrap = bootstrap,
                playbackPositionMs = null,
                initialPlayerTimeMs = 0L,
                tokenSupplier = resolved.sabrTokenSupplier,
                onAttestationPending = resolved.onSabrAttestationPending,
            ).collect { chunk ->
                control.checkState()
                val startRange = chunk.startRange
                if (startRange != null && startRange < written) {
                    val overlap = (written - startRange).toInt()
                    if (overlap < chunk.data.size) {
                        val remaining = chunk.data.size - overlap
                        output.write(chunk.data, overlap, remaining)
                        written += remaining
                    }
                } else {
                    output.write(chunk.data)
                    written += chunk.data.size
                }
                if (written > MAX_AUDIO_BYTES) {
                    throw IOException("SABR audio exceeds max size")
                }
                speedTracker.maybeSample(written)?.let(onProgress)
            }
            output.flush()
        }

        if (written < MIN_VALID_AUDIO_BYTES) {
            throw IOException("SABR download too small ($written bytes)")
        }
        val finalTotal = expectedTotal.takeIf { it > 0L } ?: written
        onProgress(speedTracker.snapshot(written, force = true))
        return DownloadedRawAudio(destPart, resolved.mimeType ?: bootstrap.mimeType, finalTotal)
    }

    private data class StreamProbe(
        val totalBytes: Long?,
        val mimeType: String?,
        val supportsRanges: Boolean,
    )

    private fun probeRemoteStream(
        stream: ResolvedAudioStream,
        control: DownloadTransferControl,
    ): StreamProbe {
        if (stream.contentLengthBytes != null && stream.contentLengthBytes > 0L) {
            return StreamProbe(
                totalBytes = stream.contentLengthBytes,
                mimeType = stream.mimeType,
                supportsRanges = true,
            )
        }
        val req = Request.Builder()
            .url(stream.url)
            .apply {
                stream.headers.forEach { (k, v) ->
                    if (!k.equals("Range", ignoreCase = true) &&
                        !k.equals("Accept-Encoding", ignoreCase = true)
                    ) {
                        header(k, v)
                    }
                }
                header("Accept-Encoding", "identity")
                header("Range", "bytes=0-0")
            }
            .build()
        val call = NetworkClient.directMediaHttpClient.newCall(req)
        control.registerCall(call)
        return try {
            call.execute().use { resp ->
                if (resp.code == 403 || resp.code == 410) {
                    throw HttpStatusException(resp.code)
                }
                val contentRange = resp.header("Content-Range")
                val totalFromRange = contentRange?.substringAfter('/')?.toLongOrNull()
                val mime = resp.header("Content-Type")?.substringBefore(';')?.trim() ?: stream.mimeType
                StreamProbe(
                    totalBytes = totalFromRange ?: resp.body?.contentLength()?.takeIf { it > 0L },
                    mimeType = mime,
                    supportsRanges = resp.code == 206 && totalFromRange != null,
                )
            }
        } finally {
            control.unregisterCall(call)
        }
    }

    private fun chunkLength(chunkIndex: Int, chunkSize: Long, totalBytes: Long): Long {
        val start = chunkIndex.toLong() * chunkSize
        return minOf(chunkSize, (totalBytes - start).coerceAtLeast(0L))
    }

    private fun ensureFreeSpace(dir: File?, requiredBytes: Long) {
        val usable = dir?.usableSpace ?: return
        if (usable < requiredBytes + MIN_FREE_SPACE_BYTES) {
            throw InsufficientStorageException("Not enough storage space on device")
        }
    }

    private fun readManifest(file: File): PartialDownloadManifest? = runCatching {
        if (!file.isFile) return null
        NetworkClient.sharedJson.decodeFromString<PartialDownloadManifest>(file.readText())
    }.getOrNull()

    private fun writeManifest(file: File, manifest: PartialDownloadManifest) {
        runCatching {
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(NetworkClient.sharedJson.encodeToString(manifest))
            if (file.exists()) file.delete()
            tmp.renameTo(file)
        }
    }

    private class HttpStatusException(val code: Int) : IOException("HTTP $code")

    /**
     * Thread-safe EMA speed & ETA calculator sampled at ~250ms intervals.
     */
    private class SpeedEtaTracker(
        initialBytes: Long,
        private val totalBytes: Long,
    ) {
        private val lock = Any()
        private var lastSampleTimeMs = SystemClock.elapsedRealtime()
        private var lastSampleBytes = initialBytes
        private var smoothedSpeedBps = 0.0

        fun maybeSample(currentBytes: Long): TransferProgress? {
            synchronized(lock) {
                val now = SystemClock.elapsedRealtime()
                val elapsedMs = now - lastSampleTimeMs
                if (elapsedMs < 250L) return null
                val deltaBytes = (currentBytes - lastSampleBytes).coerceAtLeast(0L)
                val instantSpeed = (deltaBytes * 1000.0) / elapsedMs.toDouble()
                smoothedSpeedBps = if (smoothedSpeedBps <= 0.0) {
                    instantSpeed
                } else {
                    0.35 * instantSpeed + 0.65 * smoothedSpeedBps
                }
                lastSampleTimeMs = now
                lastSampleBytes = currentBytes
                return buildProgress(currentBytes)
            }
        }

        fun snapshot(currentBytes: Long, force: Boolean): TransferProgress {
            synchronized(lock) {
                return buildProgress(currentBytes)
            }
        }

        private fun buildProgress(currentBytes: Long): TransferProgress {
            val speedLong = smoothedSpeedBps.toLong().coerceAtLeast(0L)
            val eta = if (totalBytes > 0L && speedLong > 0L && currentBytes < totalBytes) {
                ((totalBytes - currentBytes) / speedLong).coerceAtLeast(1L)
            } else if (totalBytes > 0L && currentBytes >= totalBytes) {
                0L
            } else {
                null
            }
            return TransferProgress(
                downloadedBytes = currentBytes,
                totalBytes = totalBytes,
                speedBytesPerSec = speedLong,
                etaSeconds = eta,
            )
        }
    }
}
