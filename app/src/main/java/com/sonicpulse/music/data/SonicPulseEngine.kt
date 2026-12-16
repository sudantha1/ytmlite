package com.sonicpulse.music.data

import android.content.Context
import android.net.Uri
import android.util.Log
import com.metrolist.innertubex.InnerTube
import com.metrolist.innertubex.InnerTubeLogEvent
import com.metrolist.innertubex.InnerTubeLogLevel
import com.metrolist.innertubex.InnerTubeLogger
import com.metrolist.innertubex.bodyAsJsonObjectLimited
import com.metrolist.innertubex.bodyAsTextLimited
import com.metrolist.innertubex.cipher.PlayerConfigRepository
import com.metrolist.innertubex.cipher.RemotePlayerConfigStore
import com.metrolist.innertubex.cipher.YouTubeCipherService
import com.metrolist.innertubex.extraction.InnerTubeExtractor
import com.metrolist.innertubex.extraction.StreamExtractor
import com.metrolist.innertubex.extraction.YtConfigParser
import com.metrolist.innertubex.extraction.YtConfigParserImpl
import com.metrolist.innertubex.extraction.strategy.ContentAwareFallbackStrategy
import com.metrolist.innertubex.models.YouTubeClient
import com.metrolist.innertubex.models.YouTubeLocale
import com.sonicpulse.music.data.potoken.AndroidTokenProvider
import io.ktor.client.HttpClient
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale

data class SongItem(
    val videoId: String,
    val title: String,
    val artist: String,
    val url: String,
    val thumbnailUrl: String?,
    val durationSec: Long
) {
    companion object {
        fun fromVideoId(
            videoId: String,
            title: String,
            artist: String,
            thumbnailUrl: String?,
            durationSec: Long
        ): SongItem = SongItem(
            videoId = videoId,
            title = title,
            artist = artist.ifBlank { "YouTube Music" },
            url = "https://music.youtube.com/watch?v=$videoId",
            thumbnailUrl = thumbnailUrl,
            durationSec = durationSec
        )

        fun extractVideoId(urlOrId: String): String {
            val trimmed = urlOrId.trim()
            if (trimmed.length == 11 && !trimmed.contains("/") && !trimmed.contains("?")) {
                return trimmed
            }
            val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return trimmed
            uri.getQueryParameter("v")?.takeIf { it.isNotBlank() }?.let { return it }
            if (uri.host?.lowercase()?.contains("youtu.be") == true) {
                uri.lastPathSegment?.takeIf { it.isNotBlank() }?.let { return it }
            }
            return trimmed
        }

        fun normalizeUrl(urlOrId: String): String {
            val id = extractVideoId(urlOrId)
            return if (id.length == 11 && !id.contains("/") && !id.contains("?")) {
                "https://music.youtube.com/watch?v=$id"
            } else {
                urlOrId
            }
        }
    }
}

data class BrowseCardItem(
    val browseId: String,
    val title: String,
    val subtitle: String,
    val thumbnailUrl: String?,
    val isAlbum: Boolean = false
)

data class HomeChip(
    val title: String,
    val params: String?,
    val browseId: String? = "FEmusic_home"
)

data class HomeSection(
    val title: String,
    val songs: List<SongItem>,
    val cards: List<BrowseCardItem>,
    val isSongList: Boolean = false
)

data class HomePageData(
    val chips: List<HomeChip>,
    val speedDialSongs: List<SongItem>,
    val sections: List<HomeSection>
)

enum class SearchFilterType(val label: String, val params: String?) {
    SONGS("Songs", "EgWKAQIIAWoKEAkQBRAKEAMQBA%3D%3D"),
    VIDEOS("Videos", "EgWKAQIQAWoKEAkQChAFEAMQBA%3D%3D"),
    ALBUMS("Albums", "EgWKAQIYAWoKEAkQChAFEAMQBA%3D%3D"),
    PLAYLISTS("Playlists", "EgWKAQIoAWoKEAkQChAFEAMQBA%3D%3D")
}

sealed class SearchResultItem {
    data class Song(val song: SongItem) : SearchResultItem()
    data class Collection(val card: BrowseCardItem) : SearchResultItem()
}

data class LyricLine(
    val text: String,
    val startMs: Long = 0L,
    val endMs: Long = 0L
)

data class LyricsResult(
    val lines: List<LyricLine>,
    val isSynced: Boolean,
    val source: String = "YouTube Music"
)

private object SonicPulseInnerTubeLogger : InnerTubeLogger {
    private const val TAG = "InnerTubeX"
    override fun log(event: InnerTubeLogEvent) {
        val msg = "${event.tag}: ${event.message}"
        when (event.level) {
            InnerTubeLogLevel.DEBUG -> Log.d(TAG, msg)
            InnerTubeLogLevel.INFO -> Log.i(TAG, msg)
            InnerTubeLogLevel.WARN -> Log.w(TAG, msg)
            InnerTubeLogLevel.ERROR -> Log.e(TAG, msg)
        }
    }
}

private object SonicPulsePlayerConfigRepository : PlayerConfigRepository {
    private const val FARADAY_URL =
        "https://raw.githubusercontent.com/MetrolistGroup/faraday/master/registry/player_configs.json"

    override val enabled: Boolean = true
    override val sourceUrl: String get() = FARADAY_URL
    override val defaultSourceUrl: String get() = FARADAY_URL
    override var cachedJson: String
        get() = AccountPrefs.playerConfigRemoteJson
        set(value) { AccountPrefs.playerConfigRemoteJson = value }
    override var cachedAtMs: Long
        get() = AccountPrefs.playerConfigRemoteFetchedAt
        set(value) { AccountPrefs.playerConfigRemoteFetchedAt = value }
    override var cachedSourceUrl: String
        get() = AccountPrefs.playerConfigRemoteSourceUrl
        set(value) { AccountPrefs.playerConfigRemoteSourceUrl = value }
    override var cachedEtag: String
        get() = AccountPrefs.playerConfigRemoteEtag
        set(value) { AccountPrefs.playerConfigRemoteEtag = value }
}

object SonicPulseEngine {

    private const val TAG = "SonicPulseEngine"
    private const val FEED_LIMIT_BYTES = 10 * 1024 * 1024
    private const val LYRICS_LIMIT_BYTES = 4 * 1024 * 1024

    private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var initialized = false

    lateinit var httpClient: HttpClient
        private set
    lateinit var innerTube: InnerTube
        private set
    lateinit var cipherService: YouTubeCipherService
        private set
    lateinit var clientHealthTracker: ClientHealthTracker
        private set
    lateinit var tokenProvider: AndroidTokenProvider
        private set
    lateinit var streamResolver: StreamResolver
        private set

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val appCtx = context.applicationContext
            AccountPrefs.init(appCtx)
            NetworkClient.init(appCtx)

            httpClient = NetworkClient.createKtorClient()
            innerTube = InnerTube(httpClient, logger = SonicPulseInnerTubeLogger).apply {
                val loc = Locale.getDefault()
                locale = YouTubeLocale(
                    gl = loc.country.ifBlank { "US" },
                    hl = loc.language.ifBlank { "en" }
                )
            }
            val playerConfigStore = RemotePlayerConfigStore(
                httpClient,
                SonicPulsePlayerConfigRepository,
                SonicPulseInnerTubeLogger
            )
            cipherService = YouTubeCipherService(httpClient, playerConfigStore, SonicPulseInnerTubeLogger)
            val configParser: YtConfigParser = YtConfigParserImpl(
                httpClient,
                innerTube,
                playerConfigStore,
                SonicPulseInnerTubeLogger,
                cipherService = cipherService
            )
            clientHealthTracker = ClientHealthTracker()
            val fallbackStrategy = ContentAwareFallbackStrategy(clientHealthTracker)
            tokenProvider = AndroidTokenProvider(appCtx)
            val extractor: StreamExtractor = InnerTubeExtractor(
                configParser = configParser,
                cipherService = cipherService,
                innerTube = innerTube,
                fallbackStrategy = fallbackStrategy,
                tokenProvider = tokenProvider,
                clientHealthMonitor = clientHealthTracker,
                logger = SonicPulseInnerTubeLogger
            )
            streamResolver = StreamResolver(
                extractor = extractor,
                innerTube = innerTube,
                tokenProvider = tokenProvider,
                clientHealthTracker = clientHealthTracker,
                cipherService = cipherService
            )
            initialized = true

            // Restore session + bootstrap visitorData in background
            initScope.launch {
                runCatching { AuthManager.restoreSession() }
            }
        }
    }

    suspend fun onSessionChanged() {
        if (!initialized) return
        streamResolver.clearAll()
        clientHealthTracker.resetAll()
    }

    suspend fun getHomePage(
        params: String? = null,
        browseId: String = "FEmusic_home"
    ): HomePageData = withContext(Dispatchers.IO) {
        ensureVisitorDataIfNeeded()
        val response = innerTube.browse(
            YouTubeClient.WEB_REMIX,
            browseId = browseId,
            params = params,
            setLogin = AccountPrefs.isLoggedIn()
        )
        check(response.status.isSuccess()) { "Home request failed (HTTP ${response.status.value})" }
        val text = response.bodyAsTextLimited(FEED_LIMIT_BYTES)
        val root = NetworkClient.sharedJson.parseToJsonElement(text).jsonObject
        parseHomePage(root)
    }

    suspend fun search(
        query: String,
        filter: SearchFilterType
    ): List<SearchResultItem> = withContext(Dispatchers.IO) {
        ensureVisitorDataIfNeeded()
        val response = innerTube.search(
            YouTubeClient.WEB_REMIX,
            query = query,
            params = filter.params,
            setLogin = AccountPrefs.isLoggedIn()
        )
        check(response.status.isSuccess()) { "Search failed (HTTP ${response.status.value})" }
        val text = response.bodyAsTextLimited(FEED_LIMIT_BYTES)
        val root = NetworkClient.sharedJson.parseToJsonElement(text).jsonObject
        parseSearchResults(root, filter)
    }

    suspend fun getLikedSongs(): List<SongItem> = withContext(Dispatchers.IO) {
        if (!AccountPrefs.isLoggedIn()) return@withContext emptyList()
        val response = innerTube.browse(
            YouTubeClient.WEB_REMIX,
            browseId = "VLLM",
            setLogin = true
        )
        if (!response.status.isSuccess()) return@withContext emptyList()
        val root = NetworkClient.sharedJson.parseToJsonElement(response.bodyAsTextLimited(FEED_LIMIT_BYTES)).jsonObject
        extractAllSongs(root).distinctBy { it.videoId }
    }

    suspend fun getUserPlaylists(): List<BrowseCardItem> = withContext(Dispatchers.IO) {
        if (!AccountPrefs.isLoggedIn()) return@withContext emptyList()
        val response = innerTube.browse(
            YouTubeClient.WEB_REMIX,
            browseId = "FEmusic_liked_playlists",
            setLogin = true
        )
        if (!response.status.isSuccess()) return@withContext emptyList()
        val root = NetworkClient.sharedJson.parseToJsonElement(response.bodyAsTextLimited(FEED_LIMIT_BYTES)).jsonObject
        extractAllCollections(root).distinctBy { it.browseId }
    }

    suspend fun getCollectionSongs(browseId: String): List<SongItem> = withContext(Dispatchers.IO) {
        ensureVisitorDataIfNeeded()
        val normalizedId = if (browseId.startsWith("PL") || browseId.startsWith("RDCLAK") || browseId == "LM") {
            "VL$browseId"
        } else {
            browseId
        }
        val response = innerTube.browse(
            YouTubeClient.WEB_REMIX,
            browseId = normalizedId,
            setLogin = AccountPrefs.isLoggedIn()
        )
        check(response.status.isSuccess()) { "Browse failed (HTTP ${response.status.value})" }
        val root = NetworkClient.sharedJson.parseToJsonElement(response.bodyAsTextLimited(FEED_LIMIT_BYTES)).jsonObject
        extractAllSongs(root).distinctBy { it.videoId }
    }

    suspend fun getLyrics(videoId: String): LyricsResult? = withContext(Dispatchers.IO) {
        try {
            val nextJson = innerTube.next(YouTubeClient.WEB_REMIX, videoId = videoId)
                .bodyAsJsonObjectLimited(LYRICS_LIMIT_BYTES)
            val lyricsBrowseId = findLyricsBrowseId(nextJson) ?: return@withContext null

            val androidClient = YouTubeClient.ANDROID_MUSIC.copy(
                clientVersion = "8.25.52",
                userAgent = "com.google.android.apps.youtube.music/8.25.52 (Linux; U; Android 14) gzip",
                androidSdkVersion = "34"
            )
            val androidJson = runCatching {
                innerTube.browse(androidClient, browseId = lyricsBrowseId)
                    .bodyAsJsonObjectLimited(LYRICS_LIMIT_BYTES)
            }.getOrNull()

            if (androidJson != null) {
                val timed = extractTimedLyrics(androidJson)
                if (timed.isNotEmpty() && timed.any { it.startMs > 0L || it.endMs > 0L }) {
                    return@withContext LyricsResult(lines = timed, isSynced = true)
                }
                val plainFromAndroid = extractPlainLyricsText(androidJson)
                if (!plainFromAndroid.isNullOrBlank()) {
                    val lines = plainFromAndroid.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { LyricLine(it) }
                    return@withContext LyricsResult(lines = lines, isSynced = false)
                }
            }

            val webJson = innerTube.browse(YouTubeClient.WEB_REMIX, browseId = lyricsBrowseId)
                .bodyAsJsonObjectLimited(LYRICS_LIMIT_BYTES)
            val plain = extractPlainLyricsText(webJson) ?: return@withContext null
            val lines = plain.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { LyricLine(it) }
            if (lines.isEmpty()) null else LyricsResult(lines = lines, isSynced = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Lyrics fetch failed: ${e::class.simpleName}: ${e.message}")
            null
        }
    }

    private suspend fun ensureVisitorDataIfNeeded() {
        if (innerTube.visitorData.isNullOrBlank()) {
            val fresh = runCatching { innerTube.fetchFreshVisitorData() }.getOrNull()
            if (!fresh.isNullOrBlank()) {
                AccountPrefs.visitorData = fresh
                AuthManager.syncPersistedSessionToInnerTube()
            }
        }
    }

    // ---- JSON Parsers ----

    private fun parseHomePage(root: JsonObject): HomePageData {
        val sectionList = findFirstObject(root, "sectionListRenderer")

        val chips = mutableListOf<HomeChip>()
        val chipArray = (sectionList?.get("header") as? JsonObject)
            ?.get("chipCloudRenderer")?.let { it as? JsonObject }
            ?.get("chips") as? JsonArray
        chipArray?.forEach { chipEl ->
            val renderer = (chipEl as? JsonObject)?.get("chipCloudChipRenderer") as? JsonObject ?: return@forEach
            val title = renderer["text"].runText() ?: return@forEach
            val browseEndpoint = (renderer["navigationEndpoint"] as? JsonObject)?.get("browseEndpoint") as? JsonObject
            val params = browseEndpoint?.get("params").primitiveText()
            val browseId = browseEndpoint?.get("browseId").primitiveText() ?: "FEmusic_home"
            chips.add(HomeChip(title = title, params = params, browseId = browseId))
        }

        val sections = mutableListOf<HomeSection>()
        val contents = sectionList?.get("contents") as? JsonArray
        contents?.forEach { el ->
            val obj = el as? JsonObject ?: return@forEach
            parseShelfObject(obj)?.let { sections.add(it) }
        }

        // Build Speed Dial (up to 27 quick-pick tracks -> 3 pages of 3x3)
        val speedDialIdx = sections.indexOfFirst { sec ->
            sec.songs.isNotEmpty() && (
                sec.title.contains("quick picks", ignoreCase = true) ||
                    sec.title.contains("speed dial", ignoreCase = true) ||
                    sec.title.contains("listen again", ignoreCase = true)
                )
        }
        val speedDialSongs = if (speedDialIdx >= 0) {
            sections[speedDialIdx].songs.take(27)
        } else {
            sections.flatMap { it.songs }.distinctBy { it.videoId }.take(27)
        }

        val filteredSections = if (speedDialIdx >= 0 && sections[speedDialIdx].cards.isEmpty()) {
            sections.filterIndexed { index, _ -> index != speedDialIdx }
        } else {
            sections
        }

        return HomePageData(
            chips = chips.distinctBy { it.title },
            speedDialSongs = speedDialSongs,
            sections = filteredSections.filter { it.songs.isNotEmpty() || it.cards.isNotEmpty() }
        )
    }

    private fun parseShelfObject(obj: JsonObject): HomeSection? {
        val carousel = obj["musicCarouselShelfRenderer"] as? JsonObject
        if (carousel != null) {
            val headerObj = (carousel["header"] as? JsonObject)?.let { h ->
                (h["musicCarouselShelfBasicHeaderRenderer"] as? JsonObject)
                    ?: (h["musicImmersiveCarouselShelfBasicHeaderRenderer"] as? JsonObject)
            }
            val title = headerObj?.get("title").runText().orEmpty().ifBlank { "Recommended" }
            val songs = mutableListOf<SongItem>()
            val cards = mutableListOf<BrowseCardItem>()
            (carousel["contents"] as? JsonArray)?.forEach { itemEl ->
                val itemObj = itemEl as? JsonObject ?: return@forEach
                val listRenderer = itemObj["musicResponsiveListItemRenderer"] as? JsonObject
                if (listRenderer != null) {
                    parseListSong(listRenderer)?.let(songs::add)
                } else {
                    val twoRow = itemObj["musicTwoRowItemRenderer"] as? JsonObject
                    if (twoRow != null) {
                        val song = parseTwoRowSong(twoRow)
                        if (song != null) {
                            songs.add(song)
                        } else {
                            parseTwoRowCard(twoRow)?.let(cards::add)
                        }
                    }
                }
            }
            val isSongList = songs.size >= cards.size && songs.isNotEmpty()
            return HomeSection(title = title, songs = songs.distinctBy { it.videoId }, cards = cards.distinctBy { it.browseId }, isSongList = isSongList)
        }

        val shelf = (obj["musicShelfRenderer"] as? JsonObject) ?: (obj["musicPlaylistShelfRenderer"] as? JsonObject)
        if (shelf != null) {
            val title = shelf["title"].runText().orEmpty().ifBlank { "Songs" }
            val songs = mutableListOf<SongItem>()
            val cards = mutableListOf<BrowseCardItem>()
            (shelf["contents"] as? JsonArray)?.forEach { itemEl ->
                val itemObj = itemEl as? JsonObject ?: return@forEach
                val listRenderer = itemObj["musicResponsiveListItemRenderer"] as? JsonObject ?: return@forEach
                parseListSong(listRenderer)?.let(songs::add) ?: parseListCard(listRenderer)?.let(cards::add)
            }
            return HomeSection(title = title, songs = songs.distinctBy { it.videoId }, cards = cards.distinctBy { it.browseId }, isSongList = true)
        }

        return null
    }

    private fun parseSearchResults(root: JsonObject, filter: SearchFilterType): List<SearchResultItem> {
        val results = mutableListOf<SearchResultItem>()
        val renderers = findAllObjects(root, "musicResponsiveListItemRenderer")
        for (renderer in renderers) {
            if (filter == SearchFilterType.ALBUMS || filter == SearchFilterType.PLAYLISTS) {
                parseListCard(renderer)?.let { results.add(SearchResultItem.Collection(it)) }
            } else {
                val song = parseListSong(renderer)
                if (song != null) {
                    results.add(SearchResultItem.Song(song))
                } else {
                    parseListCard(renderer)?.let { results.add(SearchResultItem.Collection(it)) }
                }
            }
        }
        return results.distinctBy { item ->
            when (item) {
                is SearchResultItem.Song -> "s:${item.song.videoId}"
                is SearchResultItem.Collection -> "c:${item.card.browseId}"
            }
        }
    }

    private fun extractAllSongs(root: JsonObject): List<SongItem> {
        val songs = mutableListOf<SongItem>()
        findAllObjects(root, "musicResponsiveListItemRenderer").forEach { renderer ->
            parseListSong(renderer)?.let(songs::add)
        }
        if (songs.isEmpty()) {
            findAllObjects(root, "musicTwoRowItemRenderer").forEach { renderer ->
                parseTwoRowSong(renderer)?.let(songs::add)
            }
        }
        return songs
    }

    private fun extractAllCollections(root: JsonObject): List<BrowseCardItem> {
        val cards = mutableListOf<BrowseCardItem>()
        findAllObjects(root, "musicTwoRowItemRenderer").forEach { renderer ->
            parseTwoRowCard(renderer)?.let(cards::add)
        }
        findAllObjects(root, "musicResponsiveListItemRenderer").forEach { renderer ->
            parseListCard(renderer)?.let(cards::add)
        }
        return cards
    }

    private fun parseListSong(renderer: JsonObject): SongItem? {
        val videoId = (renderer["playlistItemData"] as? JsonObject)?.get("videoId").primitiveText()
            ?: findFirstPrimitive(renderer, "videoId")
            ?: return null
        if (videoId.isBlank()) return null

        val flexCols = renderer["flexColumns"] as? JsonArray ?: return null
        val title = flexCols.getOrNull(0)
            ?.let { (it as? JsonObject)?.get("musicResponsiveListItemFlexColumnRenderer") as? JsonObject }
            ?.get("text").runText()
            ?.takeIf { it.isNotBlank() } ?: return null

        val subtitleRuns = flexCols.getOrNull(1)
            ?.let { (it as? JsonObject)?.get("musicResponsiveListItemFlexColumnRenderer") as? JsonObject }
            ?.get("text")?.let { it as? JsonObject }
            ?.get("runs") as? JsonArray

        var durationSec = 0L
        val artistParts = mutableListOf<String>()
        subtitleRuns?.forEach { runEl ->
            val text = (runEl as? JsonObject)?.get("text").primitiveText()?.trim().orEmpty()
            if (text.isEmpty() || text == "•" || text == "·" || text == "&" || text == ",") return@forEach
            val parsedDuration = parseDurationSeconds(text)
            if (parsedDuration != null) {
                durationSec = parsedDuration
            } else if (!text.equals("Song", true) && !text.equals("Video", true) &&
                !text.contains("plays", true) && !text.contains("views", true)
            ) {
                if (artistParts.size < 2) artistParts.add(text)
            }
        }

        if (durationSec == 0L) {
            val fixedCols = renderer["fixedColumns"] as? JsonArray
            val fixedText = fixedCols?.getOrNull(0)
                ?.let { (it as? JsonObject)?.get("musicResponsiveListItemFixedColumnRenderer") as? JsonObject }
                ?.get("text").runText()
            durationSec = parseDurationSeconds(fixedText.orEmpty()) ?: 0L
        }

        val thumb = extractThumbnailUrl(renderer)
        return SongItem.fromVideoId(
            videoId = videoId,
            title = title,
            artist = artistParts.joinToString(" • ").ifBlank { "YouTube Music" },
            thumbnailUrl = thumb,
            durationSec = durationSec
        )
    }

    private fun parseTwoRowSong(renderer: JsonObject): SongItem? {
        val nav = renderer["navigationEndpoint"] as? JsonObject
        val videoId = (nav?.get("watchEndpoint") as? JsonObject)?.get("videoId").primitiveText()
            ?: return null
        if (videoId.isBlank()) return null

        val title = renderer["title"].runText()?.takeIf { it.isNotBlank() } ?: return null
        val subtitle = renderer["subtitle"].runText().orEmpty()
            .replace("Song • ", "")
            .replace("Video • ", "")
            .trim()
        val thumb = extractThumbnailUrl(renderer)
        return SongItem.fromVideoId(
            videoId = videoId,
            title = title,
            artist = subtitle.ifBlank { "YouTube Music" },
            thumbnailUrl = thumb,
            durationSec = 0L
        )
    }

    private fun parseTwoRowCard(renderer: JsonObject): BrowseCardItem? {
        val nav = renderer["navigationEndpoint"] as? JsonObject ?: return null
        val browseEndpoint = nav["browseEndpoint"] as? JsonObject ?: return null
        val browseId = browseEndpoint["browseId"].primitiveText()?.takeIf { it.isNotBlank() } ?: return null
        if (browseId == "FEmusic_liked_videos" || browseId == "LM" || browseId == "SE") return null

        val pageType = (browseEndpoint["browseEndpointContextSupportedConfigs"] as? JsonObject)
            ?.get("browseEndpointContextMusicConfig")?.let { it as? JsonObject }
            ?.get("pageType").primitiveText()
        if (pageType == "MUSIC_PAGE_TYPE_ARTIST" || pageType == "MUSIC_PAGE_TYPE_USER_CHANNEL") return null

        val title = renderer["title"].runText()?.takeIf { it.isNotBlank() } ?: return null
        val subtitle = renderer["subtitle"].runText().orEmpty()
        val thumb = extractThumbnailUrl(renderer)
        return BrowseCardItem(
            browseId = browseId,
            title = title,
            subtitle = subtitle,
            thumbnailUrl = thumb,
            isAlbum = pageType == "MUSIC_PAGE_TYPE_ALBUM" || browseId.startsWith("MPREb_")
        )
    }

    private fun parseListCard(renderer: JsonObject): BrowseCardItem? {
        val nav = renderer["navigationEndpoint"] as? JsonObject ?: return null
        val browseEndpoint = nav["browseEndpoint"] as? JsonObject ?: return null
        val browseId = browseEndpoint["browseId"].primitiveText()?.takeIf { it.isNotBlank() } ?: return null
        val pageType = (browseEndpoint["browseEndpointContextSupportedConfigs"] as? JsonObject)
            ?.get("browseEndpointContextMusicConfig")?.let { it as? JsonObject }
            ?.get("pageType").primitiveText()
        if (pageType == "MUSIC_PAGE_TYPE_ARTIST" || pageType == "MUSIC_PAGE_TYPE_USER_CHANNEL") return null

        val flexCols = renderer["flexColumns"] as? JsonArray ?: return null
        val title = flexCols.getOrNull(0)
            ?.let { (it as? JsonObject)?.get("musicResponsiveListItemFlexColumnRenderer") as? JsonObject }
            ?.get("text").runText()?.takeIf { it.isNotBlank() } ?: return null
        val subtitle = flexCols.getOrNull(1)
            ?.let { (it as? JsonObject)?.get("musicResponsiveListItemFlexColumnRenderer") as? JsonObject }
            ?.get("text").runText().orEmpty()
        return BrowseCardItem(
            browseId = browseId,
            title = title,
            subtitle = subtitle,
            thumbnailUrl = extractThumbnailUrl(renderer),
            isAlbum = pageType == "MUSIC_PAGE_TYPE_ALBUM" || browseId.startsWith("MPREb_")
        )
    }

    private fun extractThumbnailUrl(obj: JsonObject): String? {
        val thumbContainer = (obj["thumbnail"] as? JsonObject)
            ?: (obj["thumbnailRenderer"] as? JsonObject)
            ?: return null
        val musicThumb = (thumbContainer["musicThumbnailRenderer"] as? JsonObject)
            ?.get("thumbnail")?.let { it as? JsonObject }
            ?: thumbContainer
        val arr = musicThumb["thumbnails"] as? JsonArray ?: return null
        return arr.lastOrNull()
            ?.let { (it as? JsonObject)?.get("url").primitiveText() }
    }

    private fun parseDurationSeconds(raw: String): Long? {
        val parts = raw.trim().split(":")
        if (parts.size !in 2..3) return null
        val nums = parts.map { it.toLongOrNull() ?: return null }
        return if (nums.size == 2) nums[0] * 60 + nums[1] else nums[0] * 3600 + nums[1] * 60 + nums[2]
    }

    private fun findLyricsBrowseId(nextJson: JsonObject): String? {
        val tabs = nextJson["contents"]
            ?.let { it as? JsonObject }?.get("singleColumnMusicWatchNextResultsRenderer")
            ?.let { it as? JsonObject }?.get("tabbedRenderer")
            ?.let { it as? JsonObject }?.get("watchNextTabbedResultsRenderer")
            ?.let { it as? JsonObject }?.get("tabs") as? JsonArray
        tabs?.forEach { tab ->
            val renderer = (tab as? JsonObject)?.get("tabRenderer") as? JsonObject ?: return@forEach
            val browseId = (renderer["endpoint"] as? JsonObject)
                ?.get("browseEndpoint")?.let { it as? JsonObject }
                ?.get("browseId").primitiveText()
            if (browseId != null && (browseId.startsWith("MPLYt") || renderer["title"].primitiveText() == "Lyrics")) {
                return browseId
            }
        }
        return findFirstStringStartingWith(nextJson, "browseId", "MPLYt")
    }

    private fun extractTimedLyrics(json: JsonObject): List<LyricLine> {
        val lines = mutableListOf<LyricLine>()
        fun walk(el: JsonElement) {
            when (el) {
                is JsonObject -> {
                    val text = el["lyricLine"].primitiveText()
                    val cue = el["cueRange"] as? JsonObject
                    if (text != null && cue != null) {
                        val start = cue["startTimeMilliseconds"].primitiveText()?.toLongOrNull() ?: 0L
                        val end = cue["endTimeMilliseconds"].primitiveText()?.toLongOrNull() ?: 0L
                        lines.add(LyricLine(text = text, startMs = start, endMs = end))
                    }
                    el.values.forEach(::walk)
                }
                is JsonArray -> el.forEach(::walk)
                else -> Unit
            }
        }
        walk(json)
        return lines
    }

    private fun extractPlainLyricsText(json: JsonObject): String? {
        val shelf = findFirstObject(json, "musicDescriptionShelfRenderer") ?: return null
        return shelf["description"].runText()?.takeIf { it.isNotBlank() }
    }

    private fun JsonElement?.primitiveText(): String? = (this as? JsonPrimitive)?.contentOrNull

    private fun JsonElement?.runText(): String? {
        val obj = this as? JsonObject ?: return primitiveText()
        obj["simpleText"].primitiveText()?.takeIf { it.isNotBlank() }?.let { return it }
        val runs = obj["runs"] as? JsonArray ?: return null
        return runs.mapNotNull { (it as? JsonObject)?.get("text").primitiveText() }
            .joinToString("")
            .takeIf { it.isNotBlank() }
    }

    private fun findFirstObject(element: JsonElement, key: String): JsonObject? =
        when (element) {
            is JsonObject -> (element[key] as? JsonObject) ?: element.values.firstNotNullOfOrNull { findFirstObject(it, key) }
            is JsonArray -> element.firstNotNullOfOrNull { findFirstObject(it, key) }
            else -> null
        }

    private fun findAllObjects(element: JsonElement, key: String): List<JsonObject> {
        val out = mutableListOf<JsonObject>()
        fun walk(el: JsonElement) {
            when (el) {
                is JsonObject -> {
                    (el[key] as? JsonObject)?.let(out::add)
                    el.values.forEach(::walk)
                }
                is JsonArray -> el.forEach(::walk)
                else -> Unit
            }
        }
        walk(element)
        return out
    }

    private fun findFirstPrimitive(element: JsonElement, key: String): String? =
        when (element) {
            is JsonObject -> element[key].primitiveText()?.takeIf { it.isNotBlank() }
                ?: element.values.firstNotNullOfOrNull { findFirstPrimitive(it, key) }
            is JsonArray -> element.firstNotNullOfOrNull { findFirstPrimitive(it, key) }
            else -> null
        }

    private fun findFirstStringStartingWith(element: JsonElement, key: String, prefix: String): String? =
        when (element) {
            is JsonObject -> element[key].primitiveText()?.takeIf { it.startsWith(prefix) }
                ?: element.values.firstNotNullOfOrNull { findFirstStringStartingWith(it, key, prefix) }
            is JsonArray -> element.firstNotNullOfOrNull { findFirstStringStartingWith(it, key, prefix) }
            else -> null
        }
}
