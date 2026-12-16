package com.sonicpulse.music.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.search.SearchInfo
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

    private data class CachedStream(val url: String, val savedAtMs: Long)

    private const val CACHE_TTL_MS = 90L * 60L * 1000L // 90 minutes
    private val initialized = AtomicBoolean(false)
    private val streamCache = ConcurrentHashMap<String, CachedStream>()

    private fun ensureInit() {
        if (initialized.compareAndSet(false, true)) {
            NewPipe.init(OkHttpDownloader.instance)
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
        streamCache[songUrl]?.let { cached ->
            if (now - cached.savedAtMs < CACHE_TTL_MS) {
                return cached.url
            }
        }

        ensureInit()
        val streamInfo = StreamInfo.getInfo(ServiceList.YouTube, songUrl)
        val bestAudio = streamInfo.audioStreams
            .filter { it.isUrl && !it.content.isNullOrBlank() }
            .maxByOrNull { it.averageBitrate }
            ?: throw IllegalStateException("No playable audio stream found")

        streamCache[songUrl] = CachedStream(bestAudio.content, now)
        return bestAudio.content
    }

    fun invalidateCache(songUrl: String) {
        streamCache.remove(songUrl)
    }
}
