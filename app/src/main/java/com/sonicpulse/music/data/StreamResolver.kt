package com.sonicpulse.music.data

import android.util.Log
import com.metrolist.innertubex.InnerTube
import com.metrolist.innertubex.bodyAsTextLimited
import com.metrolist.innertubex.cipher.YouTubeCipherService
import com.metrolist.innertubex.extraction.AudioQuality
import com.metrolist.innertubex.extraction.ContentHints
import com.metrolist.innertubex.extraction.ExtractedStream
import com.metrolist.innertubex.extraction.PlaybackTrackingData
import com.metrolist.innertubex.extraction.StreamExtractor
import com.metrolist.innertubex.extraction.StreamResolveException
import com.metrolist.innertubex.extraction.TokenProvider
import com.metrolist.innertubex.extraction.strategy.ClientFailureKind
import com.metrolist.innertubex.extraction.strategy.ClientHealthScope
import com.metrolist.innertubex.extraction.strategy.PlaybackClientCatalog
import com.metrolist.innertubex.extraction.strategy.PlaybackTransport
import com.metrolist.innertubex.extraction.strategy.PoTokenProviderKind
import com.metrolist.innertubex.models.YouTubeClient
import com.metrolist.innertubex.sabr.SabrBootstrap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.encoding.Base64
import kotlin.time.Duration.Companion.milliseconds

data class ResolvedAudioStream(
    val videoId: String,
    val url: String,
    val headers: Map<String, String>,
    val contentLengthBytes: Long? = null,
    val itag: Int? = null,
    val mimeType: String? = null,
    val bitrate: Int? = null,
    val durationSeconds: Long? = null,
    val clientName: String = "unknown",
    val profileId: String = "unknown",
    val requireBoundedRange: Boolean = true,
    val useRangeChunks: Boolean = false,
    val rangeChunkSizeBytes: Long = 1_048_576L,
    val expiresAtMs: Long,
    val playbackTracking: PlaybackTrackingData? = null,
    val sabrBootstrap: SabrBootstrap? = null,
    val sabrTokenSupplier: (suspend () -> ByteArray?)? = null,
    val onSabrAttestationPending: (() -> Unit)? = null,
) {
    val isSabr: Boolean get() = sabrBootstrap != null
    val isHls: Boolean
        get() = !isSabr && (
            mimeType.orEmpty().contains("mpegurl", ignoreCase = true) ||
                url.contains("/hls_playlist/", ignoreCase = true) ||
                url.contains("/hls_variant/", ignoreCase = true) ||
                url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
            )
}

object WebPoTokenHealth {
    const val TOKENLESS_AUDIO_CLIENT = "VISIONOS_0_1"
    const val TOKENLESS_AUDIO_PROFILE = "VISIONOS_0_1__nopo"
    private const val REJECTION_TTL_MS = 30 * 60_000L

    @Volatile
    private var rejectedUntilMs = 0L

    fun recordRejection() {
        rejectedUntilMs = System.currentTimeMillis() + REJECTION_TTL_MS
    }

    fun tokensRejected(): Boolean = System.currentTimeMillis() < rejectedUntilMs

    fun reset() {
        rejectedUntilMs = 0L
    }
}

class StreamResolver(
    private val extractor: StreamExtractor,
    private val innerTube: InnerTube,
    private val tokenProvider: TokenProvider?,
    private val clientHealthTracker: ClientHealthTracker,
    private val cipherService: YouTubeCipherService,
) {
    private val stateMutex = Mutex()
    private val resourceCache = LinkedHashMap<String, ResolvedAudioStream>()
    private val videoResourceCache = LinkedHashMap<String, ResolvedVideoStream>()
    private val liveVideoLookup = ConcurrentHashMap<String, ResolvedVideoStream>()
    private val inFlightVideo = ConcurrentHashMap<String, Deferred<ResolvedVideoStream>>()
    private val failedProfiles = ConcurrentHashMap<String, MutableMap<String, Long>>()

    suspend fun resolve(
        videoId: String,
        forceRefresh: Boolean = false,
        audioQuality: AudioQuality = AudioQuality.AUTO,
    ): ResolvedAudioStream = withContext(Dispatchers.IO) {
        val nowMs = System.currentTimeMillis()
        val sessionGen = innerTube.sessionSnapshot().generation
        val cacheKey = "$videoId:$sessionGen:${audioQuality.name}"

        if (!forceRefresh) {
            stateMutex.withLock {
                resourceCache[cacheKey]?.let { cached ->
                    if (nowMs < cached.expiresAtMs - CACHE_EXPIRY_SAFETY_WINDOW_MS) {
                        return@withContext cached
                    }
                    resourceCache.remove(cacheKey)
                }
            }
        } else {
            stateMutex.withLock {
                resourceCache.keys.removeAll { it.startsWith("$videoId:") }
            }
        }

        val resolved = withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
            resolveUncached(videoId, audioQuality)
        } ?: throw StreamResolveException(
            reason = StreamResolveException.Reason.NETWORK,
            message = "Timed out resolving audio stream"
        )

        stateMutex.withLock {
            while (resourceCache.size >= MAX_CACHE_ENTRIES) {
                resourceCache.remove(resourceCache.keys.first())
            }
            resourceCache[cacheKey] = resolved
        }
        resolved
    }

    suspend fun reportPlaybackFailure(
        videoId: String,
        clientName: String?,
        profileId: String?,
        httpStatus: Int?,
        isSabrAttestation: Boolean = false,
    ) {
        val untokenizedProfile403 = httpStatus == 403 && profileId?.endsWith("_nopo") == true
        if (isSabrAttestation || (httpStatus == 403 && profileId?.endsWith("__po") == true)) {
            WebPoTokenHealth.recordRejection()
        }

        val directProfile = PlaybackClientCatalog.manifests
            .firstOrNull { it.id == PlaybackClientCatalog.manifestIdFromProfileId(profileId) }
            ?.transports
            ?.contains(PlaybackTransport.DIRECT) == true

        val failureKeys = buildSet {
            if (httpStatus == 410) return@buildSet
            profileId?.takeIf { it.isNotBlank() }?.let(::add)
            if ((!untokenizedProfile403 && httpStatus == 403 && !directProfile) || isEmpty()) {
                clientName?.takeIf { it.isNotBlank() }?.let(::add)
            }
        }

        stateMutex.withLock {
            resourceCache.keys.removeAll { it.startsWith("$videoId:") }
        }

        if (failureKeys.isNotEmpty()) {
            val expiresAt = System.currentTimeMillis() + FAILED_PROFILE_TTL_MS
            val map = failedProfiles.getOrPut(videoId) { ConcurrentHashMap() }
            failureKeys.forEach { map[it] = expiresAt }
        }

        if (httpStatus == 403 && !untokenizedProfile403) {
            runCatching { tokenProvider?.invalidateAttestation() }
            runCatching { cipherService.refreshAfterStreamRejection() }
        }

        if (httpStatus != 410) {
            PlaybackClientCatalog.manifestIdFromProfileId(profileId)?.let { manifestId ->
                val kind = when {
                    httpStatus == 403 -> ClientFailureKind.MEDIA_FORBIDDEN
                    isSabrAttestation -> ClientFailureKind.TOKEN
                    else -> ClientFailureKind.MEDIA_FAILURE
                }
                clientHealthTracker.recordFailure(
                    manifestId,
                    kind,
                    ClientHealthScope.from(ContentHints(), innerTube.hasSapCookieAuth())
                )
            }
        }
        Log.w(TAG, "Recorded failure videoId=$videoId client=$clientName profile=$profileId http=$httpStatus excluded=$failureKeys")
    }

    fun reportPlaybackSuccess(profileId: String?) {
        PlaybackClientCatalog.manifestIdFromProfileId(profileId)?.let { manifestId ->
            clientHealthTracker.recordSuccess(
                manifestId,
                ClientHealthScope.from(ContentHints(), innerTube.hasSapCookieAuth())
            )
        }
    }

    fun clearFailuresForVideo(videoId: String) {
        failedProfiles.remove(videoId)
    }

    suspend fun clearAll() {
        stateMutex.withLock {
            resourceCache.clear()
            videoResourceCache.clear()
        }
        liveVideoLookup.clear()
        failedProfiles.clear()
        WebPoTokenHealth.reset()
        runCatching { tokenProvider?.invalidateAttestation() }
    }

    /**
     * Lock-free instant lookup for [PlaybackService]'s MediaSourceFactory once [resolveVideo]
     * has pre-warmed or prepared the active video stream.
     */
    fun peekResolvedVideo(videoId: String, quality: VideoQuality): ResolvedVideoStream? {
        val nowMs = System.currentTimeMillis()
        val key = "$videoId:${quality.name}"
        return liveVideoLookup[key]?.takeIf { nowMs < it.expiresAtMs - CACHE_EXPIRY_SAFETY_WINDOW_MS }
    }

    fun evictVideo(videoId: String) {
        liveVideoLookup.keys.removeAll { it.startsWith("$videoId:") }
    }

    /**
     * Resolves a playable video stream at [quality] (defaulting to 360p).
     * Deduplicates concurrent pre-warm and user-tap calls on the same (videoId, quality).
     */
    suspend fun resolveVideo(
        videoId: String,
        quality: VideoQuality = AccountPrefs.videoQuality,
        forceRefresh: Boolean = false,
    ): ResolvedVideoStream = withContext(Dispatchers.IO) {
        val nowMs = System.currentTimeMillis()
        val sessionGen = innerTube.sessionSnapshot().generation
        val cacheKey = "$videoId:$sessionGen:${quality.name}"
        val liveKey = "$videoId:${quality.name}"

        if (!forceRefresh) {
            liveVideoLookup[liveKey]?.let { fast ->
                if (nowMs < fast.expiresAtMs - CACHE_EXPIRY_SAFETY_WINDOW_MS) {
                    return@withContext fast
                }
            }
            stateMutex.withLock {
                videoResourceCache[cacheKey]?.let { cached ->
                    if (nowMs < cached.expiresAtMs - CACHE_EXPIRY_SAFETY_WINDOW_MS) {
                        liveVideoLookup[liveKey] = cached
                        return@withContext cached
                    }
                    videoResourceCache.remove(cacheKey)
                }
            }
        } else {
            evictVideo(videoId)
            stateMutex.withLock {
                videoResourceCache.keys.removeAll { it.startsWith("$videoId:") }
            }
        }

        // Coalesce with any already-running prewarm for the exact same (videoId, quality)
        val existing = if (!forceRefresh) inFlightVideo[cacheKey] else null
        if (existing != null && existing.isActive) {
            runCatching { return@withContext existing.await() }
        }

        coroutineScope {
            val job = async {
                withTimeoutOrNull(VIDEO_RESOLVE_TIMEOUT_MS) {
                    resolveVideoUncached(videoId, quality)
                } ?: throw StreamResolveException(
                    reason = StreamResolveException.Reason.NETWORK,
                    message = "Timed out resolving video stream"
                )
            }
            inFlightVideo[cacheKey] = job
            try {
                val resolved = job.await()
                liveVideoLookup[liveKey] = resolved
                stateMutex.withLock {
                    while (videoResourceCache.size >= MAX_VIDEO_CACHE_ENTRIES) {
                        videoResourceCache.remove(videoResourceCache.keys.first())
                    }
                    videoResourceCache[cacheKey] = resolved
                }
                resolved
            } finally {
                inFlightVideo.remove(cacheKey, job)
            }
        }
    }

    private suspend fun resolveUncached(
        videoId: String,
        audioQuality: AudioQuality,
    ): ResolvedAudioStream {
        val nowMs = System.currentTimeMillis()
        val hints = ContentHints(wantVideo = false)
        val excludedClients = failedProfiles[videoId]
            ?.filterValues { it > nowMs }
            ?.keys
            .orEmpty()

        val scope = ClientHealthScope.from(hints, innerTube.hasSapCookieAuth())
        val coolingClients = clientHealthTracker.clientsInCooldown(scope) - excludedClients
        val deferredProfiles = CUTOFF_PROFILES

        var lastFailure: StreamResolveException? = null

        suspend fun extract(exclusions: Set<String>, retryHints: ContentHints = hints): ExtractedStream? =
            try {
                extractor.extract(videoId, retryHints, exclusions, audioQuality)
            } catch (error: StreamResolveException) {
                if (error.reason == StreamResolveException.Reason.NETWORK) throw error
                lastFailure = error
                null
            }

        suspend fun extractPreferred(retryHints: ContentHints = hints): ExtractedStream? =
            extract(excludedClients + coolingClients + deferredProfiles, retryHints)
                ?: if (coolingClients.isNotEmpty()) {
                    extract(
                        excludedClients + deferredProfiles +
                            PlaybackClientCatalog.manifests
                                .filterNot { it.id in coolingClients || it.client.clientName in coolingClients }
                                .flatMap { listOf("${it.id}__po", "${it.id}__nopo") },
                        retryHints
                    )
                } else {
                    null
                }

        suspend fun extractAutomaticAudio(): ExtractedStream? = coroutineScope {
            suspend fun attempt(retryHints: ContentHints): Result<ExtractedStream?> =
                try {
                    Result.success(extractPreferred(retryHints))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Result.failure(error)
                }

            val direct = async { attempt(hints) }
            var sabr: Deferred<Result<ExtractedStream?>>? = null
            try {
                withTimeoutOrNull(DIRECT_AUDIO_TIMEOUT_MS) { direct.await() }
                    ?.let { return@coroutineScope it.getOrThrow() }
                sabr = async { attempt(hints.copy(sabrFirst = true)) }
                val pending = mutableListOf(direct, sabr)
                var failure: Throwable? = null
                while (pending.isNotEmpty()) {
                    val (completed, result) = select {
                        pending.forEach { candidate -> candidate.onAwait { candidate to it } }
                    }
                    pending.remove(completed)
                    result.getOrNull()?.let { return@coroutineScope it }
                    result.exceptionOrNull()?.let { failure = it }
                }
                failure?.let { throw it }
                null
            } finally {
                direct.cancel()
                sabr?.cancel()
            }
        }

        // When LOW (Data saver) is requested, strictly prefer a real low-bitrate (~48-70 kbps)
        // adaptive audio stream (Opus itag 249/250 or AAC itag 139).
        // InnerTubeX's FormatSelectors filters audio/mp4 first for AudioQuality.LOW, which picks
        // itag 140 (~131 kbps) even when 48-70 kbps Opus/AAC exists — so we explicitly select
        // low-bitrate formats here from direct-URL clients first.
        if (audioQuality == AudioQuality.LOW) {
            resolveDirectAdaptiveFormat(
                videoId = videoId,
                preferLowestBitrate = true,
                excludedClients = excludedClients,
            )?.let { lowStream ->
                Log.d(
                    TAG,
                    "Resolved strict LOW stream for $videoId via ${lowStream.clientName} itag=${lowStream.itag} bitrate=${lowStream.bitrate}"
                )
                return lowStream
            }
        }

        val tokenlessStream = if (
            WebPoTokenHealth.tokensRejected() &&
            WebPoTokenHealth.TOKENLESS_AUDIO_PROFILE !in excludedClients
        ) {
            runCatching {
                withTimeoutOrNull(TOKENLESS_AUDIO_TIMEOUT_MS) {
                    extract(
                        excludedClients,
                        hints.copy(playbackClientOverrideId = WebPoTokenHealth.TOKENLESS_AUDIO_CLIENT)
                    )
                }
            }.getOrNull()
        } else {
            null
        }

        val preferredStream = tokenlessStream ?: withTimeoutOrNull(PREFERRED_CLIENT_TIMEOUT_MS) {
            if (hints.allowSabr) extractAutomaticAudio() else extractPreferred()
        }

        val stream = preferredStream ?: extract(
            excludedClients +
                PlaybackClientCatalog.manifests
                    .flatMap { listOf("${it.id}__po", "${it.id}__nopo") }
                    .filterNot { it in deferredProfiles }
        )

        if (stream != null) {
            Log.d(TAG, "Resolved $videoId via client=${stream.clientName} profile=${stream.profileId} bitrate=${stream.bitrate} sabr=${stream.sabrBootstrap != null}")
            return stream.toResolvedAudioStream(videoId)
        }

        // Direct adaptive multi-client rescue for tracks where InnerTubeExtractor failed
        resolveDirectAdaptiveFormat(
            videoId = videoId,
            preferLowestBitrate = audioQuality == AudioQuality.LOW,
            excludedClients = excludedClients,
        )?.let { rescued ->
            Log.d(TAG, "Rescued $videoId via direct adaptive fallback client=${rescued.clientName} itag=${rescued.itag}")
            return rescued
        }

        // Android HLS fallback
        resolveAndroidHlsFallback(videoId)?.let { hls ->
            Log.d(TAG, "Resolved $videoId via Android HLS fallback")
            return hls
        }

        lastFailure?.let { failure ->
            if (failure.reason == StreamResolveException.Reason.UNAVAILABLE) {
                clientHealthTracker.forgivePlayabilityFailuresSince(nowMs)
            }
            throw failure
        }

        throw StreamResolveException(
            reason = StreamResolveException.Reason.NO_PLAYABLE_STREAM,
            message = "No playable audio stream found"
        )
    }

    /**
     * Queries direct adaptive audio formats from clients that return unencrypted direct URLs.
     * Used in two cases:
     * 1. Strict LOW (Data Saver) mode -> picks ~48-70 kbps (itag 249/139/250) instead of 131-148 kbps.
     * 2. Multi-client rescue when InnerTubeExtractor fails on a song.
     */
    private suspend fun resolveDirectAdaptiveFormat(
        videoId: String,
        preferLowestBitrate: Boolean,
        excludedClients: Set<String> = emptySet(),
    ): ResolvedAudioStream? {
        val clients = listOf(
            YouTubeClient.ANDROID_VR_NO_AUTH,
            YouTubeClient.ANDROID_VR_1_65_10,
            YouTubeClient.VISIONOS_0_1,
            YouTubeClient.VISIONOS,
            YouTubeClient.TVHTML5_SIMPLY_EMBEDDED_PLAYER,
            YouTubeClient.IOS,
            YouTubeClient.ANDROID,
        )
        for (client in clients) {
            currentCoroutineContext().ensureActive()
            val profileId = "${client.clientName}_DIRECT_${if (preferLowestBitrate) "LOW" else "RESCUE"}"
            if (profileId in excludedClients || client.clientName in excludedClients) continue
            val candidate = try {
                val responseText = innerTube.player(client, videoId)
                    .bodyAsTextLimited(4 * 1024 * 1024)
                val root = NetworkClient.sharedJson.parseToJsonElement(responseText).jsonObject
                val playability = (root["playabilityStatus"] as? JsonObject)
                    ?.get("status")
                    ?.let { (it as? JsonPrimitive)?.contentOrNull }
                if (playability != null && playability != "OK") continue

                val streamingData = root["streamingData"] as? JsonObject ?: continue
                val formats = streamingData["adaptiveFormats"] as? kotlinx.serialization.json.JsonArray ?: continue
                val durationSec = (root["videoDetails"] as? JsonObject)
                    ?.get("lengthSeconds")
                    ?.let { (it as? JsonPrimitive)?.contentOrNull?.toLongOrNull() }

                data class DirectAudioCandidate(
                    val url: String,
                    val itag: Int,
                    val mimeType: String,
                    val bitrate: Int,
                    val contentLength: Long?,
                )

                val audioFormats = formats.mapNotNull { el ->
                    val obj = el as? JsonObject ?: return@mapNotNull null
                    val url = (obj["url"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.startsWith("https://") }
                        ?: return@mapNotNull null
                    val mime = (obj["mimeType"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    if (!mime.startsWith("audio/", ignoreCase = true)) return@mapNotNull null
                    val itag = (obj["itag"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0
                    val bitrate = (obj["averageBitrate"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                        ?: (obj["bitrate"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                        ?: 0
                    val clen = (obj["contentLength"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
                    DirectAudioCandidate(url, itag, mime, bitrate, clen)
                }

                if (audioFormats.isEmpty()) continue

                val chosen = if (preferLowestBitrate) {
                    // Strictly prefer ~48-70 kbps Opus/AAC (itag 249, 139, 250, 600, 599)
                    audioFormats
                        .filter { it.bitrate in 24_000..90_000 || it.itag in setOf(249, 139, 250, 600, 599) }
                        .minWithOrNull(
                            compareBy<DirectAudioCandidate>(
                                {
                                    when (it.itag) {
                                        249 -> 0 // ~50 kbps Opus (best low-bitrate quality)
                                        139 -> 1 // ~48 kbps AAC
                                        250 -> 2 // ~70 kbps Opus
                                        600 -> 3 // ~35 kbps Opus
                                        599 -> 4 // ~32 kbps AAC
                                        else -> 5
                                    }
                                },
                                { it.bitrate.takeIf { b -> b > 0 } ?: Int.MAX_VALUE }
                            )
                        )
                        ?: continue // If this client only had high-bitrate formats, try the next client
                } else {
                    audioFormats.maxByOrNull { it.bitrate }
                } ?: continue

                ResolvedAudioStream(
                    videoId = videoId,
                    url = chosen.url,
                    headers = mapOf("User-Agent" to client.userAgent),
                    contentLengthBytes = chosen.contentLength,
                    itag = chosen.itag,
                    mimeType = chosen.mimeType.substringBefore(';').trim(),
                    bitrate = chosen.bitrate.takeIf { it > 0 },
                    durationSeconds = durationSec,
                    clientName = client.clientName,
                    profileId = profileId,
                    requireBoundedRange = true,
                    useRangeChunks = false,
                    expiresAtMs = System.currentTimeMillis() + 5 * 60_000L,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Direct adaptive check (${client.clientName}) failed for $videoId: ${e.message}")
                null
            }
            if (candidate != null) return candidate
        }
        return null
    }

    private suspend fun resolveAndroidHlsFallback(videoId: String): ResolvedAudioStream? =
        try {
            val responseText = innerTube.player(YouTubeClient.ANDROID, videoId)
                .bodyAsTextLimited(4 * 1024 * 1024)
            val root = NetworkClient.sharedJson.parseToJsonElement(responseText).jsonObject
            val hlsUrl = (root["streamingData"] as? JsonObject)
                ?.get("hlsManifestUrl")
                ?.let { (it as? JsonPrimitive)?.contentOrNull }
                ?.takeIf { it.isNotBlank() }
                ?: return null
            val durationSec = (root["videoDetails"] as? JsonObject)
                ?.get("lengthSeconds")
                ?.let { (it as? JsonPrimitive)?.contentOrNull?.toLongOrNull() }
            ResolvedAudioStream(
                videoId = videoId,
                url = hlsUrl,
                headers = mapOf("User-Agent" to YouTubeClient.ANDROID.userAgent),
                mimeType = "application/x-mpegURL",
                durationSeconds = durationSec,
                clientName = YouTubeClient.ANDROID.clientName,
                profileId = "ANDROID_HLS",
                requireBoundedRange = false,
                expiresAtMs = System.currentTimeMillis() + 5 * 60_000L,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Android HLS fallback failed: ${e::class.simpleName}")
            null
        }

    private fun ExtractedStream.toResolvedAudioStream(videoId: String): ResolvedAudioStream {
        val bootstrap = sabrBootstrap
        val tokenSupplier = bootstrap
            ?.takeIf { it.poToken == null }
            ?.let { buildSabrTokenSupplier(it, profileId) }
        val attestationReported = AtomicBoolean(false)
        val expiryMs = expiresAt?.toEpochMilliseconds()
            ?: (System.currentTimeMillis() + FALLBACK_RESOURCE_TTL_MS)
        return ResolvedAudioStream(
            videoId = videoId,
            url = audioUrl,
            headers = headers,
            contentLengthBytes = contentLengthBytes ?: bootstrap?.contentLengthBytes,
            itag = itag,
            mimeType = mimeType ?: bootstrap?.mimeType,
            bitrate = bitrate,
            durationSeconds = mediaMetadata?.durationSeconds ?: bootstrap?.durationMs?.div(1000L),
            clientName = clientName,
            profileId = profileId,
            requireBoundedRange = requireBoundedRange,
            useRangeChunks = useRangeChunks,
            rangeChunkSizeBytes = rangeChunkSizeBytes,
            expiresAtMs = expiryMs,
            playbackTracking = playbackTracking,
            sabrBootstrap = bootstrap,
            sabrTokenSupplier = tokenSupplier,
            onSabrAttestationPending = if (bootstrap != null) {
                {
                    if (attestationReported.compareAndSet(false, true)) {
                        WebPoTokenHealth.recordRejection()
                    }
                }
            } else {
                null
            },
        )
    }

    private fun buildSabrTokenSupplier(
        bootstrap: SabrBootstrap,
        profileId: String,
    ): (suspend () -> ByteArray?)? {
        if (bootstrap.poToken != null || tokenProvider == null) return null
        val manifest = PlaybackClientCatalog.findManifest(profileId.substringBefore("__")) ?: return null
        val kinds = manifest.poTokens.gvs.providers.ifEmpty { setOf(PoTokenProviderKind.WEBPAGE_ATTESTATION) }
        if (kinds.none { it in tokenProvider.capabilities.providers }) return null
        val session = innerTube.sessionSnapshot()
        val mintMutex = Mutex()
        return supplier@{
            mintMutex.withLock {
                if (innerTube.sessionSnapshot().generation != session.generation) return@supplier null
                val visitor = bootstrap.tokenVisitorData?.takeIf(String::isNotBlank)
                    ?: session.visitorData?.takeIf(String::isNotBlank)
                    ?: innerTube.fetchFreshVisitorData(session)
                    ?: return@supplier null
                val cookie = session.cookie.takeIf { manifest.request.cookies }
                val result = tokenProvider.peekCachedPoToken(bootstrap.videoId, visitor, cookie)
                    ?: tokenProvider.getPoToken(bootstrap.videoId, visitor, cookie)
                if (result?.visitorData != visitor) return@supplier null
                val token = result.streamingDataToken
                if (token.isBlank() || token.length > 21848) return@supplier null
                val standard = token.replace('-', '+').replace('_', '/')
                val padded = standard.padEnd(standard.length + (4 - standard.length % 4) % 4, '=')
                Base64.decode(padded).takeIf { it.isNotEmpty() && it.size <= 16 * 1024 }
            }
        }
    }

    private suspend fun resolveVideoUncached(
        videoId: String,
        quality: VideoQuality,
    ): ResolvedVideoStream = coroutineScope {
        // Fast primary client first (single HTTP call ~200 ms in 95% of cases)
        tryExtractVideoFromClient(YouTubeClient.ANDROID_VR_NO_AUTH, videoId, quality)?.let {
            return@coroutineScope it
        }

        // Hedged parallel wave across IOS (direct + HLS) and ANDROID_VR_1_65_10
        val waveA = async { tryExtractVideoFromClient(YouTubeClient.ANDROID_VR_1_65_10, videoId, quality) }
        val waveB = async { tryExtractVideoFromClient(YouTubeClient.IOS, videoId, quality) }
        val firstWave = listOf(waveA, waveB)
        val pending = firstWave.toMutableList()
        while (pending.isNotEmpty()) {
            val (done, value) = select {
                pending.forEach { d -> d.onAwait { d to it } }
            }
            pending.remove(done)
            if (value != null) {
                pending.forEach { it.cancel() }
                return@coroutineScope value
            }
        }

        // Rescue clients
        val rescueClients = listOf(
            YouTubeClient.VISIONOS_0_1,
            YouTubeClient.ANDROID,
            YouTubeClient.VISIONOS,
            YouTubeClient.TVHTML5_SIMPLY_EMBEDDED_PLAYER,
        )
        for (client in rescueClients) {
            currentCoroutineContext().ensureActive()
            tryExtractVideoFromClient(client, videoId, quality)?.let { return@coroutineScope it }
        }

        throw StreamResolveException(
            reason = StreamResolveException.Reason.NO_PLAYABLE_STREAM,
            message = "No playable video stream found for $videoId"
        )
    }

    private suspend fun tryExtractVideoFromClient(
        client: YouTubeClient,
        videoId: String,
        quality: VideoQuality,
    ): ResolvedVideoStream? {
        return try {
            val responseText = withTimeoutOrNull(CLIENT_VIDEO_ATTEMPT_TIMEOUT_MS) {
                innerTube.player(client, videoId, setLogin = client.loginSupported && AccountPrefs.isLoggedIn())
                    .bodyAsTextLimited(4 * 1024 * 1024)
            } ?: return null

            val root = NetworkClient.sharedJson.parseToJsonElement(responseText).jsonObject
            val status = (root["playabilityStatus"] as? JsonObject)
                ?.get("status")
                ?.let { (it as? JsonPrimitive)?.contentOrNull }
            if (status != null && status != "OK") return null

            val streamingData = root["streamingData"] as? JsonObject ?: return null
            val expiresInSec = (streamingData["expiresInSeconds"] as? JsonPrimitive)
                ?.contentOrNull?.toLongOrNull() ?: 21_600L
            val expiresAtMs = System.currentTimeMillis() + (expiresInSec * 1000L).coerceIn(60_000L, 5 * 3_600_000L)
            val durationSec = (root["videoDetails"] as? JsonObject)
                ?.get("lengthSeconds")
                ?.let { (it as? JsonPrimitive)?.contentOrNull?.toLongOrNull() }
            val headers = mapOf("User-Agent" to client.userAgent)

            val muxedArray = streamingData["formats"] as? kotlinx.serialization.json.JsonArray
            val adaptiveArray = streamingData["adaptiveFormats"] as? kotlinx.serialization.json.JsonArray

            val muxedTracks = parseDirectTracks(
                array = muxedArray,
                videoId = videoId,
                headers = headers,
                durationSec = durationSec,
                clientName = client.clientName,
                wantVideo = true
            )
            val adaptiveVideo = parseDirectTracks(
                array = adaptiveArray,
                videoId = videoId,
                headers = headers,
                durationSec = durationSec,
                clientName = client.clientName,
                wantVideo = true
            )
            val adaptiveAudio = parseDirectTracks(
                array = adaptiveArray,
                videoId = videoId,
                headers = headers,
                durationSec = durationSec,
                clientName = client.clientName,
                wantVideo = false
            )

            // 1. Instant 360p Fast-Path: Muxed Progressive MP4 (itag 18 = H.264 360p + AAC in 1 connection)
            if (quality == VideoQuality.P360) {
                val muxed360 = muxedTracks.firstOrNull {
                    it.itag == 18 || (it.nominalHeight in 300..400 && codecRank(it.mimeType) == 0)
                }
                if (muxed360 != null) {
                    Log.d(TAG, "Resolved instant 360p muxed video for $videoId via ${client.clientName} (itag=${muxed360.itag})")
                    return ResolvedVideoStream.MuxedProgressive(
                        videoId = videoId,
                        requestedQuality = quality,
                        track = muxed360,
                        actualHeight = muxed360.nominalHeight.takeIf { it > 0 } ?: 360,
                        width = muxed360.width.takeIf { it > 0 } ?: 640,
                        durationSeconds = durationSec,
                        expiresAtMs = expiresAtMs,
                        clientName = client.clientName,
                    )
                }
            }

            // 2. Adaptive Merged Video + Audio (supports 144p, 240p, 360p, 480p, 720p, 1080p)
            if (adaptiveVideo.isNotEmpty() && adaptiveAudio.isNotEmpty()) {
                val target = quality.maxHeight
                val fitting = adaptiveVideo.filter { it.nominalHeight in 1..target }
                val chosenVideo = if (fitting.isNotEmpty()) {
                    fitting.minWithOrNull(
                        compareByDescending<DirectMediaTrack> { it.nominalHeight }
                            .thenBy { codecRank(it.mimeType) }
                            .thenByDescending { it.bitrate }
                    )
                } else {
                    adaptiveVideo.minWithOrNull(
                        compareBy<DirectMediaTrack> { if (it.nominalHeight > 0) it.nominalHeight else Int.MAX_VALUE }
                            .thenBy { codecRank(it.mimeType) }
                    )
                }

                val chosenAudio = adaptiveAudio.minWithOrNull(
                    compareBy<DirectMediaTrack>(
                        {
                            when (it.itag) {
                                140 -> 0 // ~128 kbps AAC MP4 (rock-solid A/V sync & universal hardware decode)
                                251 -> 1 // ~160 kbps Opus WebM
                                250 -> 2 // ~70 kbps Opus
                                139 -> 3 // ~48 kbps AAC
                                else -> 4
                            }
                        },
                        { -it.bitrate }
                    )
                )

                if (chosenVideo != null && chosenAudio != null) {
                    Log.d(
                        TAG,
                        "Resolved adaptive video for $videoId via ${client.clientName}: ${chosenVideo.nominalHeight}p (itag=${chosenVideo.itag}) + audio itag=${chosenAudio.itag}"
                    )
                    return ResolvedVideoStream.AdaptiveMerged(
                        videoId = videoId,
                        requestedQuality = quality,
                        videoTrack = chosenVideo,
                        audioTrack = chosenAudio,
                        actualHeight = chosenVideo.nominalHeight.takeIf { it > 0 } ?: target,
                        width = chosenVideo.width.takeIf { it > 0 } ?: quality.maxWidth,
                        durationSeconds = durationSec,
                        expiresAtMs = expiresAtMs,
                        clientName = client.clientName,
                    )
                }
            }

            // 3. Muxed fallback if adaptive wasn't available
            if (muxedTracks.isNotEmpty()) {
                val chosenMuxed = muxedTracks
                    .filter { it.nominalHeight <= quality.maxHeight }
                    .maxByOrNull { it.nominalHeight }
                    ?: muxedTracks.minByOrNull { it.nominalHeight }
                if (chosenMuxed != null) {
                    return ResolvedVideoStream.MuxedProgressive(
                        videoId = videoId,
                        requestedQuality = quality,
                        track = chosenMuxed,
                        actualHeight = chosenMuxed.nominalHeight.takeIf { it > 0 } ?: 360,
                        width = chosenMuxed.width.takeIf { it > 0 } ?: 640,
                        durationSeconds = durationSec,
                        expiresAtMs = expiresAtMs,
                        clientName = client.clientName,
                    )
                }
            }

            // 4. Multi-variant HLS fallback (.m3u8) constrained by quality maxHeight
            val hlsUrl = (streamingData["hlsManifestUrl"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it.startsWith("https://") }
            if (hlsUrl != null) {
                Log.d(TAG, "Resolved HLS video fallback for $videoId via ${client.clientName} (cap=${quality.maxHeight}p)")
                return ResolvedVideoStream.Hls(
                    videoId = videoId,
                    requestedQuality = quality,
                    hlsUrl = hlsUrl,
                    headers = headers,
                    maxHeight = quality.maxHeight,
                    maxWidth = quality.maxWidth,
                    durationSeconds = durationSec,
                    expiresAtMs = expiresAtMs,
                    clientName = client.clientName,
                )
            }

            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Video extract (${client.clientName}) failed for $videoId: ${e.message}")
            null
        }
    }

    private fun parseDirectTracks(
        array: kotlinx.serialization.json.JsonArray?,
        videoId: String,
        headers: Map<String, String>,
        durationSec: Long?,
        clientName: String,
        wantVideo: Boolean,
    ): List<DirectMediaTrack> {
        if (array == null) return emptyList()
        return array.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val url = (obj["url"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.startsWith("https://") }
                ?: return@mapNotNull null
            val rawMime = (obj["mimeType"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val isVideo = rawMime.startsWith("video/", ignoreCase = true)
            val isAudio = rawMime.startsWith("audio/", ignoreCase = true)
            if (wantVideo != isVideo && (wantVideo || !isAudio)) return@mapNotNull null

            val itag = (obj["itag"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0
            val bitrate = (obj["averageBitrate"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                ?: (obj["bitrate"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                ?: 0
            val clen = (obj["contentLength"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
                ?: CLEN_REGEX.find(url)?.groupValues?.getOrNull(1)?.toLongOrNull()
            val w = (obj["width"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0
            val h = (obj["height"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0
            val qLabel = (obj["qualityLabel"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val nominal = if (wantVideo) parseNominalHeight(qLabel, w, h, itag) else 0

            DirectMediaTrack(
                videoId = videoId,
                url = url,
                headers = headers,
                contentLengthBytes = clen,
                itag = itag,
                mimeType = rawMime,
                bitrate = bitrate,
                width = w,
                height = h,
                nominalHeight = nominal,
                durationSeconds = durationSec,
                clientName = clientName,
            )
        }
    }

    private fun parseNominalHeight(qualityLabel: String, width: Int, height: Int, itag: Int): Int {
        QUALITY_LABEL_REGEX.find(qualityLabel)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
            if (it in 120..4320) return it
        }
        when (itag) {
            160, 278, 394 -> return 144
            133, 242, 395 -> return 240
            18, 134, 243, 396 -> return 360
            135, 244, 397 -> return 480
            22, 136, 247, 298, 302, 398 -> return 720
            137, 248, 299, 303, 399 -> return 1080
        }
        if (width > 0 && height > 0) {
            val longEdge = maxOf(width, height)
            return when {
                longEdge >= 1800 -> 1080
                longEdge >= 1180 -> 720
                longEdge >= 780 -> 480
                longEdge >= 560 -> 360
                longEdge >= 380 -> 240
                else -> 144
            }
        }
        return height
    }

    /** Hardware decoder preference: 0 = H.264 AVC (fastest), 1 = VP9, 2 = other/AV1. */
    private fun codecRank(rawMimeType: String): Int {
        val lower = rawMimeType.lowercase()
        return when {
            "avc1" in lower || "h264" in lower -> 0
            "vp9" in lower || "vp09" in lower -> 1
            "av01" in lower -> 3
            else -> 2
        }
    }

    companion object {
        private const val TAG = "StreamResolver"
        private const val RESOLVE_TIMEOUT_MS = 35_000L
        private const val VIDEO_RESOLVE_TIMEOUT_MS = 22_000L
        private const val CLIENT_VIDEO_ATTEMPT_TIMEOUT_MS = 7_500L
        private const val DIRECT_AUDIO_TIMEOUT_MS = 2_500L
        private const val PREFERRED_CLIENT_TIMEOUT_MS = 18_000L
        private const val TOKENLESS_AUDIO_TIMEOUT_MS = 8_000L
        private const val FAILED_PROFILE_TTL_MS = 120_000L
        private const val FALLBACK_RESOURCE_TTL_MS = 5 * 60_000L
        private const val CACHE_EXPIRY_SAFETY_WINDOW_MS = 15_000L
        private const val MAX_CACHE_ENTRIES = 32
        private const val MAX_VIDEO_CACHE_ENTRIES = 24
        private val CUTOFF_PROFILES = setOf("VISIONOS_0_1__nopo", "VISIONOS_SABR__nopo")
        private val QUALITY_LABEL_REGEX = Regex("""^(\d{3,4})p""")
        private val CLEN_REGEX = Regex("""[?&]clen=(\d+)""")
    }
}
