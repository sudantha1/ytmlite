package com.sonicpulse.music.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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

object YouTubeMusicEngine {

    private data class CachedStreams(val urls: List<String>, val savedAtMs: Long)

    private const val CACHE_TTL_MS = 60L * 60L * 1000L // 60 minutes
    private val initialized = AtomicBoolean(false)
    private val streamCache = ConcurrentHashMap<String, CachedStreams>()
    private val streamAttemptIndex = ConcurrentHashMap<String, Int>()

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

    fun getAudioStreamUrlBlocking(songUrl: String): String {
        val now = System.currentTimeMillis()
        val attempt = streamAttemptIndex[songUrl] ?: 0

        val cached = streamCache[songUrl]
        val urls = if (cached != null && now - cached.savedAtMs < CACHE_TTL_MS && cached.urls.isNotEmpty()) {
            cached.urls
        } else {
            ensureInit()
            val streamInfo = StreamInfo.getInfo(ServiceList.YouTube, songUrl)
            val ordered = streamInfo.audioStreams
                .filter { it.isUrl && !it.content.isNullOrBlank() }
                .sortedWith(
                    compareByDescending<org.schabi.newpipe.extractor.stream.AudioStream> {
                        val fmt = it.format?.name?.lowercase().orEmpty()
                        fmt.contains("m4a") || fmt.contains("opus") || fmt.contains("webma")
                    }.thenByDescending { it.averageBitrate }
                )
                .map { it.content }
                .distinct()

            if (ordered.isEmpty()) {
                throw IllegalStateException("No playable audio stream found")
            }
            streamCache[songUrl] = CachedStreams(ordered, now)
            ordered
        }

        return urls[attempt % urls.size]
    }

    fun advanceFallbackStream(songUrl: String): Boolean {
        val next = (streamAttemptIndex[songUrl] ?: 0) + 1
        streamAttemptIndex[songUrl] = next
        if (next >= 2) {
            streamCache.remove(songUrl)
        }
        return next <= 3
    }

    fun resetAttempts(songUrl: String) {
        streamAttemptIndex.remove(songUrl)
    }

    fun clearAllStreamCache() {
        streamCache.clear()
        streamAttemptIndex.clear()
    }
}
