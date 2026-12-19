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
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale

@Serializable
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

@Serializable
data class BrowseCardItem(
    val browseId: String,
    val title: String,
    val subtitle: String,
    val thumbnailUrl: String?,
    val isAlbum: Boolean = false,
    val isArtist: Boolean = false
)

@Serializable
data class HomeChip(
    val title: String,
    val params: String?,
    val browseId: String? = "FEmusic_home"
)

@Serializable
data class HomeSection(
    val title: String,
    val songs: List<SongItem>,
    val cards: List<BrowseCardItem>,
    val isSongList: Boolean = false
)

/** What an Explore tile points at, so the UI can pick a colour, an art card or a player action. */
enum class ExploreKind { CATEGORY, ALBUM, PLAYLIST, ARTIST, VIDEO, SONG }

data class ExploreCard(
    val title: String,
    val subtitle: String,
    val browseId: String,
    val params: String?,
    val thumbnailUrl: String?,
    val kind: ExploreKind,
    val videoId: String? = null
)

data class ExploreShelf(val title: String, val cards: List<ExploreCard>)

/** Video/radio cards on Explore are directly playable, so they convert straight to a queue item. */
fun ExploreCard.toSongItem(): SongItem? {
    val id = videoId?.takeIf { it.length == 11 } ?: return null
    return SongItem(
        videoId = id,
        title = title,
        artist = subtitle,
        url = "https://music.youtube.com/watch?v=$id",
        thumbnailUrl = thumbnailUrl,
        durationSec = 0L
    )
}

@Serializable
data class HomePageData(
    val chips: List<HomeChip>,
    val speedDialSongs: List<SongItem>,
    val sections: List<HomeSection>,
    val continuation: String? = null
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

data class SearchSuggestionsResult(
    val queries: List<String>,
    val items: List<SearchResultItem>
)

data class RemoteSearchEntry(
    val query: String,
    val feedbackToken: String?
)

data class RadioQueuePage(
    val songs: List<SongItem>,
    val continuation: String?
)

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
    private const val SMALL_LIMIT_BYTES = 2 * 1024 * 1024
    private const val LYRICS_LIMIT_BYTES = 4 * 1024 * 1024

    private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var initialized = false

    @Volatile
    var preloadedHomePage: HomePageData? = null
        private set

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

            // Preload cached Home feed + restore Google session on background thread (zero main-thread I/O)
            initScope.launch {
                runCatching { preloadedHomePage = readCachedHomePage() }
                runCatching { AuthManager.restoreSession() }
            }
        }
    }

    suspend fun onSessionChanged() {
        if (!initialized) return
        streamResolver.clearAll()
        clientHealthTracker.resetAll()
    }

    // ---- Pre-Cached Home Feed (Instant Cold-Start UI) ----

    fun readCachedHomePage(): HomePageData? {
        val raw = AccountPrefs.lastHomePageJson
        if (raw.isBlank()) return null
        return runCatching {
            NetworkClient.sharedJson.decodeFromString<HomePageData>(raw)
        }.getOrNull()
    }

    private fun saveCachedHomePage(page: HomePageData) {
        if (page.sections.isEmpty() && page.speedDialSongs.isEmpty()) return
        preloadedHomePage = page
        runCatching {
            // Persist first page cleanly (trim huge continuation arrays to keep SharedPrefs fast)
            val compact = page.copy(
                sections = page.sections.take(10),
                continuation = null
            )
            AccountPrefs.lastHomePageJson = NetworkClient.sharedJson.encodeToString(compact)
        }
    }

    // ---- Home Feed + Infinite Scroll Continuation ----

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
        val parsed = parseHomePage(root)
        if (params == null && browseId == "FEmusic_home") {
            saveCachedHomePage(parsed)
        }
        parsed
    }

    suspend fun getHomeContinuation(
        continuationToken: String
    ): Pair<List<HomeSection>, String?> = withContext(Dispatchers.IO) {
        ensureVisitorDataIfNeeded()
        val response = innerTube.browse(
            YouTubeClient.WEB_REMIX,
            continuation = continuationToken,
            setLogin = AccountPrefs.isLoggedIn()
        )
        check(response.status.isSuccess()) { "Home continuation failed (HTTP ${response.status.value})" }
        val text = response.bodyAsTextLimited(FEED_LIMIT_BYTES)
        val root = NetworkClient.sharedJson.parseToJsonElement(text).jsonObject
        val cont = (root["continuationContents"] as? JsonObject)
            ?.get("sectionListContinuation") as? JsonObject
            ?: return@withContext emptyList<HomeSection>() to null

        val sections = mutableListOf<HomeSection>()
        (cont["contents"] as? JsonArray)?.forEach { el ->
            val obj = el as? JsonObject ?: return@forEach
            parseShelfObject(obj)?.let { sections.add(it) }
        }
        val nextToken = extractContinuationToken(cont)
        sections.filter { it.songs.isNotEmpty() || it.cards.isNotEmpty() } to nextToken
    }

    // ---- Search, Letter-by-Letter Suggestions & Bidirectional Google Search History ----

    suspend fun search(
        query: String,
        filter: SearchFilterType
    ): List<SearchResultItem> = withContext(Dispatchers.IO) {
        ensureVisitorDataIfNeeded()
        // setLogin = true when logged in syncs SonicPulse searches to YouTube Music search history!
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

    suspend fun getSearchSuggestions(query: String): SearchSuggestionsResult = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext SearchSuggestionsResult(emptyList(), emptyList())
        try {
            val response = innerTube.getSearchSuggestions(
                YouTubeClient.WEB_REMIX,
                input = query,
                setLogin = false
            )
            if (!response.status.isSuccess()) return@withContext SearchSuggestionsResult(emptyList(), emptyList())
            val root = response.bodyAsJsonObjectLimited(SMALL_LIMIT_BYTES)
            val contents = root["contents"] as? JsonArray ?: return@withContext SearchSuggestionsResult(emptyList(), emptyList())

            val queries = mutableListOf<String>()
            val items = mutableListOf<SearchResultItem>()

            contents.forEach { sectionEl ->
                val sectionContents = (sectionEl as? JsonObject)
                    ?.get("searchSuggestionsSectionRenderer")?.let { it as? JsonObject }
                    ?.get("contents") as? JsonArray
                    ?: return@forEach

                sectionContents.forEach { itemEl ->
                    val obj = itemEl as? JsonObject ?: return@forEach
                    val sugRenderer = obj["searchSuggestionRenderer"] as? JsonObject
                    if (sugRenderer != null) {
                        val text = sugRenderer["suggestion"].runText()?.trim()
                        if (!text.isNullOrBlank()) queries.add(text)
                    } else {
                        val listRenderer = obj["musicResponsiveListItemRenderer"] as? JsonObject
                        if (listRenderer != null) {
                            val song = parseListSong(listRenderer)
                            if (song != null) {
                                items.add(SearchResultItem.Song(song))
                            } else {
                                parseListCard(listRenderer)?.let { items.add(SearchResultItem.Collection(it)) }
                            }
                        }
                    }
                }
            }
            SearchSuggestionsResult(
                queries = queries.distinctBy { it.lowercase() }.take(8),
                items = items.take(5)
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Search suggestions failed: ${e.message}")
            SearchSuggestionsResult(emptyList(), emptyList())
        }
    }

    suspend fun getRemoteSearchHistory(): List<RemoteSearchEntry> = withContext(Dispatchers.IO) {
        if (!AccountPrefs.isLoggedIn() || !innerTube.hasSapCookieAuth()) return@withContext emptyList()
        try {
            val response = innerTube.getSearchSuggestions(
                YouTubeClient.WEB_REMIX,
                input = "",
                setLogin = true
            )
            if (!response.status.isSuccess()) return@withContext emptyList()
            val root = response.bodyAsJsonObjectLimited(SMALL_LIMIT_BYTES)
            val historyRenderers = findAllObjects(root, "historySuggestionRenderer").map { it to true }
            val fallbackRenderers = findAllObjects(root, "searchSuggestionRenderer").map { it to false }

            (historyRenderers + fallbackRenderers).mapNotNull { (renderer, isHistory) ->
                val feedbackToken = findFirstPrimitive(renderer, "feedbackToken")
                val iconType = (renderer["icon"] as? JsonObject)?.get("iconType").primitiveText()
                if (!isHistory && iconType != "HISTORY" && iconType != "SEARCH_HISTORY" && feedbackToken == null) {
                    return@mapNotNull null
                }
                val q = renderer["suggestion"].runText()
                    ?: (renderer["navigationEndpoint"] as? JsonObject)
                        ?.get("searchEndpoint")?.let { it as? JsonObject }
                        ?.get("query").primitiveText()
                q?.trim()?.takeIf { it.isNotEmpty() }?.let { RemoteSearchEntry(it, feedbackToken) }
            }.distinctBy { it.query.lowercase() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Remote search history fetch failed: ${e.message}")
            emptyList()
        }
    }

    suspend fun removeRemoteSearchHistory(feedbackTokens: List<String>): Boolean = withContext(Dispatchers.IO) {
        val tokens = feedbackTokens.filter { it.isNotBlank() }.distinct()
        if (tokens.isEmpty() || !innerTube.hasSapCookieAuth()) return@withContext false
        runCatching {
            val response = innerTube.feedback(YouTubeClient.WEB_REMIX, tokens)
            response.status.isSuccess()
        }.getOrDefault(false)
    }

    // ---- Bidirectional Google Account Like & Playback History Sync ----

    suspend fun syncLikeToYouTube(videoId: String, liked: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (!AccountPrefs.isLoggedIn() || !innerTube.hasSapCookieAuth()) return@withContext false
        runCatching {
            val session = innerTube.sessionSnapshot()
            val response = if (liked) {
                innerTube.likeVideo(YouTubeClient.WEB_REMIX, videoId, session)
            } else {
                innerTube.unlikeVideo(YouTubeClient.WEB_REMIX, videoId, session)
            }
            response.status.isSuccess()
        }.getOrDefault(false)
    }

    suspend fun reportPlaybackStart(stream: ResolvedAudioStream): Boolean = withContext(Dispatchers.IO) {
        val tracking = stream.playbackTracking ?: return@withContext false
        if (!AccountPrefs.isLoggedIn() || !innerTube.hasSapCookieAuth()) return@withContext false
        val playbackUrl = normalizePlaybackStatsUrl(tracking.playbackUrl) ?: return@withContext false
        runCatching {
            val session = innerTube.sessionSnapshot()
            val response = innerTube.registerPlaybackWithSession(
                client = YouTubeClient.WEB_REMIX,
                url = playbackUrl,
                cpn = tracking.clientPlaybackNonce,
                playlistId = null,
                requestSession = session,
                currentMediaTime = "0",
                final = false,
                format = stream.itag
            )
            response.status.isSuccess()
        }.getOrDefault(false)
    }

    suspend fun reportWatchtime(
        stream: ResolvedAudioStream,
        startTimeSec: String,
        endTimeSec: String,
        currentMediaTimeSec: String,
        realTimeSec: String,
        final: Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        val tracking = stream.playbackTracking ?: return@withContext false
        if (!AccountPrefs.isLoggedIn() || !innerTube.hasSapCookieAuth()) return@withContext false
        val watchtimeUrl = normalizePlaybackStatsUrl(tracking.watchtimeUrl) ?: return@withContext false
        runCatching {
            val session = innerTube.sessionSnapshot()
            val response = innerTube.registerWatchtimeWithSession(
                client = YouTubeClient.WEB_REMIX,
                url = watchtimeUrl,
                cpn = tracking.clientPlaybackNonce,
                startTimes = startTimeSec,
                endTimes = endTimeSec,
                currentMediaTime = currentMediaTimeSec,
                realTime = realTimeSec,
                final = final,
                format = stream.itag,
                requestSession = session
            )
            response.status.isSuccess()
        }.getOrDefault(false)
    }

    private fun normalizePlaybackStatsUrl(value: String?): String? {
        if (value.isNullOrBlank()) return null
        val parsed = runCatching { Url(value) }.getOrNull() ?: return null
        if (parsed.protocol != URLProtocol.HTTPS || parsed.port != 443) return null
        if (parsed.encodedPath !in setOf("/api/stats/playback", "/api/stats/watchtime")) return null
        return when (parsed.host) {
            "music.youtube.com", "s.youtube.com" -> value
            else -> null
        }
    }

    suspend fun getRemoteHistory(): List<SongItem> = withContext(Dispatchers.IO) {
        if (!AccountPrefs.isLoggedIn()) return@withContext emptyList()
        runCatching {
            val response = innerTube.browse(
                YouTubeClient.WEB_REMIX,
                browseId = "FEmusic_history",
                setLogin = true
            )
            if (!response.status.isSuccess()) return@withContext emptyList()
            val root = NetworkClient.sharedJson.parseToJsonElement(response.bodyAsTextLimited(FEED_LIMIT_BYTES)).jsonObject
            extractAllSongs(root).distinctBy { it.videoId }
        }.getOrDefault(emptyList())
    }

    // ---- Library Sync (Likes, Playlists, Albums, Artists, Create Playlist) ----

    suspend fun getLikedSongs(): List<SongItem> = withContext(Dispatchers.IO) {
        if (!AccountPrefs.isLoggedIn()) return@withContext emptyList()
        runCatching {
            val response = innerTube.browse(
                YouTubeClient.WEB_REMIX,
                browseId = "VLLM",
                setLogin = true
            )
            if (!response.status.isSuccess()) return@withContext emptyList()
            val root = NetworkClient.sharedJson.parseToJsonElement(response.bodyAsTextLimited(FEED_LIMIT_BYTES)).jsonObject
            extractAllSongs(root).distinctBy { it.videoId }
        }.getOrDefault(emptyList())
    }

    suspend fun getUserPlaylists(): List<BrowseCardItem> = withContext(Dispatchers.IO) {
        if (!AccountPrefs.isLoggedIn()) return@withContext emptyList()
        runCatching {
            val response = innerTube.browse(
                YouTubeClient.WEB_REMIX,
                browseId = "FEmusic_liked_playlists",
                setLogin = true
            )
            if (!response.status.isSuccess()) return@withContext emptyList()
            val root = NetworkClient.sharedJson.parseToJsonElement(response.bodyAsTextLimited(FEED_LIMIT_BYTES)).jsonObject
            extractAllCollections(root, includeArtists = false).distinctBy { it.browseId }
        }.getOrDefault(emptyList())
    }

    /**
     * The Explore page: YouTube Music's own "New releases / For you / Moods & moments / Genres /
     * Decades" shelves. `FEmusic_explore` is the real tab and carries artwork; `FEmusic_moods_and_genres`
     * is the browse-all fallback used when the explore payload is unavailable in a region, so the
     * tab always mirrors what YouTube currently publishes instead of a hard-coded list.
     */
    suspend fun getExplorePage(): List<ExploreShelf> = withContext(Dispatchers.IO) {
        ensureVisitorDataIfNeeded()
        listOf("FEmusic_explore", "FEmusic_moods_and_genres").firstNotNullOfOrNull { id ->
            runCatching { browseExplore(id, null) }.getOrNull()?.takeIf { it.isNotEmpty() }
        } ?: emptyList()
    }

    /** One category/section opened from Explore (mood tile, "New releases", "Charts", a genre…). */
    suspend fun getExploreCategory(browseId: String, params: String?): List<ExploreShelf> =
        withContext(Dispatchers.IO) {
            ensureVisitorDataIfNeeded()
            runCatching { browseExplore(browseId, params) }.getOrDefault(emptyList())
        }

    private suspend fun browseExplore(browseId: String, params: String?): List<ExploreShelf> {
        val response = innerTube.browse(
            YouTubeClient.WEB_REMIX,
            browseId = browseId,
            params = params,
            setLogin = AccountPrefs.isLoggedIn()
        )
        if (!response.status.isSuccess()) return emptyList()
        val root = NetworkClient.sharedJson
            .parseToJsonElement(response.bodyAsTextLimited(FEED_LIMIT_BYTES)).jsonObject
        return parseExploreShelves(root)
    }

    private fun parseExploreShelves(root: JsonObject): List<ExploreShelf> {
        val shelves = mutableListOf<ExploreShelf>()
        findAllObjects(root, "musicCarouselShelfRenderer").forEach { shelf ->
            val header = (shelf["header"] as? JsonObject)?.let { h ->
                (h["musicCarouselShelfBasicHeaderRenderer"] as? JsonObject)
                    ?: (h["musicImmersiveCarouselShelfBasicHeaderRenderer"] as? JsonObject)
            }
            val title = header?.get("title").runText().orEmpty().ifBlank { "Explore" }
            val cards = mutableListOf<ExploreCard>()
            findAllObjects(shelf, "musicTwoRowItemRenderer").forEach { obj ->
                parseExploreTwoRow(obj)?.let(cards::add)
            }
            findAllObjects(shelf, "musicResponsiveListItemRenderer").forEach { obj ->
                parseExploreListItem(obj)?.let(cards::add)
            }
            val unique = cards.distinctBy { "${it.browseId}|${it.videoId}|${it.title}" }
                .filter { it.title.isNotBlank() }
            if (unique.isNotEmpty()) shelves.add(ExploreShelf(title, unique.take(30)))
        }
        return shelves.filter { it.cards.isNotEmpty() }.take(14)
    }

    private fun parseExploreTwoRow(renderer: JsonObject): ExploreCard? {
        val title = renderer["title"].runText()?.takeIf { it.isNotBlank() } ?: return null
        val nav = renderer["navigationEndpoint"] as? JsonObject
        val browse = nav?.get("browseEndpoint") as? JsonObject
        val watch = nav?.get("watchEndpoint") as? JsonObject
        val watchPlaylist = nav?.get("watchPlaylistEndpoint") as? JsonObject
        val browseId = browse?.get("browseId").primitiveText().orEmpty()
        val params = browse?.get("params").primitiveText()?.takeIf { it.isNotBlank() }
        val pageType = (browse?.get("browseEndpointContextSupportedConfigs") as? JsonObject)
            ?.get("browseEndpointContextMusicConfig")?.let { it as? JsonObject }
            ?.get("pageType").primitiveText()
        val videoId = watch?.get("videoId").primitiveText()
        val kind = exploreKindOf(browseId, pageType, videoId, watchPlaylist != null) ?: return null
        // A mood/genre tile has no artwork of its own; those render as coloured glass tiles.
        if (kind == ExploreKind.ALBUM || kind == ExploreKind.PLAYLIST || kind == ExploreKind.ARTIST) {
            if (browseId.isBlank()) return null
        }
        // Radio/watchPlaylist cards only expose a playlistId; VL-prefixed it is a normal browse id.
        val resolvedBrowseId = browseId.ifBlank {
            watchPlaylist?.get("playlistId").primitiveText()?.let { "VL$it" }.orEmpty()
        }
        if (resolvedBrowseId.isBlank() && videoId.isNullOrBlank()) return null
        return ExploreCard(
            title = title,
            subtitle = renderer["subtitle"].runText().orEmpty(),
            browseId = resolvedBrowseId,
            params = params,
            thumbnailUrl = extractThumbnailUrl(renderer)?.let { normalizeThumbnailUrl(it) },
            kind = kind,
            videoId = videoId
        )
    }

    private fun parseExploreListItem(renderer: JsonObject): ExploreCard? {
        val nav = renderer["navigationEndpoint"] as? JsonObject
        val browse = nav?.get("browseEndpoint") as? JsonObject
        val watch = nav?.get("watchEndpoint") as? JsonObject
        val firstRun = (renderer["flexColumns"] as? JsonArray)?.getOrNull(0)
            ?.let { (it as? JsonObject)?.get("musicResponsiveListItemFlexColumnRenderer") as? JsonObject }
            ?.get("text")?.let { it as? JsonObject }
            ?.get("runs")?.let { it as? JsonArray }
            ?.getOrNull(0)?.let { it as? JsonObject }
        val title = renderer["text"].runText()
            ?: firstRun?.get("text").primitiveText()
            ?: firstRun?.get("text").runText()
            ?: return null
        if (title.isBlank()) return null
        val browseId = browse?.get("browseId").primitiveText().orEmpty()
        val params = browse?.get("params").primitiveText()?.takeIf { it.isNotBlank() }
        val videoId = watch?.get("videoId").primitiveText()
        val kind = exploreKindOf(browseId, null, videoId, false) ?: return null
        val subtitle = (renderer["secondaryText"] as? JsonObject).runText().orEmpty()
        return ExploreCard(
            title = title,
            subtitle = subtitle,
            browseId = browseId,
            params = params,
            thumbnailUrl = extractThumbnailUrl(renderer)?.let { normalizeThumbnailUrl(it) },
            kind = kind,
            videoId = videoId
        )
    }

    private fun exploreKindOf(
        browseId: String,
        pageType: String?,
        videoId: String?,
        isWatchPlaylist: Boolean
    ): ExploreKind? = when {
        pageType == "MUSIC_PAGE_TYPE_ALBUM" || browseId.startsWith("MPRE") -> ExploreKind.ALBUM
        pageType == "MUSIC_PAGE_TYPE_ARTIST" ||
            (browseId.startsWith("UC") || browseId.startsWith("MPLAUC")) -> ExploreKind.ARTIST
        pageType == "MUSIC_PAGE_TYPE_PLAYLIST" ||
            browseId.startsWith("VL") || browseId.startsWith("RD") || isWatchPlaylist -> ExploreKind.PLAYLIST
        browseId.startsWith("FEmusic_") || browseId.contains("moods_and_genres") ||
            browseId.startsWith("RD") || (browseId.isNotBlank() && videoId == null) -> ExploreKind.CATEGORY
        videoId != null -> ExploreKind.VIDEO
        else -> null
    }

    suspend fun getLikedAlbums(): List<BrowseCardItem> = withContext(Dispatchers.IO) {
        if (!AccountPrefs.isLoggedIn()) return@withContext emptyList()
        runCatching {
            val response = innerTube.browse(
                YouTubeClient.WEB_REMIX,
                browseId = "FEmusic_liked_albums",
                setLogin = true
            )
            if (!response.status.isSuccess()) return@withContext emptyList()
            val root = NetworkClient.sharedJson.parseToJsonElement(response.bodyAsTextLimited(FEED_LIMIT_BYTES)).jsonObject
            extractAllCollections(root, includeArtists = false).distinctBy { it.browseId }
        }.getOrDefault(emptyList())
    }

    suspend fun getLibraryArtists(): List<BrowseCardItem> = withContext(Dispatchers.IO) {
        if (!AccountPrefs.isLoggedIn()) return@withContext emptyList()
        runCatching {
            val primary = innerTube.browse(
                YouTubeClient.WEB_REMIX,
                browseId = "FEmusic_library_corpus_artists",
                setLogin = true
            )
            val artists = if (primary.status.isSuccess()) {
                val root = NetworkClient.sharedJson.parseToJsonElement(primary.bodyAsTextLimited(FEED_LIMIT_BYTES)).jsonObject
                extractAllCollections(root, includeArtists = true).filter { it.isArtist }
            } else {
                emptyList()
            }
            if (artists.isNotEmpty()) return@withContext artists.distinctBy { it.browseId }

            val fallback = innerTube.browse(
                YouTubeClient.WEB_REMIX,
                browseId = "FEmusic_library_corpus_track_artists",
                setLogin = true
            )
            if (!fallback.status.isSuccess()) return@withContext emptyList()
            val root = NetworkClient.sharedJson.parseToJsonElement(fallback.bodyAsTextLimited(FEED_LIMIT_BYTES)).jsonObject
            extractAllCollections(root, includeArtists = true).filter { it.isArtist }.distinctBy { it.browseId }
        }.getOrDefault(emptyList())
    }

    suspend fun createRemotePlaylist(title: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            check(AccountPrefs.isLoggedIn() && innerTube.hasSapCookieAuth()) { "Sign in required" }
            val clean = title.trim()
            require(clean.isNotEmpty()) { "Playlist name cannot be empty" }
            val response = innerTube.createPlaylist(YouTubeClient.WEB_REMIX, clean)
            check(response.status.isSuccess()) { "Create playlist failed (HTTP ${response.status.value})" }
            val root = response.bodyAsJsonObjectLimited(SMALL_LIMIT_BYTES)
            root["playlistId"].primitiveText() ?: error("Missing playlistId in response")
        }
    }

    /**
     * True when account *writes* (add-to-playlist, create playlist, like) can actually go through:
     * a cookie session alone is not enough, InnerTube needs the SAPISID auth header. The UI uses
     * this to promise "syncs to your account" only when it is really possible.
     */
    fun canSyncAccount(): Boolean = runCatching {
        AccountPrefs.isLoggedIn() && innerTube.hasSapCookieAuth()
    }.getOrDefault(false)

    /**
     * True when a playlist can actually receive new tracks. Auto-generated YouTube Music mixes
     * (RDAMVM…, RDEM…, RD_WATCH:…) and system shelves reject `edit_playlist`, so the picker hides
     * them instead of failing with a confusing error.
     */
    fun isEditablePlaylist(browseId: String): Boolean {
        if (browseId.startsWith("LOCAL_PL_")) return true
        val id = playlistIdOf(browseId)
        return id.startsWith("PL") || id.startsWith("VLPL") || id.startsWith("RDCLAK")
    }

    /** Strips the InnerTube browse prefix so "VLPL123…" becomes the real playlist id "PL123…". */
    fun playlistIdOf(browseId: String): String =
        if (browseId.startsWith("VL")) browseId.removePrefix("VL") else browseId

    /**
     * Adds a track to the user's YouTube Music playlist (same mutation the official app uses:
     * `browse/edit_playlist` + `Action.addVideoAction`), so the song shows up on every device
     * signed into that account — not just inside SonicPulse.
     */
    suspend fun addToRemotePlaylist(browseId: String, videoId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                check(AccountPrefs.isLoggedIn() && innerTube.hasSapCookieAuth()) {
                    "Sign in with your Google Account first"
                }
                val playlistId = playlistIdOf(browseId)
                require(playlistId.isNotBlank()) { "Invalid playlist" }
                val response = innerTube.addToPlaylist(YouTubeClient.WEB_REMIX, playlistId, videoId)
                check(response.status.isSuccess()) {
                    "YouTube Music rejected the request (HTTP ${response.status.value})"
                }
            }
        }

    suspend fun getCollectionSongs(
        browseId: String,
        fallbackThumbnailUrl: String? = null
    ): List<SongItem> = withContext(Dispatchers.IO) {
        ensureVisitorDataIfNeeded()
        // Support YouTube Music Mix / Radio cards that use watchPlaylistEndpoint
        if (browseId.startsWith("RD_WATCH:")) {
            val playlistId = browseId.removePrefix("RD_WATCH:")
            return@withContext getRadioQueue(playlistId = playlistId).songs
        }
        val normalizedId = if (browseId.startsWith("PL") || browseId.startsWith("RDCLAK") || browseId == "LM" || browseId.startsWith("OLAK")) {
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
        val headerThumb = extractHeaderThumbnailUrl(root) ?: normalizeThumbnailUrl(fallbackThumbnailUrl)

        // Extract from the primary playlist/album shelf first so bottom "Related / Other versions" never mix in
        val primaryContainer: JsonObject = findFirstObject(root, "musicPlaylistShelfRenderer")
            ?: findFirstObject(root, "musicShelfRenderer")
            ?: root
        val primarySongs = extractAllSongs(primaryContainer, fallbackThumb = headerThumb)
        val songs = if (primarySongs.isNotEmpty()) {
            primarySongs
        } else {
            extractAllSongs(root, fallbackThumb = headerThumb)
        }
        songs.distinctBy { it.videoId }
    }

    /**
     * Fetches YouTube Music Up Next / Radio songs with infinite continuation support
     * (matching Metrolist's YouTubeRadioParser).
     */
    suspend fun getRadioQueue(
        videoId: String? = null,
        playlistId: String? = null,
        continuation: String? = null
    ): RadioQueuePage = withContext(Dispatchers.IO) {
        ensureVisitorDataIfNeeded()
        val effectivePlaylistId = if (continuation == null) {
            playlistId ?: videoId?.let { "RDAMVM$it" }
        } else {
            playlistId
        }
        val response = innerTube.next(
            client = YouTubeClient.WEB_REMIX,
            videoId = if (continuation == null) videoId else null,
            playlistId = effectivePlaylistId,
            continuation = continuation
        )
        if (!response.status.isSuccess()) {
            return@withContext RadioQueuePage(emptyList(), null)
        }
        val root = response.bodyAsJsonObjectLimited(FEED_LIMIT_BYTES)
        parseRadioQueueResponse(root)
    }

    private fun parseRadioQueueResponse(root: JsonObject): RadioQueuePage {
        val tabs = (root["contents"] as? JsonObject)
            ?.get("singleColumnMusicWatchNextResultsRenderer")?.let { it as? JsonObject }
            ?.get("tabbedRenderer")?.let { it as? JsonObject }
            ?.get("watchNextTabbedResultsRenderer")?.let { it as? JsonObject }
            ?.get("tabs") as? JsonArray

        val panelRenderer = (tabs?.getOrNull(0) as? JsonObject)
            ?.get("tabRenderer")?.let { it as? JsonObject }
            ?.get("content")?.let { it as? JsonObject }
            ?.get("musicQueueRenderer")?.let { it as? JsonObject }
            ?.get("content")?.let { it as? JsonObject }
            ?.get("playlistPanelRenderer") as? JsonObject

        val queuePanel = panelRenderer
            ?: (root["continuationContents"] as? JsonObject)
                ?.get("playlistPanelContinuation") as? JsonObject
            ?: return RadioQueuePage(emptyList(), null)

        val contents = queuePanel["contents"] as? JsonArray
        val songs = mutableListOf<SongItem>()
        contents?.forEach { el ->
            val obj = el as? JsonObject ?: return@forEach
            parsePlaylistPanelSong(obj)?.let(songs::add)
        }

        val conts = queuePanel["continuations"] as? JsonArray
        val radioToken = conts?.firstNotNullOfOrNull { el ->
            val obj = el as? JsonObject ?: return@firstNotNullOfOrNull null
            (obj["nextRadioContinuationData"] as? JsonObject)?.get("continuation").primitiveText()
                ?: (obj["nextContinuationData"] as? JsonObject)?.get("continuation").primitiveText()
        }?.takeIf { it.isNotBlank() } ?: extractContinuationToken(queuePanel)

        return RadioQueuePage(
            songs = songs.distinctBy { it.videoId },
            continuation = radioToken
        )
    }

    private fun parsePlaylistPanelSong(item: JsonObject): SongItem? {
        val renderer = (item["playlistPanelVideoRenderer"] as? JsonObject)
            ?: (item["playlistPanelVideoWrapperRenderer"] as? JsonObject)
                ?.get("primaryRenderer")?.let { it as? JsonObject }
                ?.get("playlistPanelVideoRenderer") as? JsonObject
            ?: return null

        val videoId = renderer["videoId"].primitiveText()?.takeIf { it.isNotBlank() } ?: return null
        val title = renderer["title"].runText()?.takeIf { it.isNotBlank() } ?: return null

        val artistRuns = (renderer["longBylineText"] as? JsonObject)?.get("runs") as? JsonArray
            ?: (renderer["shortBylineText"] as? JsonObject)?.get("runs") as? JsonArray
        val artistParts = mutableListOf<String>()
        artistRuns?.forEach { runEl ->
            val text = (runEl as? JsonObject)?.get("text").primitiveText()?.trim().orEmpty()
            if (text.isEmpty() || text == "•" || text == "·" || text == "&" || text == ",") return@forEach
            if (parseDurationSeconds(text) == null && !text.matches(Regex("^\\d{4}$")) && artistParts.size < 2) {
                artistParts.add(text)
            }
        }
        val durationSec = parseDurationSeconds(renderer["lengthText"].runText().orEmpty()) ?: 0L
        val thumb = extractThumbnailUrl(renderer) ?: fallbackYoutubeThumb(videoId)

        return SongItem.fromVideoId(
            videoId = videoId,
            title = title,
            artist = artistParts.joinToString(" • ").ifBlank { "YouTube Music" },
            thumbnailUrl = thumb,
            durationSec = durationSec
        )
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

        val continuation = sectionList?.let { extractContinuationToken(it) }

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
            sections = filteredSections.filter { it.songs.isNotEmpty() || it.cards.isNotEmpty() },
            continuation = continuation
        )
    }

    private fun extractContinuationToken(container: JsonObject): String? {
        val conts = container["continuations"] as? JsonArray
        conts?.forEach { el ->
            val obj = el as? JsonObject ?: return@forEach
            val nextData = obj["nextContinuationData"] as? JsonObject
            val token = nextData?.get("continuation").primitiveText()
            if (!token.isNullOrBlank()) return token
        }
        val contItem = findFirstObject(container, "continuationItemRenderer")
        val cmdToken = (contItem?.get("continuationEndpoint") as? JsonObject)
            ?.get("continuationCommand")?.let { it as? JsonObject }
            ?.get("token").primitiveText()
        return cmdToken?.takeIf { it.isNotBlank() }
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
                        ?: parseListCard(listRenderer, includeArtists = true)?.let(cards::add)
                } else {
                    val twoRow = itemObj["musicTwoRowItemRenderer"] as? JsonObject
                    if (twoRow != null) {
                        val song = parseTwoRowSong(twoRow)
                        if (song != null) {
                            songs.add(song)
                        } else {
                            parseTwoRowCard(twoRow, includeArtists = true)?.let(cards::add)
                        }
                    }
                }
            }
            val isSongList = songs.size >= cards.size && songs.isNotEmpty()
            return HomeSection(
                title = title,
                songs = songs.distinctBy { it.videoId },
                cards = cards.distinctBy { it.browseId },
                isSongList = isSongList
            )
        }

        val shelf = (obj["musicShelfRenderer"] as? JsonObject) ?: (obj["musicPlaylistShelfRenderer"] as? JsonObject)
        if (shelf != null) {
            val title = shelf["title"].runText().orEmpty().ifBlank { "Songs" }
            val songs = mutableListOf<SongItem>()
            val cards = mutableListOf<BrowseCardItem>()
            (shelf["contents"] as? JsonArray)?.forEach { itemEl ->
                val itemObj = itemEl as? JsonObject ?: return@forEach
                val listRenderer = itemObj["musicResponsiveListItemRenderer"] as? JsonObject ?: return@forEach
                parseListSong(listRenderer)?.let(songs::add)
                    ?: parseListCard(listRenderer, includeArtists = true)?.let(cards::add)
            }
            return HomeSection(
                title = title,
                songs = songs.distinctBy { it.videoId },
                cards = cards.distinctBy { it.browseId },
                isSongList = songs.isNotEmpty()
            )
        }

        return null
    }

    private fun parseSearchResults(root: JsonObject, filter: SearchFilterType): List<SearchResultItem> {
        val results = mutableListOf<SearchResultItem>()
        val renderers = findAllObjects(root, "musicResponsiveListItemRenderer")
        for (renderer in renderers) {
            if (filter == SearchFilterType.ALBUMS || filter == SearchFilterType.PLAYLISTS) {
                parseListCard(renderer, includeArtists = false)?.let { results.add(SearchResultItem.Collection(it)) }
            } else {
                val song = parseListSong(renderer)
                if (song != null) {
                    results.add(SearchResultItem.Song(song))
                } else {
                    parseListCard(renderer, includeArtists = true)?.let { results.add(SearchResultItem.Collection(it)) }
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

    private fun extractAllSongs(root: JsonObject, fallbackThumb: String? = null): List<SongItem> {
        val songs = mutableListOf<SongItem>()
        findAllObjects(root, "musicResponsiveListItemRenderer").forEach { renderer ->
            parseListSong(renderer, fallbackThumb = fallbackThumb)?.let(songs::add)
        }
        if (songs.isEmpty()) {
            findAllObjects(root, "musicTwoRowItemRenderer").forEach { renderer ->
                parseTwoRowSong(renderer)?.let { song ->
                    songs.add(if (song.thumbnailUrl.isNullOrBlank() && fallbackThumb != null) song.copy(thumbnailUrl = fallbackThumb) else song)
                }
            }
        }
        return songs
    }

    private fun extractAllCollections(root: JsonObject, includeArtists: Boolean): List<BrowseCardItem> {
        val cards = mutableListOf<BrowseCardItem>()
        findAllObjects(root, "musicTwoRowItemRenderer").forEach { renderer ->
            parseTwoRowCard(renderer, includeArtists = includeArtists)?.let(cards::add)
        }
        findAllObjects(root, "musicResponsiveListItemRenderer").forEach { renderer ->
            parseListCard(renderer, includeArtists = includeArtists)?.let(cards::add)
        }
        return cards
    }

    private fun parseListSong(renderer: JsonObject, fallbackThumb: String? = null): SongItem? {
        // If this row's primary navigationEndpoint is a browseEndpoint (Album/Playlist/Artist),
        // it is a collection — NEVER misparse it as a song using a random menu/overlay videoId!
        val nav = renderer["navigationEndpoint"] as? JsonObject
        if (nav?.get("browseEndpoint") is JsonObject && renderer["playlistItemData"] == null) {
            return null
        }

        val flexCols = renderer["flexColumns"] as? JsonArray ?: return null
        val firstRunNav = flexCols.getOrNull(0)
            ?.let { (it as? JsonObject)?.get("musicResponsiveListItemFlexColumnRenderer") as? JsonObject }
            ?.get("text")?.let { it as? JsonObject }
            ?.get("runs")?.let { it as? JsonArray }
            ?.getOrNull(0)?.let { it as? JsonObject }
            ?.get("navigationEndpoint") as? JsonObject

        val overlayPlayEndpoint = (renderer["overlay"] as? JsonObject)
            ?.get("musicItemThumbnailOverlayRenderer")?.let { it as? JsonObject }
            ?.get("content")?.let { it as? JsonObject }
            ?.get("musicPlayButtonRenderer")?.let { it as? JsonObject }
            ?.get("playNavigationEndpoint") as? JsonObject

        // Strict videoId extraction order (matching Metrolist — never scans unrelated menu endpoints)
        val videoId = (renderer["playlistItemData"] as? JsonObject)?.get("videoId").primitiveText()
            ?: (nav?.get("watchEndpoint") as? JsonObject)?.get("videoId").primitiveText()
            ?: (firstRunNav?.get("watchEndpoint") as? JsonObject)?.get("videoId").primitiveText()
            ?: (overlayPlayEndpoint?.get("watchEndpoint") as? JsonObject)?.get("videoId").primitiveText()
            ?: return null
        if (videoId.isBlank()) return null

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

        val thumb = extractThumbnailUrl(renderer) ?: fallbackThumb ?: fallbackYoutubeThumb(videoId)
        return SongItem.fromVideoId(
            videoId = videoId,
            title = title,
            artist = artistParts.joinToString(" • ").ifBlank { "YouTube Music" },
            thumbnailUrl = thumb,
            durationSec = durationSec
        )
    }

    private fun parseTwoRowSong(renderer: JsonObject): SongItem? {
        val nav = renderer["navigationEndpoint"] as? JsonObject ?: return null
        // Mix / Radio cards that navigate via watchPlaylistEndpoint or browseEndpoint are NOT single songs
        if (nav["browseEndpoint"] is JsonObject || nav["watchPlaylistEndpoint"] is JsonObject) {
            return null
        }
        val watchEndpoint = nav["watchEndpoint"] as? JsonObject ?: return null
        val videoId = watchEndpoint["videoId"].primitiveText()?.takeIf { it.isNotBlank() } ?: return null

        val title = renderer["title"].runText()?.takeIf { it.isNotBlank() } ?: return null
        val subtitleRaw = renderer["subtitle"].runText().orEmpty()
        val playlistId = watchEndpoint["playlistId"].primitiveText()

        // Home Mix cards (e.g. "My Supermix", "Replay Mix", "Song mixes") have a Mix playlistId
        // and no "Song •" / "Video •" prefix — route them as a Mix collection card instead of a single song!
        if (!playlistId.isNullOrBlank() &&
            (playlistId.startsWith("RDTMAK") || playlistId.startsWith("RDCLAK") || playlistId.startsWith("RDAMPL")) &&
            (title.contains("mix", ignoreCase = true) || subtitleRaw.contains("mix", ignoreCase = true) ||
                subtitleRaw.contains("playlist", ignoreCase = true))
        ) {
            return null
        }

        val subtitle = subtitleRaw
            .replace("Song • ", "")
            .replace("Video • ", "")
            .trim()
        val thumb = extractThumbnailUrl(renderer) ?: fallbackYoutubeThumb(videoId)
        return SongItem.fromVideoId(
            videoId = videoId,
            title = title,
            artist = subtitle.ifBlank { "YouTube Music" },
            thumbnailUrl = thumb,
            durationSec = 0L
        )
    }

    private fun parseTwoRowCard(renderer: JsonObject, includeArtists: Boolean = true): BrowseCardItem? {
        val nav = renderer["navigationEndpoint"] as? JsonObject ?: return null
        val browseEndpoint = nav["browseEndpoint"] as? JsonObject
        val watchPlaylistEndpoint = nav["watchPlaylistEndpoint"] as? JsonObject
        val watchEndpoint = nav["watchEndpoint"] as? JsonObject

        val browseId: String
        var pageType: String? = null
        if (browseEndpoint != null) {
            browseId = browseEndpoint["browseId"].primitiveText()?.takeIf { it.isNotBlank() } ?: return null
            if (browseId == "FEmusic_liked_videos" || browseId == "LM" || browseId == "SE") return null
            pageType = (browseEndpoint["browseEndpointContextSupportedConfigs"] as? JsonObject)
                ?.get("browseEndpointContextMusicConfig")?.let { it as? JsonObject }
                ?.get("pageType").primitiveText()
        } else if (watchPlaylistEndpoint != null) {
            val playlistId = watchPlaylistEndpoint["playlistId"].primitiveText()?.takeIf { it.isNotBlank() } ?: return null
            browseId = "RD_WATCH:$playlistId"
        } else if (watchEndpoint != null) {
            val playlistId = watchEndpoint["playlistId"].primitiveText()?.takeIf { it.isNotBlank() } ?: return null
            browseId = "RD_WATCH:$playlistId"
        } else {
            return null
        }

        val isArtist = pageType == "MUSIC_PAGE_TYPE_ARTIST" ||
            pageType == "MUSIC_PAGE_TYPE_USER_CHANNEL" ||
            pageType == "MUSIC_PAGE_TYPE_LIBRARY_ARTIST" ||
            browseId.startsWith("UC") ||
            browseId.startsWith("MPLAUC")
        if (isArtist && !includeArtists) return null

        val title = renderer["title"].runText()?.takeIf { it.isNotBlank() } ?: return null
        val subtitle = renderer["subtitle"].runText().orEmpty()
        val thumb = extractThumbnailUrl(renderer)
        return BrowseCardItem(
            browseId = browseId,
            title = title,
            subtitle = subtitle,
            thumbnailUrl = thumb,
            isAlbum = pageType == "MUSIC_PAGE_TYPE_ALBUM" || browseId.startsWith("MPREb_"),
            isArtist = isArtist
        )
    }

    private fun parseListCard(renderer: JsonObject, includeArtists: Boolean = true): BrowseCardItem? {
        val nav = renderer["navigationEndpoint"] as? JsonObject ?: return null
        val browseEndpoint = nav["browseEndpoint"] as? JsonObject ?: return null
        val browseId = browseEndpoint["browseId"].primitiveText()?.takeIf { it.isNotBlank() } ?: return null
        val pageType = (browseEndpoint["browseEndpointContextSupportedConfigs"] as? JsonObject)
            ?.get("browseEndpointContextMusicConfig")?.let { it as? JsonObject }
            ?.get("pageType").primitiveText()
        val isArtist = pageType == "MUSIC_PAGE_TYPE_ARTIST" ||
            pageType == "MUSIC_PAGE_TYPE_USER_CHANNEL" ||
            pageType == "MUSIC_PAGE_TYPE_LIBRARY_ARTIST" ||
            browseId.startsWith("UC") ||
            browseId.startsWith("MPLAUC")
        if (isArtist && !includeArtists) return null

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
            isAlbum = pageType == "MUSIC_PAGE_TYPE_ALBUM" || browseId.startsWith("MPREb_"),
            isArtist = isArtist
        )
    }

    private fun extractHeaderThumbnailUrl(root: JsonObject): String? {
        val header = findFirstObject(root, "musicResponsiveHeaderRenderer")
            ?: findFirstObject(root, "musicDetailHeaderRenderer")
            ?: findFirstObject(root, "musicEditablePlaylistDetailHeaderRenderer")
            ?: findFirstObject(root, "musicImmersiveHeaderRenderer")
            ?: return null
        return extractThumbnailUrl(header)
    }

    private fun extractThumbnailUrl(obj: JsonObject): String? {
        val thumbContainer = (obj["thumbnail"] as? JsonObject)
            ?: (obj["thumbnailRenderer"] as? JsonObject)
            ?: return null
        val musicThumb = (thumbContainer["musicThumbnailRenderer"] as? JsonObject)
            ?.get("thumbnail")?.let { it as? JsonObject }
            ?: (thumbContainer["croppedSquareThumbnailRenderer"] as? JsonObject)
                ?.get("thumbnail")?.let { it as? JsonObject }
            ?: (thumbContainer["thumbnail"] as? JsonObject)
            ?: thumbContainer
        val arr = musicThumb["thumbnails"] as? JsonArray ?: return null
        val raw = arr.lastOrNull()
            ?.let { (it as? JsonObject)?.get("url").primitiveText() }
        return normalizeThumbnailUrl(raw)
    }

    private fun normalizeThumbnailUrl(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val withScheme = when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("http://") -> "https://${trimmed.removePrefix("http://")}"
            else -> trimmed
        }
        // Upgrade tiny 60px/120px Google artwork URLs to crisp 544px square without wasting RAM
        return if (withScheme.contains("googleusercontent.com")) {
            withScheme.replace(Regex("=w\\d+-h\\d+[^&]*$"), "=w544-h544-l90-rj")
        } else {
            withScheme
        }
    }

    private fun fallbackYoutubeThumb(videoId: String): String =
        "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"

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
