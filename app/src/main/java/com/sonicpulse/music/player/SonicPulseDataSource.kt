package com.sonicpulse.music.player

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.sonicpulse.music.data.NetworkClient
import com.sonicpulse.music.data.ResolvedAudioStream
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.data.SonicPulseEngine
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

class HlsFallbackException(val stream: ResolvedAudioStream) : IOException("HLS fallback required")

/**
 * Holds the active SeekableMediaSource per videoId across ExoPlayer's header probes,
 * seek-table reads, and seeks so SabrInputStream / HttpRangeInputStream are NEVER
 * torn down and re-downloaded from byte 0 mid-track!
 */
class ActiveStreamPool {
    private val lock = Any()
    private val entries = LinkedHashMap<String, SeekableMediaSource>(8, 0.75f, true)

    fun getOrCreate(key: String, factory: () -> SeekableMediaSource): SeekableMediaSource {
        synchronized(lock) {
            entries[key]?.let { existing ->
                if (existing.streamFailure == null) return existing
                entries.remove(key)
                runCatching { existing.close() }
            }
            val created = factory()
            entries[key] = created
            // Keep up to 6 active sources (supports simultaneous video+audio MergingMediaSource + preload)
            while (entries.size > 8) {
                val oldestKey = entries.keys.first()
                if (oldestKey == key) break
                val oldest = entries.remove(oldestKey)
                runCatching { oldest?.close() }
            }
            return created
        }
    }

    fun evict(videoId: String) {
        synchronized(lock) {
            val matching = entries.keys.filter {
                it == videoId ||
                    it.startsWith("vtrack:$videoId:") ||
                    it.startsWith("sabr-v:$videoId:") ||
                    it.startsWith("sabr-a:$videoId:") ||
                    it == "cache:$videoId" ||
                    it == "download:$videoId"
            }
            matching.forEach { k ->
                entries.remove(k)?.let { runCatching { it.close() } }
            }
        }
    }

    fun retain(keep: (String) -> Boolean) {
        synchronized(lock) {
            entries.keys.filterNot(keep).forEach { key ->
                entries.remove(key)?.let { runCatching { it.close() } }
            }
        }
    }

    fun suspendIdle(inUse: (String) -> Boolean) {
        synchronized(lock) {
            entries.forEach { (key, source) -> if (!inUse(key)) source.suspendDownload() }
        }
    }

    fun closeAll() {
        synchronized(lock) {
            entries.values.forEach { runCatching { it.close() } }
            entries.clear()
        }
    }
}

@OptIn(UnstableApi::class)
class SonicPulseDataSource(
    private val context: Context,
    private val activeStreams: ConcurrentHashMap<String, ResolvedAudioStream>,
    private val streamPool: ActiveStreamPool,
) : BaseDataSource(/* isNetwork = */ true) {

    private var delegateDataSource: DataSource? = null
    private var currentUri: Uri = Uri.EMPTY

    override fun open(dataSpec: DataSpec): Long {
        currentUri = dataSpec.uri
        val raw = dataSpec.uri.toString()

        // Direct HLS or non-YouTube URLs pass straight through OkHttpDataSource
        if (!raw.contains("youtube.com") && !raw.contains("youtu.be") && !raw.startsWith("sonicpulse://")) {
            val okSource = OkHttpDataSource.Factory(NetworkClient.sharedOkHttpClient)
                .setDefaultRequestProperties(dataSpec.httpRequestHeaders)
                .createDataSource()
            delegateDataSource = okSource
            return okSource.open(dataSpec)
        }

        val videoId = SongItem.extractVideoId(raw)

        // 0. Instant zero-network playback if downloaded to device storage
        com.sonicpulse.music.download.SongDownloadManager.openDownloadedMediaSource(context, videoId)?.let { dlSource ->
            val pooled = streamPool.getOrCreate("download:$videoId") { dlSource }
            if (pooled !== dlSource) runCatching { dlSource.close() }
            val wrapped = BufferedAudioDataSource(SeekableMediaDataSource(pooled, isNetwork = false))
            delegateDataSource = wrapped
            return wrapped.open(dataSpec)
        }

        // 1. Instant zero-network playback if completely cached in DirectAudioCache
        DirectAudioCache.getCompleteFile(videoId)?.let { cachedFile ->
            val fileSource = streamPool.getOrCreate("cache:$videoId") { FileSeekableMediaSource(cachedFile) }
            val wrapped = BufferedAudioDataSource(SeekableMediaDataSource(fileSource, isNetwork = false))
            delegateDataSource = wrapped
            return wrapped.open(dataSpec)
        }

        // 2. Resolve stream (cached in StreamResolver if already resolved for this probe/seek).
        // The quality snapshot is taken once per open() so a cache commit is filed under the
        // quality that was actually played, even if the setting changed while it was buffering.
        val requestedQuality = DirectAudioCache.currentQuality
        val resolved = try {
            runBlocking {
                SonicPulseEngine.streamResolver.resolve(videoId, audioQuality = requestedQuality)
            }
        } catch (e: Exception) {
            throw IOException(e.message ?: "Failed to resolve audio stream", e)
        }
        activeStreams[videoId] = resolved

        if (resolved.isHls) {
            throw HlsFallbackException(resolved)
        }

        // 3. SABR stream — pooled across probes & seeks, auto-committed to DirectAudioCache on completion
        if (resolved.isSabr) {
            val bootstrap = resolved.sabrBootstrap ?: throw IOException("Missing SABR bootstrap")
            val sabrSource = streamPool.getOrCreate(videoId) {
                SabrInputStream(
                    mediaSize = bootstrap.contentLengthBytes ?: resolved.contentLengthBytes,
                    expectedDurationMs = bootstrap.durationMs,
                    streamFactory = { initial, pos ->
                        sabrAudioPlaybackChunks(
                            httpClient = SonicPulseEngine.httpClient,
                            bootstrap = bootstrap,
                            playbackPositionMs = pos,
                            initialPlayerTimeMs = initial,
                            tokenSupplier = resolved.sabrTokenSupplier,
                            onAttestationPending = resolved.onSabrAttestationPending,
                        )
                    },
                    tempDirectory = context.cacheDir,
                    externalPositionMs = { VideoPlaybackState.livePlaybackPositionMs },
                    onCompleteCacheFile = { copyFn ->
                        DirectAudioCache.commitCompleteBytes(videoId, requestedQuality, copyFn)
                    }
                )
            }
            val wrapped = BufferedAudioDataSource(SeekableMediaDataSource(sabrSource, isNetwork = true))
            delegateDataSource = wrapped
            return wrapped.open(dataSpec)
        }

        // 4. Direct HTTPS stream — bounded range chunks with Accept-Encoding: identity & 403 URL renewal
        val contentLength = resolved.contentLengthBytes ?: 0L
        val boundedHttp = resolved.url.startsWith("https://")
        if ((boundedHttp || resolved.requireBoundedRange || resolved.useRangeChunks) && contentLength > 0L) {
            val rangeSource = streamPool.getOrCreate(videoId) {
                HttpRangeInputStream(
                    httpClient = NetworkClient.directMediaHttpClient,
                    url = resolved.url,
                    requestHeaders = resolved.headers,
                    mediaSize = contentLength,
                    chunkSize = computeAudioChunkSize(resolved),
                    prefetchAhead = true,
                    targetRequestDurationMs = 10_000L,
                    renewUrl = {
                        val fresh = runCatching {
                            SonicPulseEngine.streamResolver.reportPlaybackFailure(
                                videoId = videoId,
                                clientName = resolved.clientName,
                                profileId = resolved.profileId,
                                httpStatus = 403
                            )
                            SonicPulseEngine.streamResolver.resolve(
                                videoId = videoId,
                                forceRefresh = true,
                                audioQuality = requestedQuality
                            )
                        }.getOrNull()
                        if (fresh != null && !fresh.isSabr && !fresh.isHls) {
                            activeStreams[videoId] = fresh
                            fresh.url to fresh.headers
                        } else {
                            null
                        }
                    },
                    tempDirectory = context.cacheDir,
                    onCompleteCacheFile = { completedFile ->
                        DirectAudioCache.commitCompleteFile(videoId, requestedQuality, completedFile)
                    }
                )
            }
            val wrapped = BufferedAudioDataSource(SeekableMediaDataSource(rangeSource, isNetwork = true))
            delegateDataSource = wrapped
            return wrapped.open(dataSpec)
        }

        // 5. Fallback OkHttpDataSource when content length is unknown
        Log.d(TAG, "Opening OkHttpDataSource fallback for $videoId client=${resolved.clientName}")
        val okSource = OkHttpDataSource.Factory(NetworkClient.directMediaHttpClient)
            .setDefaultRequestProperties(resolved.headers)
            .createDataSource()
        delegateDataSource = okSource
        val updatedSpec = dataSpec.buildUpon()
            .setUri(Uri.parse(resolved.url))
            .setHttpRequestHeaders(resolved.headers)
            .build()
        return okSource.open(updatedSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        return delegateDataSource?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
    }

    override fun getUri(): Uri = currentUri

    override fun close() {
        // NOTE: Do NOT close the pooled SeekableMediaSource here! ExoPlayer closes & reopens
        // DataSource during container probing and seeking. ActiveStreamPool manages its lifecycle.
        runCatching { delegateDataSource?.close() }
        delegateDataSource = null
    }

    private fun computeAudioChunkSize(resource: ResolvedAudioStream): Int {
        val limit = resource.rangeChunkSizeBytes.coerceIn(65_536L, 1_048_576L)
        val bitrate = resource.bitrate
        val size = resource.contentLengthBytes
        val duration = resource.durationSeconds?.takeIf { it > 0L }
        val bytesPerSec = bitrate?.takeIf { it > 0 }?.let { it.toLong() / 8L }
            ?: if (size != null && size > 0L && duration != null) size / duration else null
        return minOf(limit, bytesPerSec?.coerceIn(1L, Int.MAX_VALUE / 60L)?.times(60L) ?: limit).toInt()
    }

    class Factory(
        private val context: Context,
        private val activeStreams: ConcurrentHashMap<String, ResolvedAudioStream>,
        private val streamPool: ActiveStreamPool,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            SonicPulseDataSource(context.applicationContext, activeStreams, streamPool)
    }

    companion object {
        private const val TAG = "SonicPulseDataSource"
    }
}

@OptIn(UnstableApi::class)
private class SeekableMediaDataSource(
    private val source: SeekableMediaSource,
    isNetwork: Boolean,
) : BaseDataSource(isNetwork) {
    private var opened = false
    private var uri = Uri.EMPTY
    private var readPosition = 0L
    private var bytesRemaining = C.LENGTH_UNSET.toLong()

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        source.seekToMediaPosition(dataSpec.position)
        readPosition = dataSpec.position
        val available = source.mediaSize?.minus(dataSpec.position)?.coerceAtLeast(0L)
        bytesRemaining = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> available?.let { minOf(it, dataSpec.length) } ?: dataSpec.length
            available != null -> available
            else -> C.LENGTH_UNSET.toLong()
        }
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    private val isNetworkSource = isNetwork
    private var sampleStartNs = 0L
    private var sampleBytes = 0L

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val requested = if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
            length
        } else {
            minOf(length.toLong(), bytesRemaining).toInt()
        }
        if (isNetworkSource && sampleStartNs == 0L) {
            sampleStartNs = System.nanoTime()
        }
        val count = source.readAtMediaPosition(readPosition, buffer, offset, requested)
        if (count <= 0) return C.RESULT_END_OF_INPUT
        readPosition += count
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) bytesRemaining -= count
        if (isNetworkSource) {
            sampleBytes += count
            if (sampleBytes >= 64 * 1024L) {
                val elapsedMs = (System.nanoTime() - sampleStartNs) / 1_000_000L
                com.sonicpulse.music.data.NetworkQualityMonitor.recordTransfer(sampleBytes, elapsedMs)
                sampleStartNs = System.nanoTime()
                sampleBytes = 0L
            }
        }
        bytesTransferred(count)
        return count
    }

    override fun close() {
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    override fun getUri(): Uri = uri
}

@OptIn(UnstableApi::class)
private class BufferedAudioDataSource(
    private val upstream: DataSource,
) : DataSource by upstream {
    private val bytes = ByteArray(8 * 1024)
    private var position = 0
    private var limit = 0

    override fun open(dataSpec: DataSpec): Long {
        position = 0
        limit = 0
        return upstream.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (position == limit) {
            if (length >= bytes.size) return upstream.read(buffer, offset, length)
            val count = upstream.read(bytes, 0, bytes.size)
            if (count == C.RESULT_END_OF_INPUT) return count
            position = 0
            limit = count
        }
        val count = minOf(length, limit - position)
        bytes.copyInto(buffer, offset, position, position + count)
        position += count
        return count
    }
}

/**
 * Bounded-range DataSource for a pre-resolved [com.sonicpulse.music.data.DirectMediaTrack]
 * (either muxed progressive 360p MP4, adaptive video fMP4/WebM, or paired adaptive audio).
 * Uses [HttpRangeInputStream] with pinned header chunk and large startup probe so container headers
 * + first video keyframe arrive in a single HTTPS round trip and seeks never reload from 0:00.
 */
@OptIn(UnstableApi::class)
class DirectTrackDataSource(
    private val track: com.sonicpulse.music.data.DirectMediaTrack,
    private val quality: com.sonicpulse.music.data.VideoQuality,
    private val streamPool: ActiveStreamPool,
    private val isVideoTrack: Boolean,
) : BaseDataSource(/* isNetwork = */ true) {

    private var delegate: DataSource? = null
    private var openedUri: Uri = Uri.EMPTY

    override fun open(dataSpec: DataSpec): Long {
        openedUri = dataSpec.uri
        val contentLen = track.contentLengthBytes ?: 0L
        val poolKey = "vtrack:${track.videoId}:${track.itag}:${quality.name}"

        if (contentLen > 0L) {
            val clientLimit = track.rangeChunkSizeBytes.coerceIn(262_144L, 2_097_152L).toInt()
            val desiredChunk = when {
                !isVideoTrack -> 524_288
                quality.maxHeight <= 360 -> 786_432
                quality.maxHeight <= 720 -> 1_310_720
                else -> 1_835_008
            }
            val chunkBytes = minOf(desiredChunk, clientLimit)
            val startupBytes = when {
                !isVideoTrack -> 131_072
                quality.maxHeight <= 480 -> 262_144
                else -> 393_216
            }
            val ranged = streamPool.getOrCreate(poolKey) {
                HttpRangeInputStream(
                    httpClient = NetworkClient.directMediaHttpClient,
                    url = track.url,
                    requestHeaders = track.headers,
                    mediaSize = contentLen,
                    chunkSize = chunkBytes,
                    initialChunkSize = startupBytes,
                    prefetchAhead = true,
                    targetRequestDurationMs = 8_000L,
                    renewUrl = {
                        val refreshed = runCatching {
                            SonicPulseEngine.streamResolver.reportVideoPlaybackFailure(
                                videoId = track.videoId,
                                clientName = track.clientName,
                                profileId = null,
                                httpStatus = 403,
                                isSabrAttestation = false
                            )
                            SonicPulseEngine.streamResolver.resolveVideo(
                                videoId = track.videoId,
                                quality = quality,
                                forceRefresh = true
                            )
                        }.getOrNull()
                        val replacement = when (refreshed) {
                            is com.sonicpulse.music.data.ResolvedVideoStream.MuxedProgressive -> refreshed.track
                            is com.sonicpulse.music.data.ResolvedVideoStream.AdaptiveMerged ->
                                if (isVideoTrack) refreshed.videoTrack else refreshed.audioTrack
                            else -> null
                        }
                        replacement?.let { it.url to it.headers }
                    }
                )
            }
            val wrapped = BufferedAudioDataSource(SeekableMediaDataSource(ranged, isNetwork = true))
            delegate = wrapped
            return wrapped.open(dataSpec)
        }

        val okSource = OkHttpDataSource.Factory(NetworkClient.directMediaHttpClient)
            .setDefaultRequestProperties(track.headers)
            .createDataSource()
        delegate = okSource
        val updated = dataSpec.buildUpon()
            .setUri(Uri.parse(track.url))
            .setHttpRequestHeaders(track.headers)
            .build()
        return okSource.open(updated)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        delegate?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

    override fun getUri(): Uri = openedUri

    override fun close() {
        runCatching { delegate?.close() }
        delegate = null
    }

    class Factory(
        private val track: com.sonicpulse.music.data.DirectMediaTrack,
        private val quality: com.sonicpulse.music.data.VideoQuality,
        private val streamPool: ActiveStreamPool,
        private val isVideoTrack: Boolean,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            DirectTrackDataSource(track, quality, streamPool, isVideoTrack)
    }
}

/**
 * Pooled SABR DataSource for 2026 SABR Video + Audio playback (e.g. VISIONOS_SABR / WEB_REMIX_SABR),
 * paired inside Media3 [androidx.media3.exoplayer.source.MergingMediaSource].
 */
@OptIn(UnstableApi::class)
class SabrTrackDataSource(
    private val context: Context,
    private val stream: com.sonicpulse.music.data.ResolvedVideoStream.SabrMerged,
    private val streamPool: ActiveStreamPool,
    private val isVideoTrack: Boolean,
) : BaseDataSource(/* isNetwork = */ true) {

    private var delegate: DataSource? = null
    private var openedUri: Uri = Uri.EMPTY

    override fun open(dataSpec: DataSpec): Long {
        openedUri = dataSpec.uri
        val poolKey = if (isVideoTrack) {
            "sabr-v:${stream.videoId}:${stream.requestedQuality.name}"
        } else {
            "sabr-a:${stream.videoId}:${stream.requestedQuality.name}"
        }
        val mediaLen = if (isVideoTrack) {
            stream.videoContentLengthBytes ?: stream.bootstrap.selectedVideoContentLengthBytes
        } else {
            stream.audioContentLengthBytes ?: stream.bootstrap.contentLengthBytes
        }
        val sabrSource = streamPool.getOrCreate(poolKey) {
            SabrInputStream(
                mediaSize = mediaLen,
                expectedDurationMs = stream.bootstrap.durationMs,
                streamFactory = { initial, pos ->
                    if (isVideoTrack) {
                        sabrVideoPlaybackChunks(
                            httpClient = SonicPulseEngine.httpClient,
                            bootstrap = stream.bootstrap,
                            playbackClockMs = pos,
                            initialPlayerTimeMs = initial,
                            tokenSupplier = stream.tokenSupplier,
                            onAttestationPending = stream.onSabrAttestationPending,
                        )
                    } else {
                        sabrAudioPlaybackChunks(
                            httpClient = SonicPulseEngine.httpClient,
                            bootstrap = stream.bootstrap,
                            playbackPositionMs = pos,
                            initialPlayerTimeMs = initial,
                            tokenSupplier = stream.tokenSupplier,
                            onAttestationPending = stream.onSabrAttestationPending,
                        )
                    }
                },
                tempDirectory = context.cacheDir,
                externalPositionMs = { VideoPlaybackState.livePlaybackPositionMs },
                onCompleteCacheFile = null
            )
        }
        val wrapped = BufferedAudioDataSource(SeekableMediaDataSource(sabrSource, isNetwork = true))
        delegate = wrapped
        return wrapped.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        delegate?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

    override fun getUri(): Uri = openedUri

    override fun close() {
        runCatching { delegate?.close() }
        delegate = null
    }

    class Factory(
        private val context: Context,
        private val stream: com.sonicpulse.music.data.ResolvedVideoStream.SabrMerged,
        private val streamPool: ActiveStreamPool,
        private val isVideoTrack: Boolean,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            SabrTrackDataSource(context.applicationContext, stream, streamPool, isVideoTrack)
    }
}
