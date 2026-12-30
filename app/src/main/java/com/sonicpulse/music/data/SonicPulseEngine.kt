package com.sonicpulse.music.data

import android.content.Context
import android.net.Uri
import android.util.Log
import com.sonicpulse.music.data.lyrics.LyricLine
import com.sonicpulse.music.data.lyrics.LyricsRepository
import com.sonicpulse.music.data.lyrics.LyricsResult
import com.sonicpulse.music.data.lyrics.LyricsSettings
import com.metrolist.innertubex.InnerTube
import com.metrolist.innertubex.InnerTubeLogEvent
import com.metrolist.innertubex.InnerTubeLogLevel
import com.metrolist.innertubex.InnerTubeLogger
import com.metrolist.innertubex.bodyAsJsonObjectLimited
import com.metrolist.innertubex.transcriptCues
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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
import java.util.concurrent.ConcurrentHashMap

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

/** The artist and album pages a track links to. */
data class SongLinks(
    val artistId: String? = null,
    val artistName: String = "",
    val albumId: String? = null,
    val albumName: String = ""
)

data class ArtistPage(
    val name: String,
    val imageUrl: String?,
    val subscribers: String,
    val monthlyListeners: String,
    val about: String,
    val channelId: String,
    val subscribed: Boolean,
    val playPlaylistId: String?,
    val radioPlaylistId: String?,
    val sections: List<HomeSection>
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
    val isSongList: Boolean = false,
    val label: String? = null,
    val headerThumbnail: String? = null,
    val headerIsArtist: Boolean = false,
    val browseId: String? = null,
    val params: String? = null,
    val isGrid: Boolean = false,
    val kind: String = "",
    val moods: List<HomeChip> = emptyList()
)

@Serializable
data class HomePageData(
    val chips: List<HomeChip>,
    val speedDialSongs: List<SongItem>,
    val sections: List<HomeSection>,
    val continuation: String? = null,
    val speedDialCards: List<BrowseCardItem> = emptyList()
)

enum class SearchFilterType(val label: String, val params: String?) {
    SONGS("Songs", "EgWKAQIIAWoKEAkQBRAKEAMQBA%3D%3D"),
    VIDEOS("Videos", "EgWKAQIQAWoKEAkQChAFEAMQBA%3D%3D"),
    ALBUMS("Albums", "EgWKAQIYAWoKEAkQChAFEAMQBA%3D%3D"),
    PLAYLISTS("Featured playlists", "EgeKAQQoADgBagwQDhAKEAMQBRAJEAQ%3D"),
    ARTISTS("Artists", "EgWKAQIgAWoKEAkQChAFEAMQBA%3D%3D"),
    COMMUNITY_PLAYLISTS("Community playlists", "EgeKAQQoAEABagoQAxAEEAoQCRAF")
}

sealed class SearchResultItem {
    data class Song(val song: SongItem) : SearchResultItem()
    data class Collection(val card: BrowseCardItem) : SearchResultItem()
}

data class TopResult(val item: SearchResultItem, val subtitle: String)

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

    @Volatile
    private var appContext: Context? = null

    private data class CachedChipPage(val page: HomePageData, val fetchedAtMs: Long)
    private val homeChipCache = LinkedHashMap<String, CachedChipPage>(8, 0.75f, true)
    private val homeChipCacheLock = Any()

    private data class CachedCounterpart(val counterpart: VideoCounterpart?, val fetchedAtMs: Long)
    private val videoCounterpartCache = LinkedHashMap<String, CachedCounterpart>(128, 0.75f, true)
    private val videoCounterpartLock = Any()
    private val inFlightCounterparts = ConcurrentHashMap<String, Deferred<VideoCounterpart?>>()

    private val lyricsCache = LinkedHashMap<String, LyricsResult>(24, 0.75f, true)
    private val lyricsCacheLock = Any()

    fun init(context: Context) {
        BlockedStore.init(context)
        LyricsSettings.init(context)
        LyricsRepository.init(context)
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val appCtx = context.applicationContext
            appContext = appCtx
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
        val isRootHome = params == null && browseId == "FEmusic_home"
        val chipKey = if (!isRootHome) "$browseId:${params.orEmpty()}" else null
        if (chipKey != null) {
            val cached = synchronized(homeChipCacheLock) {
                homeChipCache[chipKey]?.takeIf { System.currentTimeMillis() - it.fetchedAtMs < 120_000L }?.page
            }
            if (cached != null) return@withContext cached
        }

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
        val personalized = if (isRootHome) {
            personalizeHomePage(parsed)
        } else {
            parsed
        }

        if (isRootHome) {
            saveCachedHomePage(personalized)
        } else if (chipKey != null && (personalized.sections.isNotEmpty() || personalized.speedDialSongs.isNotEmpty())) {
            synchronized(homeChipCacheLock) {
                while (homeChipCache.size >= 6) {
                    homeChipCache.remove(homeChipCache.keys.first())
                }
                homeChipCache[chipKey] = CachedChipPage(personalized, System.currentTimeMillis())
            }
        }
        personalized
    }

    /**
     * Metrolist's home order: speed dial, keep listening, quick picks, forgotten favourites,
     * YouTube Music's own shelves (similar to, new releases, charts...) and moods last.
     */
    private suspend fun personalizeHomePage(raw: HomePageData): HomePageData {
        val db = appContext?.let { runCatching { LibraryDatabase.get(it) }.getOrNull() }
        val history = runCatching { db?.getHistory() }.getOrNull().orEmpty()
        val recentlyLoved = runCatching { db?.getKeepListening() }.getOrNull().orEmpty()
        val forgotten = runCatching { db?.getForgottenFavorites() }.getOrNull().orEmpty()
        val favorites = runCatching { db?.getFavorites() }.getOrNull().orEmpty()

        val api = raw.sections
        fun find(vararg words: String) = api.firstOrNull { section ->
            section.songs.isNotEmpty() && words.any { section.title.contains(it, ignoreCase = true) }
        }
        val apiListenAgain = find("listen again", "keep listening")
        val apiQuickPicks = find("quick picks")
        val apiForgotten = find("forgotten")

        var quickPicks = apiQuickPicks?.songs.orEmpty()
        if (quickPicks.size < 4) {
            // No server picks (signed out): build them from the radio of the last song played.
            val seed = history.firstOrNull()?.videoId
            val related = if (seed.isNullOrBlank()) emptyList() else try {
                getRadioQueue(videoId = seed).songs.filter { it.videoId != seed }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emptyList()
            }
            quickPicks = (quickPicks + related + api.flatMap { it.songs }).distinctBy { it.videoId }
        }
        quickPicks = quickPicks.take(20)

        val keepListening = (apiListenAgain?.songs.orEmpty() + recentlyLoved).distinctBy { it.videoId }.take(20)
        val recentIds = history.take(10).mapTo(HashSet()) { it.videoId }
        val forgottenSongs = apiForgotten?.songs
            ?: (forgotten + favorites).distinctBy { it.videoId }.filter { it.videoId !in recentIds }.take(20)

        val speedDial = LinkedHashMap<String, SongItem>()
        fun dial(songs: List<SongItem>, limit: Int) {
            songs.asSequence().filter { it.videoId.isNotBlank() && it.videoId !in speedDial }
                .take(minOf(limit, 26 - speedDial.size).coerceAtLeast(0)).toList()
                .forEach { speedDial[it.videoId] = it }
        }
        dial(keepListening, 9)
        dial(quickPicks, 9)
        dial(favorites, 6)
        dial(api.flatMap { it.songs }, 26)

        val sections = mutableListOf<HomeSection>()
        if (keepListening.size >= 5) {
            sections += HomeSection(
                "Keep listening", keepListening, emptyList(), kind = "keep_listening",
                browseId = apiListenAgain?.browseId, params = apiListenAgain?.params
            )
        }
        val shown = sections.flatMapTo(HashSet()) { section -> section.songs.map { it.videoId } }
        val picks = quickPicks.filter { it.videoId !in shown }
        if (picks.isNotEmpty()) {
            sections += HomeSection(
                "Quick picks", picks, emptyList(), isSongList = true, isGrid = true, kind = "quick_picks"
            )
            picks.forEach { shown.add(it.videoId) }
        }
        val old = forgottenSongs.filter { it.videoId !in shown }
        if (old.isNotEmpty()) {
            sections += HomeSection("Forgotten favorites", old, emptyList(), kind = "forgotten")
            old.forEach { shown.add(it.videoId) }
        }
        val used = listOfNotNull(apiListenAgain, apiQuickPicks, apiForgotten)
        api.forEach { section ->
            if (section in used) return@forEach
            val songs = section.songs.filter { it.videoId !in shown }
            songs.forEach { shown.add(it.videoId) }
            if (songs.isNotEmpty() || section.cards.isNotEmpty()) sections += section.copy(songs = songs)
        }

        val (explore, community, discover, moods) = coroutineScope {
            val explore = async { optional { getBrowsePage("FEmusic_explore") }.orEmpty() }
            val community = async { optional { communityPlaylists(api, history + favorites) }.orEmpty() }
            val discover = async { optional { dailyDiscover(favorites + history) }.orEmpty() }
            val moods = async { optional { fetchMoods() }.orEmpty() }
            HomeExtras(explore.await(), community.await(), discover.await(), moods.await())
        }
        if (discover.isNotEmpty()) {
            val at = sections.indexOfFirst { it.kind == "quick_picks" } + 1
            sections.add(at, HomeSection("Daily discover", discover, emptyList(), isGrid = true))
        }
        val titles = sections.mapTo(HashSet()) { it.title.lowercase() }
        explore.filter { it.moods.isEmpty() && titles.add(it.title.lowercase()) }.forEach { sections += it }
        if (community.isNotEmpty() && sections.none { it.title.contains("community", ignoreCase = true) }) {
            sections += HomeSection("From the community", emptyList(), community)
        }
        if (moods.isNotEmpty()) {
            sections += HomeSection(
                "Moods & genres", emptyList(), emptyList(), moods = moods,
                browseId = "FEmusic_moods_and_genres"
            )
        }
        val cards = sections.filter { it.moods.isEmpty() }.flatMap { it.cards.take(3) }
            .distinctBy { it.browseId }.take(8)
        return raw.copy(speedDialSongs = speedDial.values.toList(), sections = sections, speedDialCards = cards)
    }

    private data class HomeExtras(
        val explore: List<HomeSection>,
        val community: List<BrowseCardItem>,
        val discover: List<SongItem>,
        val moods: List<HomeChip>
    )

    /** One optional shelf: it is left out rather than holding up or failing the whole feed. */
    private suspend fun <T> optional(block: suspend () -> T): T? = try {
        withTimeoutOrNull(9_000L) { block() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Home shelf failed: ${e.message}")
        null
    }

    private suspend fun communityPlaylists(api: List<HomeSection>, played: List<SongItem>): List<BrowseCardItem> {
        val served = api.filter { it.title.contains("community", ignoreCase = true) }.flatMap { it.cards }
        if (served.isNotEmpty()) return served
        // No such shelf from the server, so search playlists made around the most played artists.
        val artists = played.map { it.artist.substringBefore(',').trim() }.filter { it.isNotEmpty() }
            .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(3).map { it.key }
        return artists.flatMap { artist ->
            search(artist, SearchFilterType.PLAYLISTS)
                .filterIsInstance<SearchResultItem.Collection>().take(6).map { it.card }
        }.distinctBy { it.browseId }
    }

    /** New songs related to a few favourites; the pick of seeds changes once a day. */
    private suspend fun dailyDiscover(played: List<SongItem>): List<SongItem> = coroutineScope {
        val known = played.mapTo(HashSet()) { it.videoId }
        val day = System.currentTimeMillis() / 86_400_000L
        played.filter { it.videoId.isNotBlank() }.distinctBy { it.videoId }
            .shuffled(kotlin.random.Random(day)).take(4)
            .map { seed ->
                async {
                    optional { getRadioQueue(videoId = seed.videoId).songs }.orEmpty()
                        .filter { it.videoId !in known }.take(5)
                }
            }
            .flatMap { it.await() }
            .distinctBy { it.videoId }
    }

    /** A "see all" or mood page: every shelf and grid on it. */
    suspend fun getBrowsePage(browseId: String, params: String? = null): List<HomeSection> =
        withContext(Dispatchers.IO) {
            ensureVisitorDataIfNeeded()
            val response = innerTube.browse(
                YouTubeClient.WEB_REMIX,
                browseId = browseId,
                params = params,
                setLogin = AccountPrefs.isLoggedIn()
            )
            check(response.status.isSuccess()) { "Request failed (HTTP ${response.status.value})" }
            val text = response.bodyAsTextLimited(FEED_LIMIT_BYTES)
            val page = parseHomePage(NetworkClient.sharedJson.parseToJsonElement(text).jsonObject)
            val sections = page.sections.toMutableList()
            var next = page.continuation
            var pages = 0
            while (next != null && pages++ < 3) {
                val (more, token) = optional { getHomeContinuation(next!!) } ?: break
                sections += more
                next = token
            }
            sections
        }

    private suspend fun fetchMoods(): List<HomeChip> = try {
        val response = innerTube.browse(YouTubeClient.WEB_REMIX, browseId = "FEmusic_moods_and_genres")
        val text = response.bodyAsTextLimited(FEED_LIMIT_BYTES)
        parseMoods(NetworkClient.sharedJson.parseToJsonElement(text).jsonObject)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Moods fetch failed: ${e.message}")
        emptyList()
    }

    private fun parseMoods(root: JsonObject): List<HomeChip> =
        findAllObjects(root, "musicNavigationButtonRenderer").mapNotNull { button ->
            val title = button["buttonText"].runText() ?: return@mapNotNull null
            val endpoint = (button["clickCommand"] as? JsonObject)?.get("browseEndpoint") as? JsonObject
                ?: return@mapNotNull null
            val browseId = endpoint["browseId"].primitiveText() ?: return@mapNotNull null
            HomeChip(title, endpoint["params"].primitiveText(), browseId)
        }.distinctBy { it.browseId to it.params }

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
        sections.filter { it.songs.isNotEmpty() || it.cards.isNotEmpty() || it.moods.isNotEmpty() } to nextToken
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

    /** The large "Top result" card of an unfiltered search, or null when YouTube sends none. */
    suspend fun getTopResult(query: String): TopResult? = withContext(Dispatchers.IO) {
        ensureVisitorDataIfNeeded()
        val response = innerTube.search(
            YouTubeClient.WEB_REMIX,
            query = query,
            params = null,
            setLogin = AccountPrefs.isLoggedIn()
        )
        if (!response.status.isSuccess()) return@withContext null
        val root = response.bodyAsJsonObjectLimited(FEED_LIMIT_BYTES)
        val card = findFirstObject(root, "musicCardShelfRenderer") ?: return@withContext null
        val titleRun = ((card["title"] as? JsonObject)?.get("runs") as? JsonArray)
            ?.firstOrNull() as? JsonObject ?: return@withContext null
        val title = titleRun["text"].primitiveText()?.takeIf { it.isNotBlank() } ?: return@withContext null
        val subtitle = card["subtitle"].runText().orEmpty()
        val thumb = extractThumbnailUrl(card)
        val nav = (titleRun["navigationEndpoint"] as? JsonObject) ?: (card["onTap"] as? JsonObject)
            ?: return@withContext null
        val videoId = (nav["watchEndpoint"] as? JsonObject)?.get("videoId").primitiveText()
        val browse = nav["browseEndpoint"] as? JsonObject
        val browseId = browse?.get("browseId").primitiveText()
        val item = when {
            !videoId.isNullOrBlank() -> {
                val parts = subtitle.split("•").map { it.trim() }
                SearchResultItem.Song(
                    SongItem.fromVideoId(
                        videoId = videoId,
                        title = title,
                        artist = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: "YouTube Music",
                        thumbnailUrl = thumb ?: fallbackYoutubeThumb(videoId),
                        durationSec = parts.firstNotNullOfOrNull(::parseDurationSeconds) ?: 0L
                    )
                )
            }
            !browseId.isNullOrBlank() -> SearchResultItem.Collection(
                BrowseCardItem(
                    browseId = browseId,
                    title = title,
                    subtitle = subtitle,
                    thumbnailUrl = thumb,
                    isAlbum = browseId.startsWith("MPRE"),
                    isArtist = browseId.startsWith("UC")
                )
            )
            else -> return@withContext null
        }
        TopResult(item, subtitle)
    }

    /** Every track of an album or playlist, following continuation pages (used for downloads). */
    suspend fun getAllCollectionSongs(browseId: String, fallbackThumbnailUrl: String? = null): List<SongItem> =
        withContext(Dispatchers.IO) {
            val first = getCollectionSongs(browseId, fallbackThumbnailUrl)
            if (browseId.startsWith("RD")) return@withContext first
            val all = LinkedHashMap<String, SongItem>()
            first.forEach { all[it.videoId] = it }
            runCatching {
                val id = if (browseId.startsWith("PL") || browseId == "LM" || browseId.startsWith("OLAK")) {
                    "VL$browseId"
                } else browseId
                val response = innerTube.browse(
                    YouTubeClient.WEB_REMIX, browseId = id, setLogin = AccountPrefs.isLoggedIn()
                )
                val root = response.bodyAsJsonObjectLimited(FEED_LIMIT_BYTES)
                val shelf = findFirstObject(root, "musicPlaylistShelfRenderer") ?: return@runCatching
                var token = findFirstPrimitive(shelf, "token") ?: findFirstPrimitive(shelf, "continuation")
                var pages = 0
                while (token != null && pages++ < 40) {
                    val next = innerTube.browse(
                        YouTubeClient.WEB_REMIX, continuation = token, setLogin = AccountPrefs.isLoggedIn()
                    ).bodyAsJsonObjectLimited(FEED_LIMIT_BYTES)
                    // Only the continued rows: the rest of the response may carry related shelves.
                    val rows: JsonElement = findFirstObject(next, "musicPlaylistShelfContinuation")
                        ?: findFirstObject(next, "appendContinuationItemsAction")
                        ?: break
                    val before = all.size
                    extractAllSongs(rows as JsonObject).forEach { all.putIfAbsent(it.videoId, it) }
                    if (all.size == before) break
                    token = findFirstPrimitive(rows, "token") ?: findFirstPrimitive(rows, "continuation")
                }
            }
            all.values.toList()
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

    suspend fun getSongLinks(videoId: String): SongLinks = withContext(Dispatchers.IO) {
        ensureVisitorDataIfNeeded()
        val response = innerTube.next(client = YouTubeClient.WEB_REMIX, videoId = videoId)
        check(response.status.isSuccess()) { "Request failed (HTTP ${response.status.value})" }
        val root = response.bodyAsJsonObjectLimited(FEED_LIMIT_BYTES)
        val panel = findAllObjects(root, "playlistPanelVideoRenderer")
            .firstOrNull { it["videoId"].primitiveText() == videoId }
            ?: return@withContext SongLinks()
        var links = SongLinks()
        ((panel["longBylineText"] as? JsonObject)?.get("runs") as? JsonArray)?.forEach { element ->
            val run = element as? JsonObject ?: return@forEach
            val id = ((run["navigationEndpoint"] as? JsonObject)?.get("browseEndpoint") as? JsonObject)
                ?.get("browseId").primitiveText() ?: return@forEach
            val name = run["text"].primitiveText().orEmpty()
            if (id.startsWith("MPRE")) {
                links = links.copy(albumId = id, albumName = name)
            } else if (links.artistId == null) {
                links = links.copy(artistId = id, artistName = name)
            }
        }
        links
    }

    suspend fun getArtist(browseId: String): ArtistPage = withContext(Dispatchers.IO) {
        ensureVisitorDataIfNeeded()
        val response = innerTube.browse(
            YouTubeClient.WEB_REMIX, browseId = browseId, setLogin = AccountPrefs.isLoggedIn()
        )
        check(response.status.isSuccess()) { "Artist request failed (HTTP ${response.status.value})" }
        val text = response.bodyAsTextLimited(FEED_LIMIT_BYTES)
        val root = NetworkClient.sharedJson.parseToJsonElement(text).jsonObject
        val header = findFirstObject(root, "musicImmersiveHeaderRenderer")
            ?: findFirstObject(root, "musicVisualHeaderRenderer")
            ?: error("Artist not found")
        val subscribe = findFirstObject(header, "subscribeButtonRenderer")
        fun playlistOf(button: String): String? {
            val renderer = (header[button] as? JsonObject) ?: return null
            return findFirstObject(renderer, "watchPlaylistEndpoint")?.get("playlistId").primitiveText()
                ?: findFirstObject(renderer, "watchEndpoint")?.get("playlistId").primitiveText()
        }
        ArtistPage(
            name = header["title"].runText().orEmpty(),
            imageUrl = extractThumbnailUrl(header),
            subscribers = (subscribe?.get("longSubscriberCountText") ?: subscribe?.get("subscriberCountText"))
                .runText().orEmpty(),
            monthlyListeners = header["monthlyListenerCount"].runText().orEmpty(),
            about = header["description"].runText()
                ?: findFirstObject(root, "musicDescriptionShelfRenderer")?.get("description").runText().orEmpty(),
            channelId = subscribe?.get("channelId").primitiveText() ?: browseId,
            subscribed = subscribe?.get("subscribed").primitiveText() == "true",
            playPlaylistId = playlistOf("playButton"),
            radioPlaylistId = playlistOf("startRadioButton"),
            sections = parseHomePage(root).sections
        )
    }

    suspend fun setSubscribed(channelId: String, subscribed: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (!AccountPrefs.isLoggedIn() || !innerTube.hasSapCookieAuth()) return@withContext false
        runCatching {
            val response = if (subscribed) {
                innerTube.subscribeChannel(YouTubeClient.WEB_REMIX, channelId)
            } else {
                innerTube.unsubscribeChannel(YouTubeClient.WEB_REMIX, channelId)
            }
            response.status.isSuccess()
        }.getOrDefault(false)
    }

    suspend fun syncDislikeToYouTube(videoId: String, disliked: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (!AccountPrefs.isLoggedIn() || !innerTube.hasSapCookieAuth()) return@withContext false
        runCatching {
            val session = innerTube.sessionSnapshot()
            val response = if (disliked) {
                innerTube.dislikeVideo(YouTubeClient.WEB_REMIX, videoId, session)
            } else {
                innerTube.unlikeVideo(YouTubeClient.WEB_REMIX, videoId, session)
            }
            response.status.isSuccess()
        }.getOrDefault(false)
    }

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
            songs = songs.distinctBy { it.videoId }.filterNot { BlockedStore.isBlocked(it.videoId, it.artist) },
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

    /** Subtitles of the video, used as line-synced lyrics. */
    suspend fun getCaptionLyrics(videoId: String): LyricsResult? = withContext(Dispatchers.IO) {
        val lines = innerTube.transcriptCues(YouTubeClient.WEB, videoId).mapNotNull { cue ->
            val text = cue.text.replace('\n', ' ').trim().trim('♪').trim()
            if (text.isEmpty() || (text.startsWith("[") && text.endsWith("]"))) null
            else LyricLine(text, cue.startMs, cue.startMs + cue.durationMs)
        }
        if (lines.isEmpty()) null else LyricsResult(lines, true, "YouTube captions")
    }

    suspend fun getLyrics(videoId: String): LyricsResult? = withContext(Dispatchers.IO) {
        if (videoId.isBlank()) return@withContext null
        synchronized(lyricsCacheLock) {
            lyricsCache[videoId]?.let { return@withContext it }
        }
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

            val resolved: LyricsResult? = if (androidJson != null) {
                val timed = extractTimedLyrics(androidJson)
                if (timed.isNotEmpty() && timed.any { it.startMs > 0L || it.endMs > 0L }) {
                    LyricsResult(lines = timed, isSynced = true)
                } else {
                    val plainFromAndroid = extractPlainLyricsText(androidJson)
                    plainFromAndroid?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() }
                        ?.takeIf { it.isNotEmpty() }
                        ?.map { LyricLine(it) }
                        ?.let { LyricsResult(lines = it, isSynced = false) }
                }
            } else {
                null
            } ?: run {
                val webJson = innerTube.browse(YouTubeClient.WEB_REMIX, browseId = lyricsBrowseId)
                    .bodyAsJsonObjectLimited(LYRICS_LIMIT_BYTES)
                val plain = extractPlainLyricsText(webJson) ?: return@withContext null
                val lines = plain.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { LyricLine(it) }
                if (lines.isEmpty()) null else LyricsResult(lines = lines, isSynced = false)
            }

            if (resolved != null) {
                synchronized(lyricsCacheLock) {
                    while (lyricsCache.size >= 24) {
                        lyricsCache.remove(lyricsCache.keys.first())
                    }
                    lyricsCache[videoId] = resolved
                }
            }
            resolved
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Lyrics fetch failed: ${e::class.simpleName}: ${e.message}")
            null
        }
    }

    // ---- Instant Song <-> Music Video Counterpart Resolution & Pre-Warming ----

    fun peekCachedVideoCounterpart(songVideoId: String): VideoCounterpart? =
        synchronized(videoCounterpartLock) { videoCounterpartCache[songVideoId]?.counterpart }

    /**
     * Proactively resolves and caches BOTH the song's true Music Video counterpart ID and its
     * playable video stream URL at [quality] (defaulting to 360p) without downloading video media
     * bytes, so tapping the Player's Video switch starts playback instantaneously.
     */
    suspend fun prewarmVideo(
        song: SongItem,
        quality: VideoQuality = AccountPrefs.videoQuality,
    ): Pair<VideoCounterpart, ResolvedVideoStream>? = withContext(Dispatchers.IO) {
        if (song.videoId.isBlank()) return@withContext null
        try {
            val counterpart = resolveVideoCounterpart(song) ?: return@withContext null
            val stream = streamResolver.resolveVideo(counterpart.videoId, quality)
            val enriched = if (counterpart.durationSec <= 0L && (stream.durationSeconds ?: 0L) > 0L) {
                counterpart.copy(durationSec = stream.durationSeconds ?: 0L)
            } else {
                counterpart
            }
            enriched to stream
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "Video prewarm skipped for ${song.videoId}: ${e.message}")
            null
        }
    }

    /**
     * Captures the playable Music Video corresponding to [song]:
     * 1. Official YouTube Music `/next` `playlistPanelVideoWrapperRenderer.counterpart` (OMV/UGC)
     *    or `primaryRenderer` when the item itself is already an OMV/UGC video.
     * 2. YouTube Music `WEB_REMIX` Videos search (`setLogin = false` so search history stays clean).
     * 3. Standard YouTube `WEB` Videos search (`EgIQAQ==`) for regional/indie videos not linked in YTM.
     * 4. Direct player metadata check (`!isStaticArtTrack`) if the track is a genuine video upload.
     */
    suspend fun resolveVideoCounterpart(song: SongItem): VideoCounterpart? = withContext(Dispatchers.IO) {
        val songId = song.videoId.trim()
        if (songId.isBlank()) return@withContext null

        val nowMs = System.currentTimeMillis()
        synchronized(videoCounterpartLock) {
            videoCounterpartCache[songId]?.let { cached ->
                val ttl = if (cached.counterpart != null) 6 * 3_600_000L else 120_000L
                if (nowMs - cached.fetchedAtMs < ttl) {
                    return@withContext cached.counterpart
                }
                videoCounterpartCache.remove(songId)
            }
        }

        inFlightCounterparts[songId]?.takeIf { it.isActive }?.let { active ->
            runCatching { return@withContext active.await() }
        }

        coroutineScope {
            val deferred = async { resolveVideoCounterpartUncached(song) }
            inFlightCounterparts[songId] = deferred
            try {
                val result = deferred.await()
                synchronized(videoCounterpartLock) {
                    while (videoCounterpartCache.size >= 120) {
                        videoCounterpartCache.remove(videoCounterpartCache.keys.first())
                    }
                    videoCounterpartCache[songId] = CachedCounterpart(result, System.currentTimeMillis())
                }
                result
            } finally {
                inFlightCounterparts.remove(songId, deferred)
            }
        }
    }

    private data class VideoCandidate(
        val videoId: String,
        val title: String,
        val artist: String,
        val durationSec: Long,
        val videoType: String?,
        val thumbnailUrl: String?,
    )

    private suspend fun resolveVideoCounterpartUncached(song: SongItem): VideoCounterpart? {
        // NOTE: Never call ensureVisitorDataIfNeeded() / replaceSession() here — mutating InnerTube
        // session generation mid-playback cancels active InnerTubeExtractor stream resolutions!
        val songId = song.videoId.trim()
        var primaryVideoType: String? = null

        // Stage 1: Check YouTube Music /next for official linked counterpart or native OMV/UGC status
        runCatching {
            val nextResp = innerTube.next(YouTubeClient.WEB_REMIX, videoId = songId)
            if (nextResp.status.isSuccess()) {
                val nextJson = nextResp.bodyAsJsonObjectLimited(FEED_LIMIT_BYTES)
                for (wrapper in findAllObjects(nextJson, "playlistPanelVideoWrapperRenderer")) {
                    val primaryPanel = (wrapper["primaryRenderer"] as? JsonObject)
                        ?.get("playlistPanelVideoRenderer") as? JsonObject
                    val primaryId = primaryPanel?.get("videoId").primitiveText()
                    if (primaryId != null && primaryId != songId) continue
                    if (primaryPanel != null && primaryVideoType == null) {
                        primaryVideoType = findFirstPrimitive(primaryPanel, "musicVideoType")
                    }

                    val counterparts = wrapper["counterpart"] as? JsonArray ?: continue
                    var bestCp: VideoCounterpart? = null
                    for (entry in counterparts) {
                        val cpPanel = ((entry as? JsonObject)?.get("counterpartRenderer") as? JsonObject)
                            ?.get("playlistPanelVideoRenderer") as? JsonObject ?: continue
                        val cpId = cpPanel["videoId"].primitiveText()?.takeIf { it.isNotBlank() && it != songId }
                            ?: continue
                        val cpType = findFirstPrimitive(cpPanel, "musicVideoType")
                        val cpTitle = cpPanel["title"].runText()?.ifBlank { song.title } ?: song.title
                        val cpDur = parseDurationSeconds(cpPanel["lengthText"].runText().orEmpty()) ?: song.durationSec
                        val candidate = VideoCounterpart(
                            songVideoId = songId,
                            videoId = cpId,
                            title = cpTitle,
                            durationSec = cpDur,
                            thumbnailUrl = extractThumbnailUrl(cpPanel) ?: fallbackYoutubeThumb(cpId),
                            isSameTrack = false
                        )
                        if (cpType == "MUSIC_VIDEO_TYPE_OMV") return candidate
                        if (bestCp == null || cpType == "MUSIC_VIDEO_TYPE_UGC") bestCp = candidate
                    }
                    if (bestCp != null) return bestCp
                }

                // If no wrapper counterpart, inspect the primary item's own musicVideoType
                if (primaryVideoType == null) {
                    for (panel in findAllObjects(nextJson, "playlistPanelVideoRenderer")) {
                        if (panel["videoId"].primitiveText() == songId) {
                            primaryVideoType = findFirstPrimitive(panel, "musicVideoType")
                            break
                        }
                    }
                }
                if (primaryVideoType == "MUSIC_VIDEO_TYPE_OMV" || primaryVideoType == "MUSIC_VIDEO_TYPE_UGC") {
                    return VideoCounterpart(
                        songVideoId = songId,
                        videoId = songId,
                        title = song.title,
                        durationSec = song.durationSec,
                        thumbnailUrl = fallbackYoutubeThumb(songId),
                        isSameTrack = true
                    )
                }
            }
        }

        val cleanTitle = cleanTitleForSearch(song.title)
        val primaryArtist = extractPrimaryArtist(song.artist)
        val baseQuery = listOf(primaryArtist, cleanTitle).filter { it.isNotBlank() }.joinToString(" ").trim()

        // Stage 2: YouTube Music Videos search (setLogin = false preserves user search history)
        if (baseQuery.isNotBlank()) {
            val ytmMatch = runCatching {
                val resp = innerTube.search(
                    YouTubeClient.WEB_REMIX,
                    query = baseQuery,
                    params = SearchFilterType.VIDEOS.params,
                    setLogin = false
                )
                if (!resp.status.isSuccess()) null
                else {
                    val root = NetworkClient.sharedJson.parseToJsonElement(resp.bodyAsTextLimited(FEED_LIMIT_BYTES)).jsonObject
                    val candidates = extractYtmVideoCandidates(root)
                    pickBestVideoCandidate(song, candidates, excludeSongId = primaryVideoType == "MUSIC_VIDEO_TYPE_ATV")
                }
            }.getOrNull()
            if (ytmMatch != null) return ytmMatch

            // Stage 3: Standard YouTube WEB Videos search (catches regional/indie videos outside YTM catalog)
            val webMatch = runCatching {
                val resp = innerTube.search(
                    YouTubeClient.WEB,
                    query = "$baseQuery official video",
                    params = "EgIQAQ%3D%3D",
                    setLogin = false
                )
                if (!resp.status.isSuccess()) null
                else {
                    val root = NetworkClient.sharedJson.parseToJsonElement(resp.bodyAsTextLimited(FEED_LIMIT_BYTES)).jsonObject
                    val candidates = extractWebVideoCandidates(root)
                    pickBestVideoCandidate(song, candidates, excludeSongId = true)
                }
            }.getOrNull()
            if (webMatch != null) return webMatch
        }

        // Stage 4: Check if songId itself is a real non-Topic video rather than a static Art Track
        if (primaryVideoType != "MUSIC_VIDEO_TYPE_ATV") {
            val selfPlayable = runCatching {
                val resp = innerTube.player(YouTubeClient.IOS_PRODUCER, songId)
                    .bodyAsTextLimited(2 * 1024 * 1024)
                val details = NetworkClient.sharedJson.parseToJsonElement(resp).jsonObject["videoDetails"] as? JsonObject
                if (details != null && !isStaticArtTrackDetails(details)) {
                    val dur = details["lengthSeconds"].primitiveText()?.toLongOrNull() ?: song.durationSec
                    VideoCounterpart(
                        songVideoId = songId,
                        videoId = songId,
                        title = song.title,
                        durationSec = dur,
                        thumbnailUrl = fallbackYoutubeThumb(songId),
                        isSameTrack = true
                    )
                } else null
            }.getOrNull()
            if (selfPlayable != null) return selfPlayable
        }

        return null
    }

    private fun isStaticArtTrackDetails(videoDetails: JsonObject): Boolean {
        val author = videoDetails["author"].primitiveText().orEmpty().trim()
        val desc = videoDetails["shortDescription"].primitiveText().orEmpty().trim()
        if (author.endsWith(" - Topic", ignoreCase = true)) return true
        if (desc.contains("Auto-generated by YouTube", ignoreCase = true)) return true
        if (desc.startsWith("Provided to YouTube by", ignoreCase = true)) return true
        return false
    }

    private fun extractYtmVideoCandidates(root: JsonObject): List<VideoCandidate> {
        return findAllObjects(root, "musicResponsiveListItemRenderer").mapNotNull { renderer ->
            val vid = findFirstPrimitive(renderer, "videoId")?.takeIf { it.length == 11 } ?: return@mapNotNull null
            val vType = findFirstPrimitive(renderer, "musicVideoType")
            if (vType == "MUSIC_VIDEO_TYPE_ATV") return@mapNotNull null

            val flexCols = renderer["flexColumns"] as? JsonArray ?: return@mapNotNull null
            val col0 = (flexCols.getOrNull(0) as? JsonObject)
                ?.get("musicResponsiveListItemFlexColumnRenderer")?.let { it as? JsonObject }
                ?.get("text")
            val title = col0.runText()?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null

            val col1Runs = ((flexCols.getOrNull(1) as? JsonObject)
                ?.get("musicResponsiveListItemFlexColumnRenderer")?.let { it as? JsonObject }
                ?.get("text") as? JsonObject)?.get("runs") as? JsonArray
            var durSec = 0L
            val artistParts = mutableListOf<String>()
            col1Runs?.forEach { runEl ->
                val txt = (runEl as? JsonObject)?.get("text").primitiveText()?.trim().orEmpty()
                if (txt.isEmpty() || txt == "•" || txt == "·") return@forEach
                val parsedDur = parseDurationSeconds(txt)
                if (parsedDur != null) {
                    durSec = parsedDur
                } else if (!txt.endsWith("views", ignoreCase = true) && !txt.endsWith("plays", ignoreCase = true)) {
                    artistParts.add(txt)
                }
            }
            VideoCandidate(
                videoId = vid,
                title = title,
                artist = artistParts.joinToString(" "),
                durationSec = durSec,
                videoType = vType,
                thumbnailUrl = extractThumbnailUrl(renderer) ?: fallbackYoutubeThumb(vid)
            )
        }.distinctBy { it.videoId }
    }

    private fun extractWebVideoCandidates(root: JsonObject): List<VideoCandidate> {
        return findAllObjects(root, "videoRenderer").mapNotNull { vr ->
            val vid = vr["videoId"].primitiveText()?.takeIf { it.length == 11 } ?: return@mapNotNull null
            val title = vr["title"].runText()?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val channel = (vr["ownerText"].runText() ?: vr["longBylineText"].runText() ?: vr["shortBylineText"].runText())
                .orEmpty().trim()
            if (channel.endsWith(" - Topic", ignoreCase = true)) return@mapNotNull null
            val dur = parseDurationSeconds(vr["lengthText"].runText().orEmpty()) ?: 0L
            VideoCandidate(
                videoId = vid,
                title = title,
                artist = channel,
                durationSec = dur,
                videoType = "WEB_VIDEO",
                thumbnailUrl = fallbackYoutubeThumb(vid)
            )
        }.distinctBy { it.videoId }
    }

    private fun pickBestVideoCandidate(
        song: SongItem,
        candidates: List<VideoCandidate>,
        excludeSongId: Boolean,
    ): VideoCounterpart? {
        if (candidates.isEmpty()) return null
        val songNormTitle = normalizeMatchText(cleanTitleForSearch(song.title))
        val songFullNorm = normalizeMatchText(song.title)
        val songTokens = songNormTitle.split(" ").filter { it.length >= 2 }.ifEmpty {
            songFullNorm.split(" ").filter { it.isNotBlank() }
        }
        val artistNorm = normalizeMatchText(extractPrimaryArtist(song.artist))
        val artistTokens = artistNorm.split(" ").filter { it.length >= 2 }

        val mismatchVariants = listOf(
            "karaoke", "instrumental", "cover", "nightcore", "slowed", "sped up",
            "8d", "reaction", "teaser", "trailer", "behind the scenes", "making of",
            "ringtone", "whatsapp status"
        )

        var bestCandidate: VideoCandidate? = null
        var bestScore = Int.MIN_VALUE

        for (cand in candidates.take(18)) {
            if (excludeSongId && cand.videoId == song.videoId) continue

            // Reject Shorts & full-album marathons
            if (song.durationSec > 85L && cand.durationSec in 1L..65L) continue
            if (song.durationSec in 60L..480L && cand.durationSec > maxOf(song.durationSec * 2 + 120L, 780L)) continue

            val candTitleNorm = normalizeMatchText(cand.title)
            val candArtistNorm = normalizeMatchText(cand.artist)
            val combinedNorm = "$candTitleNorm $candArtistNorm"

            // Reject mismatched alternate versions (e.g. karaoke/cover/slowed when song is original)
            if (mismatchVariants.any { v -> wordContains(candTitleNorm, v) && !wordContains(songFullNorm, v) }) {
                continue
            }
            // Reject static official audio uploads when searching for a real video
            if ((candTitleNorm.contains("official audio") || candTitleNorm.contains("audio only")) &&
                !candTitleNorm.contains("video")
            ) {
                continue
            }

            val matchedTitleTokens = if (songTokens.isEmpty()) 1 else songTokens.count { tok -> combinedNorm.contains(tok) }
            val titleCoverage = if (songTokens.isEmpty()) 1f else matchedTitleTokens.toFloat() / songTokens.size.toFloat()
            val exactTitleContained = songNormTitle.isNotBlank() && candTitleNorm.contains(songNormTitle)
            if (!exactTitleContained && titleCoverage < 0.6f) continue

            var score = 0
            if (exactTitleContained) score += 50 else score += (titleCoverage * 36f).toInt()

            val artistMatched = artistNorm.isNotBlank() && (
                combinedNorm.contains(artistNorm) ||
                    (artistTokens.isNotEmpty() && artistTokens.count { combinedNorm.contains(it) } * 2 >= artistTokens.size)
                )
            if (artistMatched) score += 38

            when (cand.videoType) {
                "MUSIC_VIDEO_TYPE_OMV" -> score += 45
                "MUSIC_VIDEO_TYPE_UGC" -> score += 20
                "WEB_VIDEO" -> score += 18
            }

            if (candTitleNorm.contains("official music video") || candTitleNorm.contains("official video")) {
                score += 28
            } else if (candTitleNorm.contains("music video")) {
                score += 18
            }
            if ((wordContains(candTitleNorm, "lyric") || wordContains(candTitleNorm, "lyrics") ||
                    wordContains(candTitleNorm, "visualizer")) && !wordContains(songFullNorm, "lyric")
            ) {
                score -= 16
            }

            if (song.durationSec > 0L && cand.durationSec > 0L) {
                val diff = kotlin.math.abs(cand.durationSec - song.durationSec)
                when {
                    diff <= 15L -> score += 22
                    diff <= 45L -> score += 14
                    diff <= 90L -> score += 6
                }
            }

            if (score > bestScore) {
                bestScore = score
                bestCandidate = cand
            }
        }

        val winner = bestCandidate?.takeIf { bestScore >= 52 } ?: return null
        return VideoCounterpart(
            songVideoId = song.videoId,
            videoId = winner.videoId,
            title = winner.title,
            durationSec = if (winner.durationSec > 0L) winner.durationSec else song.durationSec,
            thumbnailUrl = winner.thumbnailUrl ?: fallbackYoutubeThumb(winner.videoId),
            isSameTrack = winner.videoId == song.videoId
        )
    }

    private val NON_WORD_UNICODE = Regex("""[^\p{L}\p{M}\p{N}]+""")
    private val PAREN_AUDIO_NOISE = Regex("""[\(\[\{][^)\]\}]*(official\s*audio|audio|remaster|from\s+["'][^"']+["'])[^)\]\}]*[\)\]\}]""", RegexOption.IGNORE_CASE)

    private fun cleanTitleForSearch(rawTitle: String): String =
        rawTitle.replace(PAREN_AUDIO_NOISE, " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .ifBlank { rawTitle.trim() }

    private fun extractPrimaryArtist(rawArtist: String): String {
        val first = rawArtist
            .substringBefore("•")
            .substringBefore("·")
            .substringBefore(",")
            .substringBefore("&")
            .substringBefore(" feat")
            .substringBefore(" ft.")
            .removeSuffix(" - Topic")
            .removeSuffix(" - topic")
            .trim()
        return if (first.equals("YouTube Music", ignoreCase = true) || first.equals("Unknown", ignoreCase = true)) {
            ""
        } else {
            first
        }
    }

    private fun normalizeMatchText(raw: String): String =
        raw.lowercase(Locale.ROOT)
            .replace(NON_WORD_UNICODE, " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun wordContains(normalizedHaystack: String, needle: String): Boolean =
        " $normalizedHaystack ".contains(" ${normalizeMatchText(needle)} ")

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

        return HomePageData(
            chips = chips.distinctBy { it.title },
            speedDialSongs = emptyList(),
            sections = sections.filter { it.songs.isNotEmpty() || it.cards.isNotEmpty() || it.moods.isNotEmpty() },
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
        val grid = obj["gridRenderer"] as? JsonObject
        if (grid != null) {
            val cards = mutableListOf<BrowseCardItem>()
            val songs = mutableListOf<SongItem>()
            (grid["items"] as? JsonArray)?.forEach { item ->
                val twoRow = (item as? JsonObject)?.get("musicTwoRowItemRenderer") as? JsonObject ?: return@forEach
                parseTwoRowSong(twoRow)?.let(songs::add)
                    ?: parseTwoRowCard(twoRow, includeArtists = true)?.let(cards::add)
            }
            val title = ((grid["header"] as? JsonObject)?.get("gridHeaderRenderer") as? JsonObject)
                ?.get("title").runText().orEmpty()
            return HomeSection(title, songs, cards, moods = parseMoods(grid))
        }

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
            val titleRun = ((headerObj?.get("title") as? JsonObject)?.get("runs") as? JsonArray)
                ?.firstOrNull() as? JsonObject
            val more = (headerObj?.get("moreContentButton") as? JsonObject)?.get("buttonRenderer") as? JsonObject
            val endpoint = (titleRun?.get("navigationEndpoint") as? JsonObject)?.get("browseEndpoint") as? JsonObject
                ?: (more?.get("navigationEndpoint") as? JsonObject)?.get("browseEndpoint") as? JsonObject
            val browseId = endpoint?.get("browseId").primitiveText()
            val isList = (carousel["contents"] as? JsonArray)?.any {
                (it as? JsonObject)?.containsKey("musicResponsiveListItemRenderer") == true
            } == true
            return HomeSection(
                title = title,
                songs = songs.distinctBy { it.videoId },
                cards = cards.distinctBy { it.browseId },
                isSongList = isSongList,
                label = headerObj?.get("strapline").runText(),
                headerThumbnail = headerObj?.let(::extractThumbnailUrl),
                headerIsArtist = browseId?.startsWith("UC") == true,
                browseId = browseId,
                params = endpoint?.get("params").primitiveText(),
                isGrid = isList && cards.isEmpty()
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
            val more = (shelf["bottomEndpoint"] as? JsonObject)?.get("browseEndpoint") as? JsonObject
            return HomeSection(
                title = title,
                songs = songs.distinctBy { it.videoId },
                cards = cards.distinctBy { it.browseId },
                isSongList = songs.isNotEmpty(),
                browseId = more?.get("browseId").primitiveText(),
                params = more?.get("params").primitiveText()
            )
        }

        return null
    }

    private fun parseSearchResults(root: JsonObject, filter: SearchFilterType): List<SearchResultItem> {
        val results = mutableListOf<SearchResultItem>()
        val renderers = findAllObjects(root, "musicResponsiveListItemRenderer")
        for (renderer in renderers) {
            if (filter == SearchFilterType.ARTISTS) {
                parseListCard(renderer, includeArtists = true)?.takeIf { it.isArtist }
                    ?.let { results.add(SearchResultItem.Collection(it)) }
            } else if (filter == SearchFilterType.ALBUMS || filter == SearchFilterType.PLAYLISTS ||
                filter == SearchFilterType.COMMUNITY_PLAYLISTS
            ) {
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
