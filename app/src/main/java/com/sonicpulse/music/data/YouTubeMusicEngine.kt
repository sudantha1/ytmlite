package com.sonicpulse.music.data

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.services.youtube.extractors.YoutubeStreamExtractor
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class SongItem(
    val title: String,
    val artist: String,
    val url: String,
    val thumbnailUrl: String?,
    val durationSec: Long
)

data class ResolvedStream(
    val url: String,
    val userAgent: String,
    val clientName: String
)

object YouTubeMusicEngine {

    private data class CachedStream(val stream: ResolvedStream, val savedAtMs: Long)

    private const val CACHE_TTL_MS = 60L * 60L * 1000L // 60 minutes
    private const val INNERTUBE_PLAYER_URL =
        "https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false"
    private const val UA_ANDROID_VR =
        "com.google.android.apps.youtube.vr.oculus/1.71.26 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
    private const val UA_IOS =
        "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val initialized = AtomicBoolean(false)
    private val streamCache = ConcurrentHashMap<String, CachedStream>()
    private val activeClientIndex = ConcurrentHashMap<String, Int>()

    private fun ensureInit() {
        if (initialized.compareAndSet(false, true)) {
            NewPipe.init(OkHttpDownloader.instance)
            YoutubeStreamExtractor.setPoTokenProvider(PoTokenManager)
        }
    }

    suspend fun searchSongs(query: String): List<SongItem> = withContext(Dispatchers.IO) {
        ensureInit()
        val service = ServiceList.YouTube
        val queryHandler = service.searchQHFactory.fromQuery(
            query,
            listOf(YoutubeSearchQueryHandlerFactory.MUSIC_SONGS),
            ""
        )
        val searchInfo = SearchInfo.getInfo(service, queryHandler)
        searchInfo.relatedItems
            .filterIsInstance<StreamInfoItem>()
            .map { item ->
                SongItem(
                    title = item.name.orEmpty(),
                    artist = item.uploaderName?.takeIf { it.isNotBlank() } ?: "YouTube Music",
                    url = item.url.orEmpty(),
                    thumbnailUrl = item.thumbnails.lastOrNull()?.url,
                    durationSec = item.duration
                )
            }
            .filter { it.url.isNotBlank() }
    }

    fun getAudioStreamBlocking(songUrl: String): ResolvedStream {
        val now = System.currentTimeMillis()
        streamCache[songUrl]?.let { cached ->
            if (now - cached.savedAtMs < CACHE_TTL_MS) {
                return cached.stream
            }
        }

        val startIdx = activeClientIndex[songUrl] ?: 0
        val videoId = extractVideoId(songUrl)
        val errors = mutableListOf<String>()

        for (idx in startIdx..2) {
            val result = runCatching {
                when (idx) {
                    0 -> {
                        val id = videoId ?: throw IllegalArgumentException("Invalid video ID")
                        fetchInnerTubeAudio(id, useIos = false)
                    }

                    1 -> {
                        val id = videoId ?: throw IllegalArgumentException("Invalid video ID")
                        fetchInnerTubeAudio(id, useIos = true)
                    }

                    else -> fetchViaNewPipe(songUrl)
                }
            }

            val stream = result.getOrNull()
            if (stream != null) {
                activeClientIndex[songUrl] = idx
                streamCache[songUrl] = CachedStream(stream, now)
                return stream
            } else {
                val label = when (idx) {
                    0 -> "VR"
                    1 -> "IOS"
                    else -> "NP"
                }
                errors.add("$label: ${result.exceptionOrNull()?.message ?: "failed"}")
            }
        }

        throw IllegalStateException(errors.joinToString(" | "))
    }

    private fun fetchInnerTubeAudio(videoId: String, useIos: Boolean): ResolvedStream {
        val clientObj = JSONObject().apply {
            if (useIos) {
                put("clientName", "IOS")
                put("clientVersion", "20.10.4")
                put("deviceMake", "Apple")
                put("deviceModel", "iPhone16,2")
                put("osName", "iPhone")
                put("osVersion", "18.3.2.22D82")
            } else {
                put("clientName", "ANDROID_VR")
                put("clientVersion", "1.71.26")
                put("deviceMake", "Oculus")
                put("deviceModel", "Quest 3")
                put("osName", "Android")
                put("osVersion", "12L")
                put("androidSdkVersion", 32)
            }
            put("hl", "en")
            put("gl", "US")
        }

        val payload = JSONObject().apply {
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            put("context", JSONObject().put("client", clientObj))
        }

        val ua = if (useIos) UA_IOS else UA_ANDROID_VR
        val clientNameHeader = if (useIos) "5" else "28"
        val clientVersionHeader = if (useIos) "20.10.4" else "1.71.26"

        val request = Request.Builder()
            .url(INNERTUBE_PLAYER_URL)
            .header("User-Agent", ua)
            .header("X-YouTube-Client-Name", clientNameHeader)
            .header("X-YouTube-Client-Version", clientVersionHeader)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        NetworkClient.baseClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}")
            }
            val bodyText = response.body?.string().orEmpty()
            val root = JSONObject(bodyText)
            val statusObj = root.optJSONObject("playabilityStatus")
            val status = statusObj?.optString("status").orEmpty()
            if (status != "OK") {
                val reason = statusObj?.optString("reason").orEmpty()
                throw IllegalStateException("$status ${reason.take(60)}".trim())
            }

            val adaptive = root.optJSONObject("streamingData")
                ?.optJSONArray("adaptiveFormats")
                ?: throw IllegalStateException("No adaptiveFormats")

            var bestUrl: String? = null
            var bestScore = -1L

            for (i in 0 until adaptive.length()) {
                val fmt = adaptive.optJSONObject(i) ?: continue
                val mime = fmt.optString("mimeType").lowercase()
                if (!mime.startsWith("audio/")) continue
                val url = fmt.optString("url")
                if (url.isBlank()) continue

                val bitrate = fmt.optLong("bitrate", 0L)
                val isPreferred = mime.contains("opus") || mime.contains("mp4a")
                val score = (if (isPreferred) 10_000_000L else 0L) + bitrate
                if (score > bestScore) {
                    bestScore = score
                    bestUrl = url
                }
            }

            val finalUrl = bestUrl ?: throw IllegalStateException("No direct audio URL")
            return ResolvedStream(
                url = finalUrl,
                userAgent = ua,
                clientName = if (useIos) "IOS" else "ANDROID_VR"
            )
        }
    }

    private fun fetchViaNewPipe(songUrl: String): ResolvedStream {
        ensureInit()
        val streamInfo = StreamInfo.getInfo(ServiceList.YouTube, songUrl)
        val bestAudio = streamInfo.audioStreams
            .filter { it.isUrl && !it.content.isNullOrBlank() }
            .maxByOrNull { it.averageBitrate }
            ?: throw IllegalStateException("No playable audio stream")

        return ResolvedStream(
            url = bestAudio.content,
            userAgent = NetworkClient.USER_AGENT,
            clientName = "NewPipe"
        )
    }

    private fun extractVideoId(url: String): String? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        uri.getQueryParameter("v")?.takeIf { it.isNotBlank() }?.let { return it }
        if (uri.host?.lowercase()?.contains("youtu.be") == true) {
            return uri.lastPathSegment?.takeIf { it.isNotBlank() }
        }
        return null
    }

    fun advanceFallbackStream(songUrl: String): Boolean {
        val next = (activeClientIndex[songUrl] ?: 0) + 1
        streamCache.remove(songUrl)
        return if (next <= 2) {
            activeClientIndex[songUrl] = next
            true
        } else {
            activeClientIndex.remove(songUrl)
            false
        }
    }

    fun resetAttempts(songUrl: String) {
        activeClientIndex.remove(songUrl)
    }

    fun clearAllStreamCache() {
        streamCache.clear()
        activeClientIndex.clear()
    }
}
