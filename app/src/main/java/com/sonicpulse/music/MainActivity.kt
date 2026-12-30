package com.sonicpulse.music

import kotlinx.coroutines.coroutineScope
import com.sonicpulse.music.ui.CollectionDownload
import com.sonicpulse.music.ui.AppTint
import com.sonicpulse.music.ui.SearchRow
import com.sonicpulse.music.ui.SearchActions
import com.sonicpulse.music.ui.MetroSearchAdapter
import com.sonicpulse.music.data.TopResult
import com.sonicpulse.music.data.RecentItems
import android.Manifest
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.animation.doOnEnd
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import coil.load
import coil.transform.CircleCropTransformation
import coil.transform.RoundedCornersTransformation
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.common.util.concurrent.ListenableFuture
import com.metrolist.innertubex.extraction.AudioQuality
import com.sonicpulse.music.data.AccountPrefs
import com.sonicpulse.music.data.AuthManager
import com.sonicpulse.music.data.BrowseCardItem
import com.sonicpulse.music.data.HomeChip
import com.sonicpulse.music.data.HomePageData
import com.sonicpulse.music.data.HomeSection
import com.sonicpulse.music.data.LibraryDatabase
import com.sonicpulse.music.data.RemoteSearchEntry
import com.sonicpulse.music.data.SearchFilterType
import com.sonicpulse.music.data.SearchResultItem
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.data.SonicPulseEngine
import com.sonicpulse.music.player.DirectAudioCache
import com.sonicpulse.music.player.SoundState
import com.sonicpulse.music.player.PlaybackService
import com.sonicpulse.music.ui.AppDialogs
import com.sonicpulse.music.ui.startMarqueeOnOverflow
import com.sonicpulse.music.ui.ChipAdapter
import com.sonicpulse.music.ui.HomeActions
import com.sonicpulse.music.ui.RowAction
import com.sonicpulse.music.ui.RowMenu
import com.sonicpulse.music.ui.HomeFeedAdapter
import com.sonicpulse.music.data.HomePrefs
import com.sonicpulse.music.ui.HomeNowPlaying
import com.sonicpulse.music.ui.HomePages
import com.sonicpulse.music.ui.ArtistActivity
import com.sonicpulse.music.ui.RecognitionActivity
import com.sonicpulse.music.ui.LibraryAdapter
import com.sonicpulse.music.ui.LibraryItem
import com.sonicpulse.music.ui.LoginActivity
import com.sonicpulse.music.ui.NowPlayingActivity
import com.sonicpulse.music.ui.SearchSuggestionAdapter
import com.sonicpulse.music.ui.SearchSuggestionRow
import com.sonicpulse.music.ui.SettingsActivity
import com.sonicpulse.music.ui.SmartLibraryId
import com.sonicpulse.music.ui.SongAdapter
import com.sonicpulse.music.ui.SoundTabView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private enum class MainTab { HOME, EFFECTS, LIBRARY, SEARCH }
    private enum class LibraryFilter(val label: String) {
        ALL("All"),
        PLAYLISTS("Playlists"),
        TRACKS("Tracks"),
        ARTISTS("Artists"),
        ALBUMS("Albums")
    }

    private enum class SortMode(val key: String, val label: String) {
        DATE_ADDED("date_added", "Date added"),
        NAME("name", "Name"),
        RECENT("recent", "Recently played");

        companion object {
            fun fromKey(key: String): SortMode = entries.firstOrNull { it.key == key } ?: DATE_ADDED
        }
    }

    private var tintedUrl: String? = null
    private var tintAnimator: android.animation.ValueAnimator? = null

    private fun tintFrom(drawable: android.graphics.drawable.Drawable, url: String?) {
        if (url == tintedUrl) return
        val bitmap = (drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap ?: return
        tintedUrl = url
        androidx.palette.graphics.Palette.from(bitmap).maximumColorCount(12).generate { palette ->
            val before = AppTint.scheme
            if (tintedUrl == url && palette != null && AppTint.update(palette)) animateTint(before)
        }
    }

    /** Cross-fades the bars from the old colours, then repaints the search lists once. */
    private fun animateTint(from: AppTint.Scheme) {
        val to = AppTint.scheme
        tintAnimator?.cancel()
        tintAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 350
            addUpdateListener { paintTint(from, to, it.animatedValue as Float) }
            start()
        }
        searchFilterAdapter.notifyDataSetChanged()
        metroSearchAdapter.notifyDataSetChanged()
        metroIdleAdapter.notifyDataSetChanged()
        searchSuggestionAdapter.notifyDataSetChanged()
        rvHomeFeed.findViewWithTag<View>("dice")?.invalidate()
        if (currentTab == MainTab.EFFECTS) ensureSoundTab().refresh()
        renderNavSelection()
    }

    private fun paintTint(from: AppTint.Scheme, to: AppTint.Scheme, fraction: Float) {
        fun mix(pick: (AppTint.Scheme) -> Int) =
            androidx.core.graphics.ColorUtils.blendARGB(pick(from), pick(to), fraction)
        fun list(pick: (AppTint.Scheme) -> Int) = ColorStateList.valueOf(mix(pick))

        val background = mix { it.background }
        searchContainer.setBackgroundColor(background)
        if (currentTab == MainTab.SEARCH || currentTab == MainTab.EFFECTS) mainRoot.setBackgroundColor(background)
        navBar.setBackgroundColor(mix { it.bar })

        (etSearch.parent as View).backgroundTintList = list { it.card }
        etSearch.setTextColor(mix { it.text })
        etSearch.setHintTextColor(mix { it.muted })
        btnSearchLead.imageTintList = list { it.text }
        btnSearchMic.imageTintList = list { it.muted }
        btnClearSearch.imageTintList = list { it.muted }

        miniPlayer.backgroundTintList = list { it.strong }
        miniDock.backgroundTintList = list { it.strong }
        tvMiniTitle.setTextColor(mix { it.onAccent })
        tvDockTitle.setTextColor(mix { it.onAccent })
        tvMiniArtist.setTextColor(mix { it.onAccent })
        tvDockArtist.setTextColor(mix { it.onAccent })
        listOf(btnMiniPrev, btnMiniNext, btnDockSearch).forEach {
            it.backgroundTintList = list { s -> s.onAccent }
            it.imageTintList = list { s -> s.text }
        }
        flDockTab.backgroundTintList = list { it.onAccent }
        ivDockTab.imageTintList = list { it.text }
        btnDockNext.imageTintList = list { it.onAccent }
        listOf(btnMiniPlayPause, btnDockPlayPause).forEach {
            it.backgroundTintList = list { s -> s.strongLight }
            it.imageTintList = list { s -> s.onAccent }
        }
        btnRecognize.backgroundTintList = list { it.strong }
        btnRecognize.setColorFilter(mix { it.onAccent })
    }

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null
    private lateinit var libraryDb: LibraryDatabase

    private lateinit var mainRoot: LinearLayout
    private lateinit var progressBar: ProgressBar

    // Floating glass dock: tab pill + expanded mini player + compact (docked) player
    private lateinit var bottomDock: FrameLayout
    private lateinit var navBar: LinearLayout
    private lateinit var miniDock: LinearLayout
    private var dockCollapsed = false
    private data class NavTab(
        val root: LinearLayout,
        val iconBox: FrameLayout,
        val icon: ImageView,
        val label: TextView
    )
    private lateinit var navTabs: Map<MainTab, NavTab>
    private lateinit var effectContainer: FrameLayout
    private var soundTab: SoundTabView? = null

    // Home views
    private lateinit var homeContainer: LinearLayout
    private lateinit var btnHomeSettings: ImageButton
    private lateinit var btnHomeHistory: ImageButton
    private lateinit var btnHomeAccount: ImageView
    private lateinit var rvHomeChips: RecyclerView
    private lateinit var tvHomeStatus: TextView
    private lateinit var swipeRefreshHome: SwipeRefreshLayout
    private lateinit var rvHomeFeed: RecyclerView

    // Search views
    private lateinit var searchContainer: LinearLayout
    private lateinit var etSearch: EditText
    private lateinit var btnClearSearch: ImageButton
    private lateinit var rvSearchFilters: RecyclerView
    private lateinit var recentSearchesContainer: LinearLayout
    private lateinit var recentHeaderRow: LinearLayout
    private lateinit var rvRecentSearches: RecyclerView
    private lateinit var tvSearchStatus: TextView
    private lateinit var rvSearchResults: RecyclerView

    // Library views
    private lateinit var libraryContainer: FrameLayout
    private lateinit var btnLibraryAccount: ImageView
    private lateinit var rvLibraryFilters: RecyclerView
    private lateinit var librarySearchBar: LinearLayout
    private lateinit var etLibrarySearch: EditText
    private lateinit var btnCloseLibrarySearch: ImageButton
    private lateinit var btnLibrarySort: LinearLayout
    private lateinit var tvLibrarySortLabel: TextView
    private lateinit var btnLibrarySortDir: ImageButton
    private lateinit var btnLibrarySearchToggle: ImageButton
    private lateinit var btnLibraryViewToggle: ImageButton
    private lateinit var tvLibraryStatus: TextView
    private lateinit var swipeRefreshLibrary: SwipeRefreshLayout
    private lateinit var rvLibrary: RecyclerView
    private lateinit var fabNewPlaylist: LinearLayout

    // Floating Frosted Glass Pill Mini-Player
    private lateinit var miniPlayer: LinearLayout
    private lateinit var flDockTab: FrameLayout
    private lateinit var ivDockTab: ImageView
    private lateinit var ivDockThumb: ImageView
    private lateinit var tvDockTitle: TextView
    private lateinit var tvDockArtist: TextView
    private lateinit var btnDockPlayPause: ImageButton
    private lateinit var btnDockNext: ImageButton
    private lateinit var btnDockSearch: ImageButton
    private lateinit var ivMiniThumb: ImageView
    private lateinit var tvMiniTitle: TextView
    private lateinit var tvMiniArtist: TextView
    private lateinit var btnMiniPrev: ImageButton
    private lateinit var btnMiniPlayPause: ImageButton
    private lateinit var btnMiniNext: ImageButton

    // Adapters (all ListAdapter + DiffUtil)
    private lateinit var homeChipAdapter: ChipAdapter
    private lateinit var homeFeedAdapter: HomeFeedAdapter
    private lateinit var searchFilterAdapter: ChipAdapter
    private lateinit var searchSuggestionAdapter: SearchSuggestionAdapter
    private lateinit var libraryFilterAdapter: ChipAdapter
    private lateinit var libraryAdapter: LibraryAdapter
    private lateinit var libraryGridLayoutManager: GridLayoutManager

    // Home State (Pre-cached + Infinite Pagination)
    private var currentTab = MainTab.HOME
    private var favoriteUrls: Set<String> = emptySet()
    private var homeChips: List<HomeChip> = emptyList()
    private var activeHomeChipIndex = -1
    private var homeSpeedDialPool: List<Any> = emptyList()
    private lateinit var homePages: HomePages
    private var currentSpeedDial: List<Any> = emptyList()
    private val currentHomeSections = mutableListOf<HomeSection>()
    private var homeContinuation: String? = null
    private var homeLoadGeneration = 0L
    private val requestedHomeContinuationTokens = mutableSetOf<String>()
    private var nextHomeCategoryIndex = 0
    private val homeCategoryContinuations = mutableMapOf<String, String?>()
    private var preferHomeCategoryNext = false
    private var categoryEmptyStreak = 0
    private var homeFeedIsFiltered = false
    private var isLoadingMoreHome = false
    private var homeLoadedFromNetwork = false
    private var homeLoadJob: Job? = null
    private var homeContinuationJob: Job? = null

    // Search State (Live Suggestions + Bidirectional Google History)
    private var activeSearchFilter: SearchFilterType? = null
    private val searchFilterOrder = listOf(
        null, SearchFilterType.SONGS, SearchFilterType.VIDEOS, SearchFilterType.ALBUMS,
        SearchFilterType.ARTISTS, SearchFilterType.COMMUNITY_PLAYLISTS, SearchFilterType.PLAYLISTS
    )
    private lateinit var metroSearchAdapter: MetroSearchAdapter
    private lateinit var btnSearchLead: ImageButton
    private lateinit var btnSearchMic: ImageButton
    private var lastSearchQuery = ""
    private var remoteSearchEntries: List<RemoteSearchEntry> = emptyList()
    private var searchJob: Job? = null
    private var suggestionJob: Job? = null

    // Library State (Smart Cards + Synced Google Account + Sort/Grid/Filter)
    private var activeLibraryFilter = LibraryFilter.ALL
    private var librarySortMode = SortMode.DATE_ADDED
    private var librarySortDesc = true
    private var libraryQuery = ""
    private var libraryLoadJob: Job? = null
    private var cachedLikedSongs: List<SongItem> = emptyList()
    private var cachedHistorySongs: List<SongItem> = emptyList()
    private var cachedPlaylists: List<BrowseCardItem> = emptyList()
    private var cachedAlbums: List<BrowseCardItem> = emptyList()
    private var cachedArtists: List<BrowseCardItem> = emptyList()
    private var remoteLibrarySynced = false

    private var lastPlaybackError: String? = null

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Handled by OS */ }

    private var resumeAfterRecognition = false
    private var pendingRecognizedSong: SongItem? = null
    private lateinit var btnRecognize: ImageView

    private val recognitionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        pendingRecognizedSong = RecognitionActivity.songFrom(result.data)
        playPendingRecognition()
    }

    private val loginLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        updateAccountAvatars()
        if (result.resultCode == RESULT_OK) {
            homeLoadedFromNetwork = false
            remoteLibrarySynced = false
            activeHomeChipIndex = -1
            loadHomeFeed(force = true)
            syncGoogleAccountInBackground()
            if (currentTab == MainTab.LIBRARY) loadLibraryTab(forceRemote = true)
            if (currentTab == MainTab.SEARCH && etSearch.text.isNullOrBlank()) loadRecentSearches()
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            syncPlayIcons()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            syncPlayIcons()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            progressBar.visibility = if (playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
            syncPlayIcons()
            if (playbackState == Player.STATE_READY || playbackState == Player.STATE_BUFFERING) {
                lastPlaybackError = null
                syncMiniPlayerMetadata()
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            lastPlaybackError = null
            syncMiniPlayerMetadata()
            markHomeNowPlaying()
            if (currentTab == MainTab.LIBRARY) {
                lifecycleScope.launch {
                    delay(300L)
                    loadLibraryTab(forceRemote = false)
                }
            }
        }

        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            syncMiniPlayerMetadata()
        }

        override fun onPlayerError(error: PlaybackException) {
            progressBar.visibility = View.GONE
            val cause = error.cause?.localizedMessage ?: error.localizedMessage ?: error.errorCodeName
            lastPlaybackError = "${error.errorCodeName}\n\n$cause"
            tvMiniArtist.text = "Playback error — tap to inspect"
            tvMiniArtist.startMarqueeOnOverflow()
            syncPlayIcons()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Material 3 Expressive Launch Splash Animation
        val splashScreen = installSplashScreen()
        splashScreen.setOnExitAnimationListener { splashViewProvider ->
            val icon = splashViewProvider.iconView
            val root = splashViewProvider.view
            val scaleX = ObjectAnimator.ofFloat(icon, View.SCALE_X, 1f, 1.18f)
            val scaleY = ObjectAnimator.ofFloat(icon, View.SCALE_Y, 1f, 1.18f)
            val fadeOut = ObjectAnimator.ofFloat(root, View.ALPHA, 1f, 0f)
            AnimatorSet().apply {
                interpolator = DecelerateInterpolator()
                duration = 260L
                playTogether(scaleX, scaleY, fadeOut)
                doOnEnd { splashViewProvider.remove() }
                start()
            }
        }

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) takeLink(intent)
        setContentView(R.layout.activity_main)

        AccountPrefs.init(this)
        SoundState.init(this)
        DirectAudioCache.init(this)
        SonicPulseEngine.init(this)
        com.sonicpulse.music.download.SongDownloadManager.init(this)
        libraryDb = LibraryDatabase.get(this)

        librarySortMode = SortMode.fromKey(AccountPrefs.librarySortMode)
        librarySortDesc = AccountPrefs.librarySortDesc

        bindViews()
        applyEdgeToEdgeInsets()
        findViewById<TextView>(R.id.tvVersion).text = "v${BuildConfig.VERSION_NAME}"

        requestNotificationPermissionIfNeeded()
        setupAdapters()
        setupBottomNavActions()
        installDockCollapse()
        paintTint(AppTint.scheme, AppTint.scheme, 1f)
        setupListeners()
        setupPredictiveBack()
        refreshFavoriteUrls()
        updateAccountAvatars()
        updateLibraryToolbarUi()

        lifecycleScope.launch {
            com.sonicpulse.music.download.SongDownloadManager.tasks.collect {
                if (currentTab == MainTab.LIBRARY) {
                    renderLibraryItems()
                }
            }
        }

        // 1. Render pre-cached Home UI IMMEDIATELY on launch (zero empty screen!)
        renderPreCachedHomeIfAvailable()
        // 2. Refresh live Home feed + sync Google Account Likes/History/Search in background
        loadHomeFeed(force = false)
        syncGoogleAccountInBackground()
    }

    override fun onStart() {
        super.onStart()
        val sessionToken = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, sessionToken).buildAsync()
        controllerFuture?.addListener({
            val controller = runCatching { controllerFuture?.get() }.getOrNull() ?: return@addListener
            mediaController = controller
            controller.addListener(playerListener)
            pushSoundState()
        syncMiniPlayerWithController()
            openPendingLink()
                playPendingRecognition()
        }, ContextCompat.getMainExecutor(this))

        refreshFavoriteUrls()
        if (currentTab == MainTab.LIBRARY) {
            loadLibraryTab(forceRemote = false)
        } else if (currentTab == MainTab.EFFECTS) {
            soundTab?.refresh()
        }
    }

    override fun onResume() {
        super.onResume()
        if (homeSpeedDialPool.isNotEmpty()) refreshHomeLayout()
    }

    override fun onStop() {
        mediaController?.removeListener(playerListener)
        mediaController = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onStop()
    }

    private fun bindViews() {
        mainRoot = findViewById(R.id.mainRoot)
        progressBar = findViewById(R.id.progressBar)

        homeContainer = findViewById(R.id.homeContainer)
        btnHomeSettings = findViewById(R.id.btnHomeSettings)
        btnHomeHistory = findViewById(R.id.btnHomeHistory)
        btnHomeAccount = findViewById(R.id.btnHomeAccount)
        rvHomeChips = findViewById(R.id.rvHomeChips)
        tvHomeStatus = findViewById(R.id.tvHomeStatus)
        swipeRefreshHome = findViewById(R.id.swipeRefreshHome)
        rvHomeFeed = findViewById(R.id.rvHomeFeed)

        searchContainer = findViewById(R.id.searchContainer)
        etSearch = findViewById(R.id.etSearch)
        btnClearSearch = findViewById(R.id.btnClearSearch)
        rvSearchFilters = findViewById(R.id.rvSearchFilters)
        btnSearchLead = findViewById(R.id.btnSearchLead)
        btnSearchMic = findViewById(R.id.btnSearchMic)
        recentSearchesContainer = findViewById(R.id.recentSearchesContainer)
        recentHeaderRow = findViewById(R.id.recentHeaderRow)
        rvRecentSearches = findViewById(R.id.rvRecentSearches)
        tvSearchStatus = findViewById(R.id.tvSearchStatus)
        rvSearchResults = findViewById(R.id.rvSearchResults)

        libraryContainer = findViewById(R.id.libraryContainer)
        btnLibraryAccount = findViewById(R.id.btnLibraryAccount)
        rvLibraryFilters = findViewById(R.id.rvLibraryFilters)
        librarySearchBar = findViewById(R.id.librarySearchBar)
        etLibrarySearch = findViewById(R.id.etLibrarySearch)
        btnCloseLibrarySearch = findViewById(R.id.btnCloseLibrarySearch)
        btnLibrarySort = findViewById(R.id.btnLibrarySort)
        tvLibrarySortLabel = findViewById(R.id.tvLibrarySortLabel)
        btnLibrarySortDir = findViewById(R.id.btnLibrarySortDir)
        btnLibrarySearchToggle = findViewById(R.id.btnLibrarySearchToggle)
        btnLibraryViewToggle = findViewById(R.id.btnLibraryViewToggle)
        tvLibraryStatus = findViewById(R.id.tvLibraryStatus)
        swipeRefreshLibrary = findViewById(R.id.swipeRefreshLibrary)
        rvLibrary = findViewById(R.id.rvLibrary)
        fabNewPlaylist = findViewById(R.id.fabNewPlaylist)

        bottomDock = findViewById(R.id.bottomDock)
        navBar = findViewById(R.id.navBar)
        navTabs = mapOf(
            MainTab.HOME to bindNavTab(R.id.navHome, R.drawable.ic_home, "Home"),
            MainTab.SEARCH to bindNavTab(R.id.navSearch, R.drawable.ic_search, "Search"),
            MainTab.LIBRARY to bindNavTab(R.id.navLibrary, R.drawable.ic_library, "Library"),
            MainTab.EFFECTS to bindNavTab(R.id.navEffect, R.drawable.ic_tune, "Effect")
        )
        miniDock = findViewById(R.id.miniDock)
        effectContainer = findViewById(R.id.effectContainer)
        flDockTab = findViewById(R.id.flDockTab)
        ivDockTab = findViewById(R.id.ivDockTab)
        ivDockThumb = findViewById(R.id.ivDockThumb)
        tvDockTitle = findViewById(R.id.tvDockTitle)
        tvDockArtist = findViewById(R.id.tvDockArtist)
        btnDockPlayPause = findViewById(R.id.btnDockPlayPause)
        btnDockNext = findViewById(R.id.btnDockNext)
        btnDockSearch = findViewById(R.id.btnDockSearch)

        miniPlayer = findViewById(R.id.miniPlayer)
        ivMiniThumb = findViewById(R.id.ivMiniThumb)
        tvMiniTitle = findViewById(R.id.tvMiniTitle)
        tvMiniArtist = findViewById(R.id.tvMiniArtist)
        btnMiniPrev = findViewById(R.id.btnMiniPrev)
        btnMiniPlayPause = findViewById(R.id.btnMiniPlayPause)
        btnMiniNext = findViewById(R.id.btnMiniNext)

        val accent = ContextCompat.getColor(this, R.color.accent_pulse)
        val surface = ContextCompat.getColor(this, R.color.surface_elevated)
        listOf(swipeRefreshHome, swipeRefreshLibrary).forEach { swipe ->
            swipe.setColorSchemeColors(accent)
            swipe.setProgressBackgroundColorSchemeColor(surface)
        }
    }

    private fun applyEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(mainRoot) { view, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(0, sys.top, 0, 0)
            (btnRecognize.layoutParams as android.view.ViewGroup.MarginLayoutParams).bottomMargin = sys.bottom + dp(150)
            btnRecognize.requestLayout()
            (fabNewPlaylist.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin = sys.bottom + dp(150)
            // The tab bar runs under the system bar; the players float above it.
            navBar.layoutParams = navBar.layoutParams.apply { height = dp(68) + sys.bottom }
            navBar.setPadding(dp(4), 0, dp(4), sys.bottom)
            (miniPlayer.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin = sys.bottom + dp(76)
            (miniDock.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin = sys.bottom + dp(8)
            miniPlayer.requestLayout()
            miniDock.requestLayout()
            insets
        }
        ViewCompat.requestApplyInsets(mainRoot)
    }

    private fun setupPredictiveBack() {
        val backCallback = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    currentTab == MainTab.LIBRARY && librarySearchBar.visibility == View.VISIBLE -> {
                        closeLibrarySearch()
                    }
                    currentTab == MainTab.SEARCH && !etSearch.text.isNullOrBlank() -> {
                        etSearch.setText("")
                        lastSearchQuery = ""
                        showRecentSearchesState()
                    }
                    currentTab == MainTab.HOME && homePages.isOpen -> homePages.back()
                    currentTab == MainTab.HOME && activeHomeChipIndex >= 0 -> closeHomeFilter()
                    currentTab != MainTab.HOME -> {
                        switchTab(MainTab.HOME)
                    }
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        }
        onBackPressedDispatcher.addCallback(this, backCallback)
    }

    private fun setupAdapters() {
        homeChipAdapter = ChipAdapter { index ->
            val chip = homeChips.getOrNull(index)
            if (index == activeHomeChipIndex || chip == null) {
                closeHomeFilter()
            } else {
                activeHomeChipIndex = homeChips.indexOf(chip)
                homeChipAdapter.submit(homeChips.map { it.title }, activeHomeChipIndex)
                loadHomeFeed(force = true, chip = chip)
            }
        }
        rvHomeChips.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        rvHomeChips.adapter = homeChipAdapter

        val homeActions = object : HomeActions {
            override fun play(songs: List<SongItem>, index: Int) = playQueue(songs, index)
            override fun surprise(item: Any) = playSurprise(item)
            override fun open(card: BrowseCardItem) = openCollectionSheet(card)
            override fun seeAll(section: HomeSection) = openHomeSection(section)
            override fun menu(song: SongItem, anchor: View) = showHomeSongMenu(song, anchor)
            override fun cardMenu(card: BrowseCardItem, anchor: View) = showHomeCardMenu(card, anchor)
        }
        homeFeedAdapter = HomeFeedAdapter(homeActions)
        homePages = HomePages(homeContainer, lifecycleScope, homeActions)
        setupRecognizeButton()
        val homeLm = LinearLayoutManager(this)
        rvHomeFeed.layoutManager = homeLm
        rvHomeFeed.adapter = homeFeedAdapter
        rvHomeFeed.itemAnimator = null // Zero jank on fast fling / pagination append

        // Infinite scroll listener for Home feed pagination
        rvHomeFeed.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0) return
                val total = homeLm.itemCount
                val lastVisible = homeLm.findLastVisibleItemPosition()
                val hasMoreHome = homeContinuation != null ||
                    (!homeFeedIsFiltered && homeChips.isNotEmpty())
                if (!isLoadingMoreHome && hasMoreHome && lastVisible >= total - 3) {
                    loadNextHomePage()
                }
            }
        })

        searchFilterAdapter = ChipAdapter(metro = true) { idx ->
            if (idx in searchFilterOrder.indices && activeSearchFilter != searchFilterOrder[idx]) {
                activeSearchFilter = searchFilterOrder[idx]
                renderSearchChips()
                if (lastSearchQuery.isNotBlank()) executeSearch(lastSearchQuery, recordHistory = false)
            }
        }
        rvSearchFilters.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        rvSearchFilters.adapter = searchFilterAdapter
        renderSearchChips()

        searchSuggestionAdapter = SearchSuggestionAdapter(
            onQueryClick = { query ->
                etSearch.setText(query)
                etSearch.setSelection(query.length)
                executeSearch(query, recordHistory = true)
            },
            onInsertClick = { query ->
                etSearch.setText(query)
                etSearch.setSelection(query.length)
                etSearch.requestFocus()
            },
            onRemoveHistoryClick = { query, feedbackToken ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        libraryDb.removeSearchQuery(query)
                        if (!feedbackToken.isNullOrBlank()) {
                            SonicPulseEngine.removeRemoteSearchHistory(listOf(feedbackToken))
                        }
                    }
                    remoteSearchEntries = remoteSearchEntries.filterNot { it.query.equals(query, ignoreCase = true) }
                    loadRecentSearches(fetchRemote = false)
                }
            },
            onSongClick = { song -> openSearchItem(SearchResultItem.Song(song)) },
            onFavoriteClick = { song -> toggleFavorite(song) },
            onCollectionClick = { card -> openSearchItem(SearchResultItem.Collection(card)) }
        )
        rvRecentSearches.layoutManager = LinearLayoutManager(this)
        rvRecentSearches.adapter = searchSuggestionAdapter

        metroSearchAdapter = MetroSearchAdapter(searchActions)
        rvSearchResults.layoutManager = LinearLayoutManager(this)
        rvSearchResults.adapter = metroSearchAdapter

        libraryFilterAdapter = ChipAdapter { idx ->
            val filter = LibraryFilter.entries.getOrNull(idx) ?: return@ChipAdapter
            if (activeLibraryFilter != filter) {
                activeLibraryFilter = filter
                libraryFilterAdapter.submit(LibraryFilter.entries.map { it.label }, idx)
                renderLibraryItems()
            }
        }
        rvLibraryFilters.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        rvLibraryFilters.adapter = libraryFilterAdapter
        libraryFilterAdapter.submit(LibraryFilter.entries.map { it.label }, 0)

        libraryAdapter = LibraryAdapter(
            onSmartCardClick = { smartId -> openSmartLibrarySheet(smartId) },
            onCollectionClick = { card -> openCollectionSheet(card) },
            onSongClick = { songs, idx -> playQueue(songs, idx) },
            onFavoriteClick = { song -> toggleFavorite(song) }
        )
        libraryAdapter.isGridMode = AccountPrefs.libraryGridView

        libraryGridLayoutManager = GridLayoutManager(this, 3).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int =
                    if (libraryAdapter.isFullSpan(position)) 3 else 1
            }
        }
        rvLibrary.layoutManager = libraryGridLayoutManager
        rvLibrary.adapter = libraryAdapter
    }

    private fun setupListeners() {
        navTabs.forEach { (tab, item) ->
            item.root.setOnClickListener { onNavTabTapped(tab) }
        }
        renderNavSelection()

        swipeRefreshHome.setOnRefreshListener {
            val activeChip = homeChips.getOrNull(activeHomeChipIndex)
            loadHomeFeed(force = true, chip = activeChip)
        }

        swipeRefreshLibrary.setOnRefreshListener {
            loadLibraryTab(forceRemote = true)
        }

        btnHomeSettings.setOnClickListener { openSettings() }

        btnHomeHistory.setOnClickListener {
            openSmartLibrarySheet(SmartLibraryId.HISTORY)
        }

        btnHomeAccount.setOnClickListener { showAccountDialog() }
        btnLibraryAccount.setOnClickListener { showAccountDialog() }

        // Letter-by-letter live Search Suggestions + Recent History
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val query = s?.toString().orEmpty()
                val hasText = query.isNotEmpty()
                btnClearSearch.visibility = if (hasText) View.VISIBLE else View.GONE
                btnSearchMic.visibility = if (hasText) View.GONE else View.VISIBLE
                btnSearchLead.setImageResource(if (hasText) R.drawable.ic_arrow_back else R.drawable.ic_search)
                if (!hasText) {
                    suggestionJob?.cancel()
                    lastSearchQuery = ""
                    showRecentSearchesState()
                } else if (query.trim() != lastSearchQuery) {
                    triggerLiveSuggestions(query.trim())
                }
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                val q = etSearch.text.toString().trim()
                if (q.isNotEmpty()) executeSearch(q, recordHistory = true)
                true
            } else {
                false
            }
        }

        btnSearchMic.setOnClickListener { startRecognition() }
        btnSearchLead.setOnClickListener {
            if (etSearch.text.isNullOrEmpty()) etSearch.requestFocus() else etSearch.setText("")
        }

        btnClearSearch.setOnClickListener {
            etSearch.setText("")
            lastSearchQuery = ""
            showRecentSearchesState()
        }

        // Library Toolbar Controls
        btnLibrarySort.setOnClickListener { showLibrarySortDialog() }

        btnLibrarySortDir.setOnClickListener {
            librarySortDesc = !librarySortDesc
            AccountPrefs.librarySortDesc = librarySortDesc
            btnLibrarySortDir.animate()
                .rotation(if (librarySortDesc) 180f else 0f)
                .setDuration(180)
                .start()
            renderLibraryItems()
        }

        btnLibrarySearchToggle.setOnClickListener {
            if (librarySearchBar.visibility == View.VISIBLE) {
                closeLibrarySearch()
            } else {
                librarySearchBar.visibility = View.VISIBLE
                etLibrarySearch.requestFocus()
            }
        }

        btnCloseLibrarySearch.setOnClickListener { closeLibrarySearch() }

        etLibrarySearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                libraryQuery = s?.toString().orEmpty().trim()
                renderLibraryItems()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        btnLibraryViewToggle.setOnClickListener {
            val nextGrid = !libraryAdapter.isGridMode
            AccountPrefs.libraryGridView = nextGrid
            libraryAdapter.isGridMode = nextGrid
            updateLibraryToolbarUi()
            rvLibrary.requestLayout()
        }

        fabNewPlaylist.setOnClickListener { showCreatePlaylistDialog() }

        // Mini-Player Controls
        miniPlayer.setOnClickListener {
            val c = mediaController
            val detail = lastPlaybackError
            val healthyOrRecovering = c != null && (
                c.isPlaying ||
                    c.playbackState == Player.STATE_READY ||
                    c.playbackState == Player.STATE_BUFFERING
                )
            if (detail != null && !healthyOrRecovering) {
                AlertDialog.Builder(this)
                    .setTitle("Playback Error")
                    .setMessage(detail)
                    .setPositiveButton("Open Player") { _, _ -> openNowPlaying() }
                    .setNegativeButton("Close", null)
                    .show()
            } else {
                openNowPlaying()
            }
        }

        btnMiniPrev.setOnClickListener {
            val c = mediaController ?: return@setOnClickListener
            if (c.currentPosition > 4_000L || !c.hasPreviousMediaItem()) c.seekTo(0L) else c.seekToPreviousMediaItem()
        }

        btnMiniPlayPause.setOnClickListener {
            it.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80).withEndAction {
                it.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
            }.start()
            val c = mediaController ?: return@setOnClickListener
            if (c.isPlaying || (c.playWhenReady && c.playbackState == Player.STATE_BUFFERING)) {
                c.pause()
            } else {
                if (c.playbackState == Player.STATE_IDLE) c.prepare()
                if (c.playbackState == Player.STATE_ENDED) c.seekToDefaultPosition()
                c.play()
            }
        }

        btnMiniNext.setOnClickListener {
            val c = mediaController ?: return@setOnClickListener
            if (c.hasNextMediaItem()) c.seekToNextMediaItem()
        }
    }

    private fun openNowPlaying() {
        startActivity(Intent(this, NowPlayingActivity::class.java))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, R.anim.slide_in_up, R.anim.stay_still)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.slide_in_up, R.anim.stay_still)
        }
    }

    private fun switchTab(tab: MainTab) {
        if (currentTab == tab) {
            if (tab == MainTab.HOME) homePages.closeAll()
            return
        }
        currentTab = tab
        btnRecognize.visibility =
            if (tab == MainTab.HOME || tab == MainTab.SEARCH) View.VISIBLE else View.GONE
        renderNavSelection()
        // The status bar strip follows the maroon search surface.
        if (tab == MainTab.SEARCH || tab == MainTab.EFFECTS) mainRoot.setBackgroundColor(AppTint.scheme.background)
        else mainRoot.setBackgroundColor(getColor(R.color.bg_dark))
        updateDockTabIcon()
        setDockCollapsed(false)
        if (tab != MainTab.SEARCH) hideKeyboard()

        val targetView: View = when (tab) {
            MainTab.HOME -> homeContainer
            MainTab.EFFECTS -> effectContainer
            MainTab.SEARCH -> searchContainer
            MainTab.LIBRARY -> libraryContainer
        }
        homeContainer.visibility = if (tab == MainTab.HOME) View.VISIBLE else View.GONE
        effectContainer.visibility = if (tab == MainTab.EFFECTS) View.VISIBLE else View.GONE
        searchContainer.visibility = if (tab == MainTab.SEARCH) View.VISIBLE else View.GONE
        libraryContainer.visibility = if (tab == MainTab.LIBRARY) View.VISIBLE else View.GONE

        targetView.alpha = 0f
        targetView.animate().alpha(1f).setDuration(150L).start()

        when (tab) {
            MainTab.HOME -> {
                if (!homeLoadedFromNetwork) loadHomeFeed(force = false)
            }
            MainTab.EFFECTS -> ensureSoundTab().refresh()
            MainTab.SEARCH -> {
                if (etSearch.text.isNullOrBlank()) {
                    showRecentSearchesState()
                }
            }
            MainTab.LIBRARY -> loadLibraryTab(forceRemote = !remoteLibrarySynced)
        }
    }

    // ---- PRE-CACHED INSTANT HOME + INFINITE PAGINATION ----

    private fun renderPreCachedHomeIfAvailable() {
        lifecycleScope.launch {
            val cached = SonicPulseEngine.preloadedHomePage
                ?: withContext(Dispatchers.IO) { SonicPulseEngine.readCachedHomePage() }
            if (cached != null && !homeLoadedFromNetwork) {
                applyHomePageData(cached, isChipFiltered = false)
            }
        }
    }

    private fun applyHomePageData(data: HomePageData, isChipFiltered: Boolean) {
        if (!isChipFiltered && data.chips.isNotEmpty()) {
            homeChips = data.chips
            rvHomeChips.visibility = View.VISIBLE
            homeChipAdapter.submit(homeChips.map { it.title }, activeHomeChipIndex)
        }
        if (!isChipFiltered) homeSpeedDialPool = mixSpeedDial(data.speedDialSongs, data.speedDialCards)
        currentSpeedDial = if (isChipFiltered) emptyList() else pinnedFirst(homeSpeedDialPool)
        currentHomeSections.clear()
        currentHomeSections.addAll(data.sections)
        homeContinuation = data.continuation
        requestedHomeContinuationTokens.clear()
        homeCategoryContinuations.clear()
        nextHomeCategoryIndex = 0
        preferHomeCategoryNext = false
        categoryEmptyStreak = 0
        homeFeedIsFiltered = isChipFiltered

        if (currentSpeedDial.isEmpty() && currentHomeSections.isEmpty()) {
            tvHomeStatus.text = "No recommendations available right now.\nPull down to refresh or search."
            tvHomeStatus.visibility = View.VISIBLE
            homeFeedAdapter.submit(emptyList(), emptyList(), showLoadingFooter = false)
        } else {
            tvHomeStatus.visibility = View.GONE
            submitHome(showLoadingFooter = false)
        }
    }

    private fun pinnedFirst(pool: List<Any>): List<Any> {
        val pins = HomePrefs.pins(this)
        homeFeedAdapter.pinnedIds = pins.mapTo(HashSet(), HomePrefs::idOf)
        if (HomePrefs.SPEED_DIAL in HomePrefs.hidden(this)) return emptyList()
        return (pins + pool).distinctBy(HomePrefs::idOf).take(26)
    }

    /** Albums, playlists and artists are spread between the songs of the speed dial. */
    private fun mixSpeedDial(songs: List<SongItem>, cards: List<BrowseCardItem>): List<Any> = buildList {
        val extra = cards.iterator()
        songs.forEachIndexed { index, song ->
            add(song)
            if (index % 4 == 3 && extra.hasNext()) add(extra.next())
        }
    }

    private fun submitHome(showLoadingFooter: Boolean = false) {
        val hidden = HomePrefs.hidden(this)
        HomePrefs.remember(this, listOf(HomePrefs.SPEED_DIAL) + currentHomeSections.map(HomePrefs::keyOf))
        homeFeedAdapter.submit(
            currentSpeedDial,
            currentHomeSections.filter { HomePrefs.keyOf(it) !in hidden },
            showLoadingFooter
        )
    }

    /** Applies pins and hidden shelves changed on the menu or in Settings. */
    private fun refreshHomeLayout() {
        if (!homeFeedIsFiltered) currentSpeedDial = pinnedFirst(homeSpeedDialPool)
        submitHome()
    }

    private fun openHomeSection(section: HomeSection) {
        val id = section.browseId.orEmpty()
        if (id.isNotEmpty() && !id.startsWith("FEmusic_") && section.songs.isEmpty() && section.cards.isEmpty()) {
            openCollectionSheet(
                BrowseCardItem(
                    browseId = id, title = section.title, subtitle = "", thumbnailUrl = null,
                    isArtist = id.startsWith("UC")
                )
            )
        } else {
            homePages.open(section)
        }
    }

    private fun closeHomeFilter() {
        activeHomeChipIndex = -1
        homeChipAdapter.submit(homeChips.map { it.title }, -1)
        rvHomeFeed.scrollToPosition(0)
        loadHomeFeed(force = true, chip = null)
    }

    private fun showHomeSongMenu(song: SongItem, anchor: View) {
        val tint = getColor(R.color.text_primary)
        val pinned = HomePrefs.pins(this).any { HomePrefs.idOf(it) == song.videoId }
        val liked = song.url in favoriteUrls
        RowMenu.show(this, anchor, listOf(
            RowAction("Play", R.drawable.ic_play, tint) { playQueue(listOf(song), 0) },
            RowAction(if (pinned) "Unpin from speed dial" else "Pin to speed dial", R.drawable.ic_add, tint) {
                HomePrefs.togglePin(this, song)
                refreshHomeLayout()
            },
            RowAction(
                if (liked) "Remove from liked" else "Like",
                if (liked) R.drawable.ic_heart_filled else R.drawable.ic_heart_outline,
                tint
            ) { toggleFavorite(song) }
        ))
    }

    private fun showHomeCardMenu(card: BrowseCardItem, anchor: View) {
        val tint = getColor(R.color.text_primary)
        val pinned = HomePrefs.pins(this).any { HomePrefs.idOf(it) == card.browseId }
        RowMenu.show(this, anchor, listOf(
            RowAction("Open", R.drawable.ic_library, tint) { openCollectionSheet(card) },
            RowAction(if (pinned) "Unpin from speed dial" else "Pin to speed dial", R.drawable.ic_add, tint) {
                HomePrefs.togglePin(this, card)
                refreshHomeLayout()
            }
        ))
    }

    private fun loadHomeFeed(force: Boolean, chip: HomeChip? = null) {
        if (homeLoadedFromNetwork && !force && chip == null) return
        val generation = ++homeLoadGeneration
        homeLoadJob?.cancel()
        homeContinuationJob?.cancel()
        isLoadingMoreHome = false

        val hasVisibleContent = currentSpeedDial.isNotEmpty() || currentHomeSections.isNotEmpty()
        if (!swipeRefreshHome.isRefreshing) {
            progressBar.visibility = View.VISIBLE
        }
        if (!hasVisibleContent || chip != null) {
            tvHomeStatus.text = if (chip != null) "Loading ${chip.title}..." else "Loading YouTube Music..."
            tvHomeStatus.visibility = View.VISIBLE
        }

        homeLoadJob = lifecycleScope.launch {
            runCatching {
                SonicPulseEngine.getHomePage(
                    params = chip?.params,
                    browseId = chip?.browseId ?: "FEmusic_home"
                )
            }.onSuccess { data ->
                if (generation != homeLoadGeneration) return@onSuccess
                progressBar.visibility = View.GONE
                swipeRefreshHome.isRefreshing = false
                if (chip == null) homeLoadedFromNetwork = true
                applyHomePageData(data, isChipFiltered = chip != null)
            }.onFailure { err ->
                if (generation != homeLoadGeneration) return@onFailure
                progressBar.visibility = View.GONE
                swipeRefreshHome.isRefreshing = false
                if (hasVisibleContent) {
                    tvHomeStatus.visibility = View.GONE
                    Toast.makeText(this@MainActivity, "Could not load ${chip?.title ?: "Home"}", Toast.LENGTH_SHORT)
                        .show()
                } else {
                    tvHomeStatus.text = "Could not load Home: ${err.localizedMessage ?: "Network error"}\nTap here to retry"
                    tvHomeStatus.visibility = View.VISIBLE
                    tvHomeStatus.setOnClickListener { loadHomeFeed(force = true, chip = chip) }
                }
            }
        }
    }

    private fun loadNextHomePage() {
        if (isLoadingMoreHome) return
        val hasCategories = !homeFeedIsFiltered && homeChips.isNotEmpty()
        if (preferHomeCategoryNext && hasCategories) {
            loadNextHomeCategory()
            return
        }
        val token = homeContinuation
        if (token == null) {
            loadNextHomeCategory()
            return
        }
        if (token in requestedHomeContinuationTokens) return
        val generation = homeLoadGeneration
        requestedHomeContinuationTokens.add(token)
        isLoadingMoreHome = true
        submitHome(showLoadingFooter = true)

        homeContinuationJob?.cancel()
        homeContinuationJob = lifecycleScope.launch {
            runCatching { SonicPulseEngine.getHomeContinuation(token) }
                .onSuccess { (moreSections, nextToken) ->
                    if (generation != homeLoadGeneration || homeContinuation != token) return@onSuccess
                    isLoadingMoreHome = false

                    // Home shelves can repeat titles on later pages. Deduplicate only identical
                    // shelf payloads; title-only filtering dropped whole categories from the feed.
                    val existingKeys = currentHomeSections.mapTo(HashSet(), ::homeSectionKey)
                    val fresh = moreSections.filter { existingKeys.add(homeSectionKey(it)) }
                    currentHomeSections.addAll(fresh)
                    homeContinuation = nextToken?.takeUnless { it in requestedHomeContinuationTokens }
                    preferHomeCategoryNext = !homeFeedIsFiltered && homeChips.isNotEmpty()
                    submitHome(showLoadingFooter = false)

                    // Keep filling until the viewport has real scrollable content. This also
                    // chains an empty/repeated continuation page without requiring a second swipe.
                    rvHomeFeed.post {
                        val hasMore = homeContinuation != null ||
                            (!homeFeedIsFiltered && homeChips.isNotEmpty())
                        if (hasMore && !rvHomeFeed.canScrollVertically(1)) loadNextHomePage()
                    }
                }
                .onFailure {
                    if (generation != homeLoadGeneration) return@onFailure
                    requestedHomeContinuationTokens.remove(token)
                    isLoadingMoreHome = false
                    submitHome(showLoadingFooter = false)
                }
        }
    }

    /** Rotate through personalized Home chips; each chip keeps its own continuation cursor. */
    private fun loadNextHomeCategory() {
        if (isLoadingMoreHome || homeFeedIsFiltered || homeChips.isEmpty()) return
        val index = nextHomeCategoryIndex % homeChips.size
        val chip = homeChips[index]
        nextHomeCategoryIndex = (index + 1) % homeChips.size
        val categoryKey = "$index:${chip.title}"
        val categoryToken = homeCategoryContinuations[categoryKey]
        val generation = homeLoadGeneration
        isLoadingMoreHome = true
        submitHome(showLoadingFooter = true)

        homeContinuationJob?.cancel()
        homeContinuationJob = lifecycleScope.launch {
            runCatching {
                if (categoryToken == null) {
                    val page = SonicPulseEngine.getHomePage(
                        params = chip.params,
                        browseId = chip.browseId ?: "FEmusic_home"
                    )
                    Triple(page.sections, page.speedDialSongs, page.continuation)
                } else {
                    val (sections, next) = SonicPulseEngine.getHomeContinuation(categoryToken)
                    Triple(sections, emptyList<SongItem>(), next)
                }
            }.onSuccess { (sections, speedDialSongs, nextToken) ->
                if (generation != homeLoadGeneration) return@onSuccess
                isLoadingMoreHome = false
                preferHomeCategoryNext = false
                homeCategoryContinuations[categoryKey] = nextToken?.takeUnless { it == categoryToken }

                val categorySections = buildList {
                    if (speedDialSongs.isNotEmpty()) {
                        add(HomeSection("${chip.title} mixes", speedDialSongs, emptyList(), isSongList = true))
                    }
                    addAll(sections)
                }.map { section -> section.copy(title = "${chip.title} · ${section.title}") }

                val existingKeys = currentHomeSections.mapTo(HashSet(), ::homeSectionKey)
                val fresh = categorySections.filter { existingKeys.add(homeSectionKey(it)) }
                currentHomeSections.addAll(fresh)
                if (fresh.isEmpty()) categoryEmptyStreak++ else categoryEmptyStreak = 0
                submitHome(showLoadingFooter = false)

                // Keep the viewport populated. Limit empty-page chaining to one category cycle
                // so a repeated server response never creates a runaway request loop.
                rvHomeFeed.post {
                    val canTryAnotherCategory = categoryEmptyStreak < homeChips.size
                    if (canTryAnotherCategory &&
                        (fresh.isEmpty() || !rvHomeFeed.canScrollVertically(1))) {
                        loadNextHomeCategory()
                    }
                }
            }.onFailure {
                if (generation != homeLoadGeneration) return@onFailure
                homeCategoryContinuations.remove(categoryKey)
                isLoadingMoreHome = false
                submitHome(showLoadingFooter = false)
            }
        }
    }

    private fun homeSectionKey(section: HomeSection): String = buildString {
        append(section.title).append('|')
        section.songs.forEach { append(it.videoId).append(',') }
        append('|')
        section.cards.forEach { append(it.browseId).append(',') }
    }

    // ---- SEARCH TAB (LETTER-BY-LETTER SUGGESTIONS + GOOGLE HISTORY SYNC) ----

    private fun showRecentSearchesState() {
        rvSearchFilters.visibility = View.GONE
        rvSearchResults.visibility = View.GONE
        tvSearchStatus.visibility = View.GONE
        recentSearchesContainer.visibility = View.VISIBLE
        recentHeaderRow.visibility = View.GONE
        if (rvRecentSearches.adapter !== metroIdleAdapter) rvRecentSearches.adapter = metroIdleAdapter
        loadRecentSearches(fetchRemote = true)
    }

    private fun loadRecentSearches(fetchRemote: Boolean = true) {
        lifecycleScope.launch {
            val local = withContext(Dispatchers.IO) { libraryDb.getRecentSearches() }
            renderMergedSearchHistory(local, remoteSearchEntries)

            if (fetchRemote && AccountPrefs.isLoggedIn()) {
                val remote = runCatching { SonicPulseEngine.getRemoteSearchHistory() }.getOrDefault(emptyList())
                if (etSearch.text.isNullOrBlank()) {
                    remoteSearchEntries = remote
                    renderMergedSearchHistory(local, remote)
                }
            }
        }
    }

    private fun renderMergedSearchHistory(local: List<String>, remote: List<RemoteSearchEntry>) {
        if (!etSearch.text.isNullOrBlank()) return
        val seen = HashSet<String>()
        val history = mutableListOf<SearchRow.History>()

        // Remote Google account YouTube Music searches first (shows searches done outside SonicPulse!)
        for (entry in remote) {
            if (seen.add(entry.query.lowercase())) history.add(SearchRow.History(entry.query, entry.feedbackToken))
        }
        // Then local SQLite recent searches
        for (q in local) {
            if (seen.add(q.lowercase())) history.add(SearchRow.History(q, token = null))
        }

        val recent = RecentItems.load(this)
        val rows = buildList<SearchRow> {
            if (recent.isNotEmpty()) {
                add(SearchRow.Header("From recent searches") {
                    RecentItems.clear(this@MainActivity)
                    loadRecentSearches(fetchRemote = false)
                })
                add(SearchRow.Carousel(recent))
            }
            if (history.isNotEmpty()) {
                add(SearchRow.Header("Recent searches") { clearSearchHistory() })
                addAll(history)
            }
        }
        metroIdleAdapter.submit(rows)

        if (rows.isEmpty()) {
            recentSearchesContainer.visibility = View.GONE
            tvSearchStatus.text = "Start typing to search"
            tvSearchStatus.visibility = View.VISIBLE
        } else {
            recentSearchesContainer.visibility = View.VISIBLE
            tvSearchStatus.visibility = View.GONE
        }
    }

    private fun clearSearchHistory() {
        lifecycleScope.launch {
            val tokens = remoteSearchEntries.mapNotNull { it.feedbackToken }
            withContext(Dispatchers.IO) {
                libraryDb.clearSearchHistory()
                if (tokens.isNotEmpty()) SonicPulseEngine.removeRemoteSearchHistory(tokens)
            }
            remoteSearchEntries = emptyList()
            loadRecentSearches(fetchRemote = false)
        }
    }

    private fun removeSearchHistory(query: String, feedbackToken: String?) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                libraryDb.removeSearchQuery(query)
                if (!feedbackToken.isNullOrBlank()) {
                    SonicPulseEngine.removeRemoteSearchHistory(listOf(feedbackToken))
                }
            }
            remoteSearchEntries = remoteSearchEntries.filterNot { it.query.equals(query, ignoreCase = true) }
            loadRecentSearches(fetchRemote = false)
        }
    }

    private fun renderSearchChips() {
        searchFilterAdapter.submit(
            searchFilterOrder.map { filter ->
                when (filter) {
                    null -> "All"
                    SearchFilterType.SONGS -> "Tracks"
                    else -> filter.label
                }
            },
            searchFilterOrder.indexOf(activeSearchFilter)
        )
    }

    private fun typeInSearch(query: String) {
        etSearch.setText(query)
        etSearch.setSelection(query.length)
    }

    private val searchActions = object : SearchActions {
        override fun open(item: SearchResultItem) = openSearchItem(item)
        override fun menu(item: SearchResultItem, anchor: View) = showSearchMenu(item, anchor)
        override fun save(song: SongItem) = toggleFavorite(song)
        override fun runQuery(query: String) {
            typeInSearch(query)
            executeSearch(query, recordHistory = true)
        }
        override fun insertQuery(query: String) {
            typeInSearch(query)
            etSearch.requestFocus()
        }
        override fun removeQuery(query: String, token: String?) {
            AlertDialog.Builder(this@MainActivity)
                .setMessage("Remove \"$query\" from recent searches?")
                .setPositiveButton("Remove") { _, _ -> removeSearchHistory(query, token) }
                .setNegativeButton("Cancel", null)
                .show()
        }
        override fun removeRecent(item: SearchResultItem) {
            AlertDialog.Builder(this@MainActivity)
                .setMessage("Remove this from recent searches?")
                .setPositiveButton("Remove") { _, _ ->
                    RecentItems.remove(this@MainActivity, item)
                    loadRecentSearches(fetchRemote = false)
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private val metroIdleAdapter by lazy { MetroSearchAdapter(searchActions) }

    private fun openSearchItem(item: SearchResultItem) {
        RecentItems.add(this, item)
        when (item) {
            is SearchResultItem.Song -> playQueue(listOf(item.song), 0)
            is SearchResultItem.Collection -> openCollectionSheet(item.card)
        }
    }

    private fun showSearchMenu(item: SearchResultItem, anchor: View) {
        val tint = getColor(R.color.text_primary)
        val actions = when (item) {
            is SearchResultItem.Song -> {
                val song = item.song
                val liked = song.url in favoriteUrls
                listOf(
                    RowAction("Play", R.drawable.ic_play, tint) { openSearchItem(item) },
                    RowAction(
                        if (liked) "Remove from liked" else "Like",
                        if (liked) R.drawable.ic_heart_filled else R.drawable.ic_heart_outline,
                        tint
                    ) { toggleFavorite(song) },
                    RowAction("Download", R.drawable.ic_download, tint) {
                        CollectionDownload.start(this, lifecycleScope) { listOf(song) }
                    },
                    RowAction("View artist", R.drawable.ic_account, tint) { openArtistOf(song) }
                )
            }
            is SearchResultItem.Collection -> buildList {
                val card = item.card
                add(RowAction("Open", R.drawable.ic_library, tint) { openSearchItem(item) })
                if (!card.isArtist) {
                    add(RowAction("Download all", R.drawable.ic_download, tint) {
                        CollectionDownload.start(this@MainActivity, lifecycleScope) {
                            SonicPulseEngine.getAllCollectionSongs(card.browseId, card.thumbnailUrl)
                        }
                    })
                }
            }
        }
        RowMenu.show(this, anchor, actions)
    }

    private fun openArtistOf(song: SongItem) {
        lifecycleScope.launch {
            val links = runCatching { SonicPulseEngine.getSongLinks(song.videoId) }.getOrNull()
            val id = links?.artistId
            if (id != null) {
                startActivity(ArtistActivity.intent(this@MainActivity, id, links.artistName))
            } else {
                Toast.makeText(this@MainActivity, "Artist page not found", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** "All": the top result, then a few of each kind, fetched side by side. */
    private suspend fun searchEverything(query: String): List<SearchRow> = coroutineScope {
        fun part(filter: SearchFilterType) = async {
            runCatching { SonicPulseEngine.search(query, filter) }
        }
        val top = async { runCatching { SonicPulseEngine.getTopResult(query) }.getOrNull() }
        val sections = listOf(
            Triple("Tracks", part(SearchFilterType.SONGS), 6),
            Triple("Videos", part(SearchFilterType.VIDEOS), 3),
            Triple("Artists", part(SearchFilterType.ARTISTS), 3),
            Triple("Albums", part(SearchFilterType.ALBUMS), 4),
            Triple("Community playlists", part(SearchFilterType.COMMUNITY_PLAYLISTS), 4)
        )
        val results = sections.map { (title, job, count) -> Triple(title, job.await(), count) }
        // Every request failing means the network, not an empty catalogue.
        if (results.all { it.second.isFailure }) throw results.first().second.exceptionOrNull()!!

        val best = top.await() ?: results.first().second.getOrNull()?.firstOrNull()?.let { TopResult(it, "") }
        buildList {
            if (best != null) {
                add(SearchRow.Header("Top results"))
                val liked = (best.item as? SearchResultItem.Song)?.song?.url in favoriteUrls
                add(SearchRow.Top(best, liked))
            }
            results.forEach { (title, result, count) ->
                val items = result.getOrNull().orEmpty().take(count)
                if (items.isNotEmpty()) {
                    add(SearchRow.Header(title))
                    items.forEach { add(SearchRow.Item(it)) }
                }
            }
        }
    }

    private fun triggerLiveSuggestions(query: String) {
        suggestionJob?.cancel()
        rvSearchFilters.visibility = View.GONE
        rvSearchResults.visibility = View.GONE
        tvSearchStatus.visibility = View.GONE
        recentSearchesContainer.visibility = View.VISIBLE
        recentHeaderRow.visibility = View.GONE
        if (rvRecentSearches.adapter !== searchSuggestionAdapter) {
            searchSuggestionAdapter.submitList(emptyList())
            rvRecentSearches.adapter = searchSuggestionAdapter
        }

        suggestionJob = lifecycleScope.launch {
            delay(170L) // Ultra-responsive, zero-lag debounce
            val res = SonicPulseEngine.getSearchSuggestions(query)
            if (etSearch.text?.toString()?.trim() != query) return@launch

            val rows = mutableListOf<SearchSuggestionRow>()
            res.queries.forEach { rows.add(SearchSuggestionRow.Suggestion(it)) }
            res.items.forEach { item ->
                when (item) {
                    is SearchResultItem.Song -> rows.add(
                        SearchSuggestionRow.SongMatch(item.song, favoriteUrls.contains(item.song.url))
                    )
                    is SearchResultItem.Collection -> rows.add(SearchSuggestionRow.CollectionMatch(item.card))
                }
            }
            if (rows.isEmpty()) {
                rows.add(SearchSuggestionRow.Suggestion(query))
            }
            searchSuggestionAdapter.submitList(rows)
        }
    }

    private fun executeSearch(query: String, recordHistory: Boolean) {
        suggestionJob?.cancel()
        lastSearchQuery = query
        hideKeyboard()
        recentSearchesContainer.visibility = View.GONE
        rvSearchFilters.visibility = View.VISIBLE
        tvSearchStatus.visibility = View.VISIBLE
        tvSearchStatus.text = "Searching…"
        rvSearchResults.visibility = View.GONE
        progressBar.visibility = View.VISIBLE

        if (recordHistory) {
            lifecycleScope.launch(Dispatchers.IO) { libraryDb.addSearchQuery(query) }
        }

        searchJob?.cancel()
        searchJob = lifecycleScope.launch {
            val filter = activeSearchFilter
            runCatching {
                if (filter == null) searchEverything(query)
                else SonicPulseEngine.search(query, filter).map { SearchRow.Item(it) }
            }.onSuccess { rows ->
                progressBar.visibility = View.GONE
                if (rows.isEmpty()) {
                    tvSearchStatus.text = "No results found for \"$query\""
                    tvSearchStatus.visibility = View.VISIBLE
                    rvSearchResults.visibility = View.GONE
                } else {
                    tvSearchStatus.visibility = View.GONE
                    rvSearchResults.visibility = View.VISIBLE
                    metroSearchAdapter.submit(rows)
                    rvSearchResults.scrollToPosition(0)
                }
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) return@onFailure
                progressBar.visibility = View.GONE
                tvSearchStatus.text = "Search error: ${err.localizedMessage ?: "Network error"}"
                tvSearchStatus.visibility = View.VISIBLE
            }
        }
    }

    // ---- LIBRARY TAB (METROLIST GRID/LIST + SMART CARDS + GOOGLE SYNC) ----

    private fun syncGoogleAccountInBackground() {
        if (!AccountPrefs.isLoggedIn()) return
        lifecycleScope.launch(Dispatchers.IO) {
            val likedJob = async { runCatching { SonicPulseEngine.getLikedSongs() }.getOrDefault(emptyList()) }
            val historyJob = async { runCatching { SonicPulseEngine.getRemoteHistory() }.getOrDefault(emptyList()) }
            val playlistsJob = async { runCatching { SonicPulseEngine.getUserPlaylists() }.getOrDefault(emptyList()) }
            val albumsJob = async { runCatching { SonicPulseEngine.getLikedAlbums() }.getOrDefault(emptyList()) }
            val artistsJob = async { runCatching { SonicPulseEngine.getLibraryArtists() }.getOrDefault(emptyList()) }

            val remoteLikes = likedJob.await()
            val remoteHistory = historyJob.await()
            val remotePlaylists = playlistsJob.await()
            val remoteAlbums = albumsJob.await()
            val remoteArtists = artistsJob.await()

            if (remoteLikes.isNotEmpty()) libraryDb.upsertRemoteLikedSongs(remoteLikes)
            if (remoteHistory.isNotEmpty()) libraryDb.mergeRemoteHistory(remoteHistory)

            cachedLikedSongs = libraryDb.getFavorites()
            cachedHistorySongs = libraryDb.getHistory()
            cachedPlaylists = (libraryDb.getLocalPlaylists() + remotePlaylists).distinctBy { it.browseId }
            cachedAlbums = remoteAlbums
            cachedArtists = remoteArtists
            remoteLibrarySynced = true

            val favs = libraryDb.getFavoriteUrls()
            withContext(Dispatchers.Main) {
                favoriteUrls = favs
                metroSearchAdapter.updateFavorites(favs)
                if (currentTab == MainTab.LIBRARY) {
                    renderLibraryItems()
                }
            }
        }
    }

    private fun loadLibraryTab(forceRemote: Boolean) {
        libraryLoadJob?.cancel()
        libraryLoadJob = lifecycleScope.launch {
            val (localLikes, localHistory, localPlaylists, favUrls) = withContext(Dispatchers.IO) {
                Quad(
                    libraryDb.getFavorites(),
                    libraryDb.getHistory(),
                    libraryDb.getLocalPlaylists(),
                    libraryDb.getFavoriteUrls()
                )
            }
            favoriteUrls = favUrls
            cachedLikedSongs = localLikes
            cachedHistorySongs = localHistory
            if (cachedPlaylists.isEmpty()) {
                cachedPlaylists = localPlaylists
            } else {
                cachedPlaylists = (localPlaylists + cachedPlaylists).distinctBy { it.browseId }
            }
            renderLibraryItems()

            if ((forceRemote || !remoteLibrarySynced) && AccountPrefs.isLoggedIn()) {
                if (!swipeRefreshLibrary.isRefreshing) progressBar.visibility = View.VISIBLE
                withContext(Dispatchers.IO) {
                    val likedJob = async { runCatching { SonicPulseEngine.getLikedSongs() }.getOrDefault(emptyList()) }
                    val historyJob = async { runCatching { SonicPulseEngine.getRemoteHistory() }.getOrDefault(emptyList()) }
                    val playlistsJob = async { runCatching { SonicPulseEngine.getUserPlaylists() }.getOrDefault(emptyList()) }
                    val albumsJob = async { runCatching { SonicPulseEngine.getLikedAlbums() }.getOrDefault(emptyList()) }
                    val artistsJob = async { runCatching { SonicPulseEngine.getLibraryArtists() }.getOrDefault(emptyList()) }

                    val remoteLikes = likedJob.await()
                    val remoteHistory = historyJob.await()
                    val remotePlaylists = playlistsJob.await()
                    val remoteAlbums = albumsJob.await()
                    val remoteArtists = artistsJob.await()

                    if (remoteLikes.isNotEmpty()) libraryDb.upsertRemoteLikedSongs(remoteLikes)
                    if (remoteHistory.isNotEmpty()) libraryDb.mergeRemoteHistory(remoteHistory)

                    cachedLikedSongs = libraryDb.getFavorites()
                    cachedHistorySongs = libraryDb.getHistory()
                    cachedPlaylists = (libraryDb.getLocalPlaylists() + remotePlaylists).distinctBy { it.browseId }
                    cachedAlbums = remoteAlbums
                    cachedArtists = remoteArtists
                    favoriteUrls = libraryDb.getFavoriteUrls()
                    remoteLibrarySynced = true
                }
                progressBar.visibility = View.GONE
                swipeRefreshLibrary.isRefreshing = false
                renderLibraryItems()
            } else {
                swipeRefreshLibrary.isRefreshing = false
            }
        }
    }

    private fun renderLibraryItems() {
        val cachedIds = DirectAudioCache.getCachedVideoIds()
        val allDownloads = com.sonicpulse.music.download.SongDownloadManager.tasks.value
        val downloadedCount = allDownloads.count { it.status == com.sonicpulse.music.download.DownloadStatus.COMPLETED }
        val activeDownloadCount = allDownloads.count { it.status.isPending }
        val downloadedSubtitle = when {
            activeDownloadCount > 0 && downloadedCount > 0 -> "$activeDownloadCount active • $downloadedCount offline"
            activeDownloadCount > 0 -> "$activeDownloadCount downloading"
            downloadedCount > 0 -> "$downloadedCount offline"
            else -> "Offline songs"
        }
        val smartCards = listOf(
            LibraryItem.SmartCard(
                id = SmartLibraryId.LIKED,
                title = "Liked",
                subtitle = "${cachedLikedSongs.size} songs",
                gradientRes = R.drawable.bg_grad_liked,
                iconRes = R.drawable.ic_heart_filled
            ),
            LibraryItem.SmartCard(
                id = SmartLibraryId.DOWNLOADED,
                title = "Downloaded",
                subtitle = downloadedSubtitle,
                gradientRes = R.drawable.bg_grad_downloaded,
                iconRes = R.drawable.ic_download
            ),
            LibraryItem.SmartCard(
                id = SmartLibraryId.CACHED,
                title = "Cached",
                subtitle = "${cachedIds.size} offline",
                gradientRes = R.drawable.bg_grad_cached,
                iconRes = R.drawable.ic_cached
            ),
            LibraryItem.SmartCard(
                id = SmartLibraryId.TOP_100,
                title = "My top 100",
                subtitle = "Most played",
                gradientRes = R.drawable.bg_grad_top100,
                iconRes = R.drawable.ic_trending
            ),
            LibraryItem.SmartCard(
                id = SmartLibraryId.HISTORY,
                title = "History",
                subtitle = "${cachedHistorySongs.size} played",
                gradientRes = R.drawable.bg_grad_history,
                iconRes = R.drawable.ic_history
            )
        )

        val q = libraryQuery.lowercase()
        val items = mutableListOf<LibraryItem>()

        when (activeLibraryFilter) {
            LibraryFilter.ALL -> {
                items.addAll(smartCards.filter { q.isEmpty() || it.title.lowercase().contains(q) })
                val collections = sortCollections(
                    (cachedPlaylists + cachedAlbums + cachedArtists).distinctBy { it.browseId }
                ).filter { q.isEmpty() || it.title.lowercase().contains(q) || it.subtitle.lowercase().contains(q) }
                collections.forEach { items.add(LibraryItem.Collection(it)) }
            }

            LibraryFilter.PLAYLISTS -> {
                items.addAll(smartCards.filter { q.isEmpty() || it.title.lowercase().contains(q) })
                sortCollections(cachedPlaylists)
                    .filter { q.isEmpty() || it.title.lowercase().contains(q) }
                    .forEach { items.add(LibraryItem.Collection(it)) }
            }

            LibraryFilter.TRACKS -> {
                val combined = (cachedLikedSongs + cachedHistorySongs).distinctBy { it.videoId }
                sortSongs(combined)
                    .filter { q.isEmpty() || it.title.lowercase().contains(q) || it.artist.lowercase().contains(q) }
                    .forEach { items.add(LibraryItem.Song(it, favoriteUrls.contains(it.url))) }
            }

            LibraryFilter.ARTISTS -> {
                sortCollections(cachedArtists)
                    .filter { q.isEmpty() || it.title.lowercase().contains(q) }
                    .forEach { items.add(LibraryItem.Collection(it)) }
            }

            LibraryFilter.ALBUMS -> {
                sortCollections(cachedAlbums)
                    .filter { q.isEmpty() || it.title.lowercase().contains(q) }
                    .forEach { items.add(LibraryItem.Collection(it)) }
            }
        }

        libraryAdapter.submitList(items)
        if (items.isEmpty()) {
            tvLibraryStatus.text = when (activeLibraryFilter) {
                LibraryFilter.ARTISTS -> if (AccountPrefs.isLoggedIn()) "No library artists yet" else "Sign in with Google to sync Artists"
                LibraryFilter.ALBUMS -> if (AccountPrefs.isLoggedIn()) "No saved albums yet" else "Sign in with Google to sync Albums"
                LibraryFilter.TRACKS -> "Play or like tracks to see them here"
                else -> "Nothing matching \"$libraryQuery\""
            }
            tvLibraryStatus.visibility = View.VISIBLE
        } else {
            tvLibraryStatus.visibility = View.GONE
        }
    }

    /**
     * Feed order arriving from the database / YouTube is already "descending" for the date-based
     * modes (newest added, most recently played) and ascending for names, so the direction flag is
     * interpreted per key. Used to be applied to Name only, which made the ↓ toolbar button look
     * dead for Date added / Recently played.
     */
    private fun <T> applyLibraryOrder(list: List<T>, byName: (List<T>) -> List<T>): List<T> =
        when (librarySortMode) {
            SortMode.NAME -> if (librarySortDesc) byName(list).reversed() else byName(list)
            SortMode.DATE_ADDED, SortMode.RECENT -> if (librarySortDesc) list else list.reversed()
        }

    private fun sortCollections(list: List<BrowseCardItem>): List<BrowseCardItem> =
        applyLibraryOrder(list) { items -> items.sortedBy { it.title.lowercase() } }

    private fun sortSongs(list: List<SongItem>): List<SongItem> =
        applyLibraryOrder(list) { items -> items.sortedBy { it.title.lowercase() } }

    private fun updateLibraryToolbarUi() {
        tvLibrarySortLabel.text = librarySortMode.label
        btnLibrarySortDir.rotation = if (librarySortDesc) 180f else 0f
        btnLibraryViewToggle.setImageResource(
            if (libraryAdapter.isGridMode) R.drawable.ic_list_view else R.drawable.ic_grid_view
        )
    }

    private fun showLibrarySortDialog() {
        val modes = SortMode.entries
        val choices = modes.map { mode ->
            AppDialogs.Choice(
                id = mode.key,
                label = mode.label,
                desc = when (mode) {
                    SortMode.DATE_ADDED -> "Order by the moment a track or playlist entered your library"
                    SortMode.NAME -> "Alphabetical by title"
                    SortMode.RECENT -> "What you played last, on top"
                },
                iconRes = when (mode) {
                    SortMode.DATE_ADDED -> R.drawable.ic_history
                    SortMode.NAME -> R.drawable.ic_list_view
                    SortMode.RECENT -> R.drawable.ic_trending
                }
            )
        }
        val orderLabels = when (librarySortMode) {
            SortMode.NAME -> "A → Z" to "Z → A"
            SortMode.DATE_ADDED -> "Newest first" to "Oldest first"
            SortMode.RECENT -> "Most recent" to "Least recent"
        }
        AppDialogs.showChoice(
            activity = this,
            title = "Sort by",
            subtitle = "Applies to playlists, albums, artists and tracks",
            headerIconRes = R.drawable.ic_sort_arrow,
            choices = choices,
            selectedId = librarySortMode.key,
            footnote = "The ↓ icon on the Library bar flips the same order too.",
            orderDesc = librarySortDesc,
            orderLabels = orderLabels,
            onSelected = { choice ->
                val mode = SortMode.fromKey(choice.id)
                if (mode == librarySortMode) return@showChoice
                librarySortMode = mode
                AccountPrefs.librarySortMode = mode.key
                updateLibraryToolbarUi()
                renderLibraryItems()
                showLibrarySortDialog()
            },
            onOrderSelected = { descending ->
                if (descending == librarySortDesc) return@showChoice
                librarySortDesc = descending
                AccountPrefs.librarySortDesc = descending
                updateLibraryToolbarUi()
                renderLibraryItems()
            }
        )
    }

    private fun closeLibrarySearch() {
        librarySearchBar.visibility = View.GONE
        etLibrarySearch.setText("")
        libraryQuery = ""
        hideKeyboard()
        renderLibraryItems()
    }

    private fun showCreatePlaylistDialog() {
        AppDialogs.showNewPlaylist(
            activity = this,
            onAccount = SonicPulseEngine.canSyncAccount(),
            presetName = ""
        ) { title ->
            createPlaylistNamed(title)
        }
    }

    /** Creates on the YouTube Music account when possible, otherwise in the local database. */
    private fun createPlaylistNamed(title: String, then: ((BrowseCardItem) -> Unit)? = null) {
        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                if (SonicPulseEngine.canSyncAccount()) {
                    val remoteId = runCatching { SonicPulseEngine.createRemotePlaylist(title) }
                        .getOrNull()?.getOrNull()
                    if (remoteId != null) {
                        Result.success(
                            BrowseCardItem(
                                browseId = "VL$remoteId",
                                title = title,
                                subtitle = "YouTube Music Playlist",
                                thumbnailUrl = null
                            )
                        )
                    } else {
                        Result.success(libraryDb.createLocalPlaylist(title))
                    }
                } else {
                    Result.success(libraryDb.createLocalPlaylist(title))
                }
            }
            val created = outcome.getOrNull()
            if (created == null) {
                Toast.makeText(this@MainActivity, "Could not create the playlist", Toast.LENGTH_LONG).show()
                return@launch
            }
            val onAccount = !created.browseId.startsWith("LOCAL_PL_")
            cachedPlaylists = (listOf(created) + cachedPlaylists).distinctBy { it.browseId }
            renderLibraryItems()
            Toast.makeText(
                this@MainActivity,
                if (onAccount) "Created \"$title\" on YouTube Music" else "Created \"$title\"",
                Toast.LENGTH_SHORT
            ).show()
            then?.invoke(created)
        }
    }

    // ---- SMART LIBRARY & COLLECTION BOTTOM SHEETS ----

    private fun openSmartLibrarySheet(smartId: SmartLibraryId) {
        if (smartId == SmartLibraryId.DOWNLOADED) {
            startActivity(Intent(this, com.sonicpulse.music.ui.DownloadsActivity::class.java))
            return
        }
        val title = when (smartId) {
            SmartLibraryId.LIKED -> "Liked Songs"
            SmartLibraryId.DOWNLOADED -> "Downloaded"
            SmartLibraryId.CACHED -> "Cached Offline"
            SmartLibraryId.TOP_100 -> "My Top 100"
            SmartLibraryId.HISTORY -> "Listening History"
        }
        val dialog = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.surface_dark))
            setPadding(0, 28, 0, 24)
        }
        val header = TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 19f
            setPadding(44, 6, 44, 16)
        }
        root.addView(header)

        val progress = ProgressBar(this).apply {
            isIndeterminate = true
            setPadding(0, 32, 0, 32)
        }
        root.addView(progress)

        val status = TextView(this).apply {
            setTextColor(getColor(R.color.text_secondary))
            textSize = 14f
            setPadding(44, 24, 44, 24)
            visibility = View.GONE
        }
        root.addView(status)

        val rv = RecyclerView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.62f).toInt()
            )
            layoutManager = LinearLayoutManager(this@MainActivity)
            visibility = View.GONE
        }
        val sheetAdapter = SongAdapter(
            onClick = { songs, idx ->
                playQueue(songs, idx)
                dialog.dismiss()
            },
            onFavoriteClick = { song -> toggleFavorite(song) }
        )
        rv.adapter = sheetAdapter
        root.addView(rv)
        dialog.setContentView(root)
        dialog.show()

        lifecycleScope.launch {
            val songs = withContext(Dispatchers.IO) {
                when (smartId) {
                    SmartLibraryId.LIKED -> {
                        if (AccountPrefs.isLoggedIn()) {
                            val remote = runCatching { SonicPulseEngine.getLikedSongs() }.getOrDefault(emptyList())
                            if (remote.isNotEmpty()) libraryDb.upsertRemoteLikedSongs(remote)
                        }
                        libraryDb.getFavorites()
                    }
                    SmartLibraryId.DOWNLOADED -> {
                        emptyList()
                    }
                    SmartLibraryId.CACHED -> {
                        libraryDb.getSongsByVideoIds(DirectAudioCache.getCachedVideoIds())
                    }
                    SmartLibraryId.TOP_100 -> {
                        libraryDb.getTopPlayedSongs(100)
                    }
                    SmartLibraryId.HISTORY -> {
                        if (AccountPrefs.isLoggedIn()) {
                            val remote = runCatching { SonicPulseEngine.getRemoteHistory() }.getOrDefault(emptyList())
                            if (remote.isNotEmpty()) libraryDb.mergeRemoteHistory(remote)
                        }
                        libraryDb.getHistory()
                    }
                }
            }
            progress.visibility = View.GONE
            if (songs.isEmpty()) {
                status.text = "No tracks in $title yet."
                status.visibility = View.VISIBLE
            } else {
                rv.visibility = View.VISIBLE
                sheetAdapter.submitSongs(songs, favoriteUrls)
            }
        }
    }

    /**
     * Full playlist / album sheet, modelled on the YouTube Music player page: artwork + title +
     * meta line up top, then Play / Shuffle, then the track list. Both the queue buttons and every
     * row work, so any playlist or album can be played start-to-finish or from a single track.
     */
    /** Filters a playlist as the user types; the pages past the first are fetched on first use. */
    private fun watchPlaylistSearch(
        field: EditText,
        card: BrowseCardItem,
        firstPage: List<SongItem>,
        show: (List<SongItem>) -> Unit
    ) {
        var songs = firstPage
        var loadedAll = card.browseId.startsWith("LOCAL_PL_")
        fun apply() {
            val query = field.text.toString().trim()
            show(songs.filter { it.title.contains(query, true) || it.artist.contains(query, true) })
        }
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                apply()
                if (loadedAll || s.isNullOrBlank()) return
                loadedAll = true
                lifecycleScope.launch {
                    val all = runCatching {
                        SonicPulseEngine.getAllCollectionSongs(card.browseId, card.thumbnailUrl)
                    }.getOrNull()
                    if (all != null && all.size > songs.size) {
                        songs = all
                        apply()
                    }
                }
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
    }

    private fun openCollectionSheet(card: BrowseCardItem) {
        if (card.isArtist && card.browseId.startsWith("UC")) {
            startActivity(ArtistActivity.intent(this, card.browseId, card.title))
            return
        }
        val dialog = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.surface_dark))
            setPadding(dp(20), dp(12), dp(20), dp(20))
        }
        root.addView(
            View(this).apply {
                background = GradientDrawable().apply {
                    cornerRadius = dp(3).toFloat()
                    setColor(getColor(R.color.text_muted))
                }
            },
            LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(16)
            }
        )

        // ---- Hero ----
        val metaView = TextView(this).apply {
            setTextColor(getColor(R.color.text_muted))
            textSize = 12f
            letterSpacing = 0.04f
            setPadding(0, dp(5), 0, 0)
            visibility = View.GONE
        }
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val art = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(getColor(R.color.surface_elevated))
            }
        }
        if (card.thumbnailUrl.isNullOrBlank()) {
            art.visibility = View.GONE
        } else {
            hero.addView(art, LinearLayout.LayoutParams(dp(92), dp(92)))
            art.load(card.thumbnailUrl) {
                size(240, 240)
                crossfade(false)
                transformations(RoundedCornersTransformation(16f))
                placeholder(R.drawable.bg_rounded)
                error(R.drawable.bg_rounded)
            }
        }
        hero.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(this@MainActivity).apply {
                    text = card.title
                    setTextColor(getColor(R.color.text_primary))
                    textSize = 20f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                addView(TextView(this@MainActivity).apply {
                    text = card.subtitle.ifBlank { "YouTube Music" }
                    setTextColor(getColor(R.color.text_secondary))
                    textSize = 13f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setPadding(0, dp(4), 0, 0)
                })
                addView(metaView)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = if (card.thumbnailUrl.isNullOrBlank()) 0 else dp(16)
            }
        )
        root.addView(hero)

        // ---- Actions ----
        var loadedSongs: List<SongItem> = emptyList()
        val playAll = TextView(this).apply {
            text = "Play"
            setTextColor(getColor(R.color.accent_on_pill))
            textSize = 14.5f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_btn_solid)
            isClickable = true
            alpha = 0.45f
            setPadding(dp(26), dp(13), dp(26), dp(13))
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_play, 0, 0, 0)
            compoundDrawablePadding = dp(6)
        }
        val shuffleBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_shuffle)
            ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(getColor(R.color.text_primary)))
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_glass_circle)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            isClickable = true
            alpha = 0.45f
        }
        val closeBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(getColor(R.color.text_secondary)))
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_glass_circle)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            isClickable = true
            setOnClickListener { dialog.dismiss() }
        }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(playAll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(
                shuffleBtn,
                LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginStart = dp(10) }
            )
            addView(
                closeBtn,
                LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginStart = dp(10) }
            )
        }
        root.addView(actions, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(16) })

        val downloadAll = TextView(this).apply {
            setTextColor(getColor(R.color.text_primary))
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_btn_outline)
            setPadding(dp(22), dp(12), dp(22), dp(12))
            compoundDrawablePadding = dp(8)
            androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(
                this, ColorStateList.valueOf(getColor(R.color.text_primary))
            )
            visibility = View.GONE
        }
        root.addView(downloadAll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })

        val progress = ProgressBar(this).apply {
            isIndeterminate = true
            setPadding(0, dp(26), 0, dp(26))
        }
        root.addView(progress)

        val status = TextView(this).apply {
            setTextColor(getColor(R.color.text_secondary))
            textSize = 14f
            setPadding(0, dp(14), 0, dp(14))
            visibility = View.GONE
        }
        root.addView(status)

        val findInList = EditText(this).apply {
            hint = "Search in ${if (card.isAlbum) "album" else "playlist"}"
            setTextColor(getColor(R.color.text_primary))
            setHintTextColor(getColor(R.color.text_muted))
            textSize = 14f
            maxLines = 1
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_glass_search)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            visibility = View.GONE
        }
        root.addView(findInList, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })

        val rv = RecyclerView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.52f).toInt()
            ).also { it.topMargin = dp(6) }
            layoutManager = LinearLayoutManager(this@MainActivity)
            clipToPadding = false
            visibility = View.GONE
        }
        val sheetAdapter = SongAdapter(
            onClick = { songs, idx ->
                playQueue(songs, idx)
                dialog.dismiss()
            },
            onFavoriteClick = { song -> toggleFavorite(song) }
        )
        rv.adapter = sheetAdapter
        root.addView(rv)

        fun enableControls(songs: List<SongItem>) {
            loadedSongs = songs
            val ready = songs.isNotEmpty()
            playAll.alpha = if (ready) 1f else 0.45f
            shuffleBtn.alpha = if (ready) 1f else 0.45f
        }
        playAll.setOnClickListener {
            if (loadedSongs.isNotEmpty()) {
                playQueue(loadedSongs, 0)
                dialog.dismiss()
            }
        }
        shuffleBtn.setOnClickListener {
            if (loadedSongs.isNotEmpty()) {
                playQueue(loadedSongs.shuffled(), 0)
                dialog.dismiss()
            }
        }

        dialog.setContentView(root)
        runCatching {
            dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
            dialog.behavior.skipCollapsed = true
        }
        dialog.show()

        lifecycleScope.launch {
            runCatching {
                if (card.browseId.startsWith("LOCAL_PL_")) {
                    withContext(Dispatchers.IO) { libraryDb.getLocalPlaylistSongs(card.browseId) }
                } else {
                    SonicPulseEngine.getCollectionSongs(
                        browseId = card.browseId,
                        fallbackThumbnailUrl = card.thumbnailUrl
                    )
                }
            }.onSuccess { songs ->
                progress.visibility = View.GONE
                if (songs.isEmpty()) {
                    status.text = "No tracks found in ${card.title}"
                    status.visibility = View.VISIBLE
                } else {
                    rv.visibility = View.VISIBLE
                    sheetAdapter.submitSongs(songs, favoriteUrls)
                    metaView.text = "${songs.size} songs" + when {
                        card.isAlbum -> " • Album"
                        card.isArtist -> " • Artist"
                        else -> " • Playlist"
                    }
                    metaView.visibility = View.VISIBLE
                    enableControls(songs)
                    downloadAll.visibility = View.VISIBLE
                    findInList.visibility = View.VISIBLE
                    watchPlaylistSearch(findInList, card, songs) { found ->
                        sheetAdapter.submitSongs(found, favoriteUrls)
                    }
                    val watcher = CollectionDownload.attach(this@MainActivity, lifecycleScope, downloadAll, songs) {
                        if (card.browseId.startsWith("LOCAL_PL_")) songs
                        else SonicPulseEngine.getAllCollectionSongs(card.browseId, card.thumbnailUrl)
                    }
                    if (dialog.isShowing) dialog.setOnDismissListener { watcher.cancel() } else watcher.cancel()
                }
            }.onFailure { err ->
                progress.visibility = View.GONE
                status.text = "Could not load tracks: ${err.localizedMessage}"
                status.visibility = View.VISIBLE
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // ---- ACCOUNT ----

    private fun updateAccountAvatars() {
        val avatarUrl = AccountPrefs.accountAvatarUrl
        val isSignedIn = AccountPrefs.isLoggedIn()
        listOf(btnHomeAccount, btnLibraryAccount).forEach { view ->
            if (isSignedIn && avatarUrl.isNotBlank()) {
                view.setPadding(0, 0, 0, 0)
                view.load(avatarUrl) {
                    size(96, 96)
                    crossfade(false)
                    transformations(CircleCropTransformation())
                    placeholder(R.drawable.ic_account)
                    error(R.drawable.ic_account)
                }
            } else {
                val pad = (5 * resources.displayMetrics.density).toInt()
                view.setPadding(pad, pad, pad, pad)
                view.setImageResource(R.drawable.ic_account)
            }
        }
    }

    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    private fun qualityLabel(quality: AudioQuality): String = when (quality) {
        AudioQuality.AUTO -> "Auto"
        AudioQuality.LOW -> "Data saver"
        AudioQuality.HIGH -> "High"
        AudioQuality.MP4 -> "MP4 / AAC"
    }

    /**
     * Rich account sheet: identity card with avatar, what is actually syncing, the live cache and
     * quality preferences (tap either row to jump into Settings), plus Sync / Sign out actions.
     */
    private fun showAccountDialog() {
        val sheet = LayoutInflater.from(this).inflate(R.layout.dialog_account, null, false)
        val dialog = AlertDialog.Builder(this).setView(sheet).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val loggedIn = AccountPrefs.isLoggedIn()
        val identityBlock = sheet.findViewById<LinearLayout>(R.id.accountIdentityBlock)
        val guestBlock = sheet.findViewById<LinearLayout>(R.id.guestBlock)
        val actionsLinked = sheet.findViewById<LinearLayout>(R.id.accountActions)
        val actionsGuest = sheet.findViewById<LinearLayout>(R.id.guestActions)
        val avatar = sheet.findViewById<ImageView>(R.id.ivAccountAvatar)
        val badge = sheet.findViewById<TextView>(R.id.tvAccountBadge)
        val syncValue = sheet.findViewById<TextView>(R.id.tvAccountSyncValue)
        val footnote = sheet.findViewById<TextView>(R.id.tvAccountFootnote)

        if (loggedIn) {
            identityBlock.visibility = View.VISIBLE
            guestBlock.visibility = View.GONE
            actionsLinked.visibility = View.VISIBLE
            actionsGuest.visibility = View.GONE

            sheet.findViewById<TextView>(R.id.tvAccountName).text =
                AccountPrefs.accountName.ifBlank { "Google Account Connected" }
            val handle = sheet.findViewById<TextView>(R.id.tvAccountHandle)
            handle.text = AccountPrefs.accountHandle
            handle.visibility = if (AccountPrefs.accountHandle.isNotBlank()) View.VISIBLE else View.GONE
            val email = sheet.findViewById<TextView>(R.id.tvAccountEmail)
            email.text = AccountPrefs.accountEmail
            email.visibility = if (AccountPrefs.accountEmail.isNotBlank()) View.VISIBLE else View.GONE
            badge.text = "LINKED"
            syncValue.text = "Likes · History · Playlists"

            val avatarUrl = AccountPrefs.accountAvatarUrl
            if (avatarUrl.isNotBlank()) {
                avatar.setPadding(0, 0, 0, 0)
                // Photo avatars must not inherit the placeholder's monochrome tint.
                ImageViewCompat.setImageTintList(avatar, null)
                avatar.load(avatarUrl) {
                    size(140, 140)
                    crossfade(false)
                    transformations(CircleCropTransformation())
                    placeholder(R.drawable.ic_account)
                    error(R.drawable.ic_account)
                }
            }
        } else {
            identityBlock.visibility = View.GONE
            guestBlock.visibility = View.VISIBLE
            actionsLinked.visibility = View.GONE
            actionsGuest.visibility = View.VISIBLE
            syncValue.text = "Local only — sign in to sync"
        }

        val cacheMb = AccountPrefs.audioCacheMaxBytes / (1024L * 1024L)
        sheet.findViewById<TextView>(R.id.tvAccountCacheValue).text =
            if (cacheMb <= 0L) "Off" else "${cacheMb} MB"
        sheet.findViewById<TextView>(R.id.tvAccountQualityValue).text =
            qualityLabel(AccountPrefs.audioQuality)
        footnote.text = if (AccountPrefs.resumeLastTrack) {
            "Cookies stay on this device · last track resumes after a force-stop"
        } else {
            "Cookies stay on this device · resume is turned off in Settings"
        }

        fun dismissSheet() = dialog.dismiss()

        sheet.findViewById<ImageButton>(R.id.btnAccountClose).setOnClickListener { dismissSheet() }
        sheet.findViewById<TextView>(R.id.btnAccountDismiss).setOnClickListener { dismissSheet() }
        sheet.findViewById<TextView>(R.id.btnAccountGuestDismiss).setOnClickListener { dismissSheet() }
        sheet.findViewById<TextView>(R.id.btnAccountSignIn).setOnClickListener {
            dismissSheet()
            loginLauncher.launch(Intent(this, LoginActivity::class.java))
        }
        sheet.findViewById<TextView>(R.id.btnAccountSync).setOnClickListener {
            dismissSheet()
            activeHomeChipIndex = -1
            remoteLibrarySynced = false
            loadHomeFeed(force = true)
            syncGoogleAccountInBackground()
            Toast.makeText(this, "Syncing YouTube Music account...", Toast.LENGTH_SHORT).show()
        }
        sheet.findViewById<TextView>(R.id.btnAccountSignOut).setOnClickListener {
            dismissSheet()
            lifecycleScope.launch {
                AuthManager.signOut()
                remoteSearchEntries = emptyList()
                cachedAlbums = emptyList()
                cachedArtists = emptyList()
                remoteLibrarySynced = false
                updateAccountAvatars()
                activeHomeChipIndex = -1
                loadHomeFeed(force = true)
                if (currentTab == MainTab.LIBRARY) loadLibraryTab(forceRemote = false)
                Toast.makeText(this@MainActivity, "Signed out", Toast.LENGTH_SHORT).show()
            }
        }
        sheet.findViewById<View>(R.id.btnAccountCacheRow).setOnClickListener {
            dismissSheet()
            openSettings()
        }
        sheet.findViewById<View>(R.id.btnAccountQualityRow).setOnClickListener {
            dismissSheet()
            openSettings()
        }

        dialog.show()
        val metrics = resources.displayMetrics
        val maxWidth = (400 * metrics.density).toInt()
        val desired = (metrics.widthPixels - 40 * metrics.density).toInt().coerceAtMost(maxWidth)
        dialog.window?.setLayout(desired, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    // ---- PLAYBACK & BIDIRECTIONAL FAVORITE SYNC ----

    private fun refreshFavoriteUrls() {
        lifecycleScope.launch {
            favoriteUrls = withContext(Dispatchers.IO) { libraryDb.getFavoriteUrls() }
            metroSearchAdapter.updateFavorites(favoriteUrls)
            if (currentTab == MainTab.LIBRARY) {
                cachedLikedSongs = withContext(Dispatchers.IO) { libraryDb.getFavorites() }
                renderLibraryItems()
            }
        }
    }

    private fun toggleFavorite(song: SongItem) {
        lifecycleScope.launch {
            val isNowFav = withContext(Dispatchers.IO) { libraryDb.toggleFavorite(song) }
            favoriteUrls = if (isNowFav) favoriteUrls + song.url else favoriteUrls - song.url
            metroSearchAdapter.updateFavorites(favoriteUrls)
            if (currentTab == MainTab.LIBRARY) {
                cachedLikedSongs = withContext(Dispatchers.IO) { libraryDb.getFavorites() }
                renderLibraryItems()
            }
            mediaController?.sendCustomCommand(PlaybackService.CMD_REFRESH_CONTROLS, Bundle.EMPTY)

            // Sync Like/Unlike bidirectionally to YouTube Music!
            launch(Dispatchers.IO) {
                runCatching { SonicPulseEngine.syncLikeToYouTube(song.videoId, isNowFav) }
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun playQueue(songs: List<SongItem>, startIndex: Int) {
        val controller = mediaController ?: run {
            Toast.makeText(this, "Player starting...", Toast.LENGTH_SHORT).show()
            return
        }
        if (songs.isEmpty()) return
        // Callers normally pass a valid row index; guard stale adapter clicks after a
        // feed refresh so the player cannot silently start a different track.
        val queueStartIndex = startIndex.coerceIn(songs.indices)
        lastPlaybackError = null
        val mediaItems = songs.map { item ->
            val extras = Bundle().apply {
                putLong("durationSec", item.durationSec)
            }
            val metadata = MediaMetadata.Builder()
                .setTitle(item.title)
                .setArtist(item.artist)
                .setExtras(extras)
                .apply {
                    item.thumbnailUrl?.let { setArtworkUri(Uri.parse(it)) }
                }
                .build()

            MediaItem.Builder()
                .setMediaId(item.url)
                .setUri(item.url)
                .setMediaMetadata(metadata)
                .build()
        }

        setDockCollapsed(false)
        if (miniPlayer.visibility != View.VISIBLE) {
            miniPlayer.alpha = 0f
            miniPlayer.translationY = 40f
            miniPlayer.visibility = View.VISIBLE
            miniPlayer.animate().alpha(1f).translationY(0f).setDuration(220).start()
        }
        progressBar.visibility = View.VISIBLE
        // Clear any previous queue's pending radio continuation before installing this queue.
        // The service also invalidates it on MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED.
        controller.sendCustomCommand(PlaybackService.CMD_RESET_RADIO_STATE, Bundle.EMPTY)
        controller.setMediaItems(mediaItems, queueStartIndex, 0L)
        controller.prepare()
        controller.play()
        syncMiniPlayerMetadata()
    }

    // ================= FLOATING GLASS DOCK =================

    private fun bindNavTab(rootId: Int, iconRes: Int, label: String): NavTab {
        val root = findViewById<LinearLayout>(rootId)
        return NavTab(
            root = root,
            iconBox = root.findViewById(R.id.flNavIcon),
            icon = root.findViewById(R.id.ivNavIcon),
            label = root.findViewById(R.id.tvNavLabel)
        ).also {
            it.icon.setImageResource(iconRes)
            it.label.text = label
        }
    }

    private fun setupBottomNavActions() {
        // The docked player mirrors the expanded pill; performClick() keeps one code path.
        miniDock.setOnClickListener { openNowPlaying() }
        btnDockPlayPause.setOnClickListener { btnMiniPlayPause.performClick() }
        btnDockNext.setOnClickListener { btnMiniNext.performClick() }
        btnDockSearch.setOnClickListener {
            if (currentTab == MainTab.SEARCH) {
                etSearch.requestFocus()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(etSearch, InputMethodManager.SHOW_IMPLICIT)
            } else {
                switchTab(MainTab.SEARCH)
            }
        }
        flDockTab.setOnClickListener {
            setDockCollapsed(false)
            scrollCurrentTabToTop()
        }
    }

    private fun onNavTabTapped(tab: MainTab) {
        if (currentTab == tab) {
            // Second tap on the active tab: back to the top, like the reference app.
            setDockCollapsed(false)
            scrollCurrentTabToTop()
            return
        }
        switchTab(tab)
    }

    private fun renderNavSelection() {
        navTabs.forEach { (tab, item) ->
            val selected = tab == currentTab
            item.iconBox.setBackgroundResource(
                if (selected) R.drawable.bg_nav_indicator else android.R.color.transparent
            )
            val color = if (selected) MetroSearchAdapter.TEXT else MetroSearchAdapter.MUTED
            ImageViewCompat.setImageTintList(item.icon, ColorStateList.valueOf(color))
            item.label.setTextColor(if (selected) MetroSearchAdapter.CORAL else color)
            item.label.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            item.iconBox.backgroundTintList =
                if (selected) ColorStateList.valueOf(AppTint.scheme.pill) else null
        }
    }

    private fun updateDockTabIcon() {
        ivDockTab.setImageResource(
            when (currentTab) {
                MainTab.HOME -> R.drawable.ic_home
                MainTab.EFFECTS -> R.drawable.ic_tune
                MainTab.SEARCH -> R.drawable.ic_search
                MainTab.LIBRARY -> R.drawable.ic_library
            }
        )
    }

    private fun scrollCurrentTabToTop() {
        val rv = when (currentTab) {
            MainTab.HOME -> rvHomeFeed
            // The sound tab scrolls a ScrollView, so it cannot share the recycler path below.
            MainTab.EFFECTS -> {
                soundTab?.smoothScrollTo(0, 0)
                return
            }
            MainTab.SEARCH ->
                if (rvSearchResults.visibility == View.VISIBLE) rvSearchResults else rvRecentSearches
            MainTab.LIBRARY -> rvLibrary
        }
        val offset = rv.computeVerticalScrollOffset()
        if (offset > 0) rv.smoothScrollBy(0, -offset)
    }

    /**
     * Scrolling down parks the tab pill out of the way and slides the compact player into its
     * slot; scrolling up reverses it. Only meaningful while something is loaded, otherwise the
     * tabs stay put (hiding them would leave a dead strip).
     */
    private fun setDockCollapsed(collapsed: Boolean) {
        val hasTrack = mediaController?.currentMediaItem != null
        if (!hasTrack) {
            dockCollapsed = false
            navBar.visibility = View.VISIBLE
            navBar.alpha = 1f
            navBar.translationY = 0f
            miniDock.visibility = View.INVISIBLE
            miniDock.alpha = 0f
            positionRecognizeButton(animate = false)
            return
        }
        if (dockCollapsed == collapsed) return
        dockCollapsed = collapsed
        positionRecognizeButton(animate = true)

        val duration = 210L
        val slide = 72f * resources.displayMetrics.density
        if (collapsed) {
            miniDock.alpha = 0f
            miniDock.translationY = slide
            miniDock.visibility = View.VISIBLE
            miniDock.animate().alpha(1f).translationY(0f).setDuration(duration).start()
            navBar.animate().alpha(0f).translationY(slide * 0.45f).setDuration(duration)
                .withEndAction { if (dockCollapsed) navBar.visibility = View.INVISIBLE }.start()
            miniPlayer.animate().alpha(0f).translationY(slide).setDuration(duration)
                .withEndAction { if (dockCollapsed) miniPlayer.visibility = View.GONE }.start()
        } else {
            navBar.visibility = View.VISIBLE
            navBar.alpha = 0f
            navBar.translationY = slide * 0.45f
            navBar.animate().alpha(1f).translationY(0f).setDuration(duration).start()
            miniPlayer.visibility = View.VISIBLE
            miniPlayer.alpha = 0f
            miniPlayer.translationY = slide
            miniPlayer.animate().alpha(1f).translationY(0f).setDuration(duration).start()
            miniDock.animate().alpha(0f).translationY(slide).setDuration(duration)
                .withEndAction { if (!dockCollapsed) miniDock.visibility = View.INVISIBLE }.start()
        }
    }

    private val dockScrollListener = object : RecyclerView.OnScrollListener() {
        private var accumulated = 0

        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
            if (dy == 0) return
            val playerVisible = miniPlayer.visibility == View.VISIBLE ||
                miniDock.visibility == View.VISIBLE
            if (!playerVisible) return
            if ((dy > 0) != (accumulated > 0)) accumulated = 0
            accumulated += dy
            val threshold = (26 * resources.displayMetrics.density).toInt()
            if (accumulated >= threshold) {
                setDockCollapsed(true)
                accumulated = 0
            } else if (accumulated <= -threshold) {
                setDockCollapsed(false)
                accumulated = 0
            }
        }

        override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
            if (newState == RecyclerView.SCROLL_STATE_IDLE) accumulated = 0
        }
    }

    private fun installDockCollapse() {
        listOf(rvHomeFeed, rvSearchResults, rvRecentSearches, rvLibrary)
            .forEach { it.addOnScrollListener(dockScrollListener) }
    }

    // ================= EFFECTS TAB =================

    /**
     * Built the first time the tab is opened: it is a long view tree and a cold start should not pay
     * for it. Re-opening only re-reads [SoundState], so the widgets never drift from the audio chain.
     */
    private fun ensureSoundTab(): SoundTabView {
        // Its colours are fixed when built, so a new cover means building it again.
        var scrolled = 0
        soundTab?.let {
            if (it.scheme == AppTint.scheme) return it
            scrolled = it.scrollY
            effectContainer.removeView(it)
            soundTab = null
        }
        val view = SoundTabView(this).apply {
            onSoundChanged = { pushSoundState() }
            onDone = { switchTab(MainTab.HOME) }
        }
        effectContainer.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        soundTab = view
        if (scrolled > 0) view.post { view.scrollTo(0, scrolled) }
        return view
    }

    /**
     * Hands a change to the player. Tempo and pitch go over the controller; the EQ, tone and 8D knobs
     * are read straight out of [SoundState] by the audio processor on the playback thread, and the
     * custom command exists only so the service can step hardware offload out of the way.
     */
    private fun pushSoundState() {
        val controller = mediaController ?: return
        runCatching { controller.playbackParameters = SoundState.playbackParameters() }
        runCatching { controller.sendCustomCommand(PlaybackService.CMD_SET_SOUND, Bundle.EMPTY) }
    }

    // ================= TIME BASED GREETING =================

    /** "Good morning / afternoon / evening" + first name, refreshed whenever Home is shown. */

    private fun syncPlayIcons() {
        val c = mediaController
        val showPause = c != null && (c.isPlaying || (c.playWhenReady && c.playbackState == Player.STATE_BUFFERING))
        val icon = if (showPause) R.drawable.ic_pause else R.drawable.ic_play
        btnMiniPlayPause.setImageResource(icon)
        btnDockPlayPause.setImageResource(icon)
    }

    /** The recognise button floating above the players on the home tab. */
    private fun setupRecognizeButton() {
        btnRecognize = ImageView(this).apply {
            setImageResource(R.drawable.ic_mic)
            setColorFilter(MetroSearchAdapter.ON_CORAL)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(0xFFFF7561.toInt())
            }
            elevation = dp(14).toFloat()
            contentDescription = "Recognise a song"
            setOnClickListener { startRecognition() }
        }
        (homeContainer.parent as android.widget.FrameLayout).addView(
            btnRecognize,
            android.widget.FrameLayout.LayoutParams(dp(56), dp(56), android.view.Gravity.BOTTOM or android.view.Gravity.END)
                .apply { setMargins(0, 0, dp(20), dp(150)) }
        )
    }

    private fun playSurprise(item: Any) {
        when (item) {
            is SongItem -> playQueue(listOf(item), 0)
            is BrowseCardItem -> lifecycleScope.launch {
                val song = runCatching { SonicPulseEngine.getCollectionSongs(item.browseId, item.thumbnailUrl) }
                    .getOrNull()?.randomOrNull()
                if (song != null && !item.isArtist) playQueue(listOf(song), 0) else openCollectionSheet(item)
            }
        }
    }

    // ---- YOUTUBE / YOUTUBE MUSIC LINKS ----

    private var pendingLink: android.net.Uri? = null

    private fun takeLink(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        // A relaunch from Recents repeats the old intent; it must not play the link again.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) pendingLink = intent.data
        intent.data = null
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeLink(intent)
        openPendingLink()
    }

    private fun openPendingLink() {
        if (mediaController == null) return
        val uri = pendingLink ?: return
        pendingLink = null

        val path = uri.pathSegments.orEmpty()
        val first = path.firstOrNull().orEmpty()
        val list = uri.getQueryParameter("list")?.takeIf { it.isNotBlank() }
        val videoId = uri.getQueryParameter("v")
            ?: if (uri.host?.endsWith("youtu.be") == true) first
            else if (first == "shorts" || first == "live") path.getOrNull(1) else null

        fun card(id: String) = BrowseCardItem(
            browseId = id,
            title = if (id.startsWith("MPRE")) "Album" else "Playlist",
            subtitle = "",
            thumbnailUrl = null,
            isAlbum = id.startsWith("MPRE")
        )

        when {
            !videoId.isNullOrBlank() -> playLink(videoId, list)
            first == "playlist" && list != null -> openCollectionSheet(card(list))
            (first == "channel" || first == "browse") && path.size > 1 -> {
                val id = path[1]
                if (id.startsWith("UC")) startActivity(ArtistActivity.intent(this, id, ""))
                else openCollectionSheet(card(id))
            }
            first == "search" -> uri.getQueryParameter("q")?.let { query ->
                switchTab(MainTab.SEARCH)
                typeInSearch(query)
                executeSearch(query, recordHistory = true)
            }
            else -> Toast.makeText(this, "This link isn't supported", Toast.LENGTH_SHORT).show()
        }
    }

    private fun playLink(videoId: String, list: String?) {
        progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val playlist = if (list != null && !list.startsWith("RD")) {
                runCatching { SonicPulseEngine.getCollectionSongs(list) }.getOrDefault(emptyList())
            } else emptyList()
            val inList = playlist.indexOfFirst { it.videoId == videoId }
            val songs = if (inList >= 0) playlist else {
                runCatching { SonicPulseEngine.getRadioQueue(videoId = videoId, playlistId = list).songs }
                    .getOrDefault(emptyList())
            }
            progressBar.visibility = View.GONE
            val index = songs.indexOfFirst { it.videoId == videoId }
            if (index >= 0) {
                playQueue(songs, index)
            } else {
                playQueue(listOf(SongItem.fromVideoId(videoId, "YouTube", "", null, 0L)), 0)
            }
            openNowPlaying()
        }
    }

    private fun startRecognition() {
        // Our own playback would drown out what is being identified.
        resumeAfterRecognition = mediaController?.isPlaying == true
        mediaController?.pause()
        recognitionLauncher.launch(Intent(this, RecognitionActivity::class.java))
    }

    /**
     * The button's margin suits the tall dock (tabs plus mini player). It slides down by however
     * much shorter the dock currently is, and back up when the dock grows again.
     */
    private fun positionRecognizeButton(animate: Boolean) {
        if (!::btnRecognize.isInitialized) return
        val drop = when {
            mediaController?.currentMediaItem == null -> 70
            dockCollapsed -> 68
            else -> 0
        }
        val target = dp(drop).toFloat()
        btnRecognize.animate().cancel()
        if (animate) btnRecognize.animate().translationY(target).setDuration(210).start()
        else btnRecognize.translationY = target
    }

    private fun playPendingRecognition() {
        if (mediaController == null) return
        val song = pendingRecognizedSong
        if (song != null) playQueue(listOf(song), 0) else if (resumeAfterRecognition) mediaController?.play()
        pendingRecognizedSong = null
        resumeAfterRecognition = false
    }

    private fun markHomeNowPlaying() {
        HomeNowPlaying.url = mediaController?.currentMediaItem?.mediaId
        HomeNowPlaying.paint(rvHomeFeed)
        homePages.refreshNowPlaying()
    }

    private fun syncMiniPlayerWithController() {
        val controller = mediaController ?: return
        markHomeNowPlaying()
        positionRecognizeButton(animate = false)
        if (controller.currentMediaItem == null) {
            dockCollapsed = false
            miniPlayer.visibility = View.GONE
            miniPlayer.alpha = 1f
            miniPlayer.translationY = 0f
            miniDock.visibility = View.INVISIBLE
            miniDock.alpha = 0f
            navBar.visibility = View.VISIBLE
            navBar.alpha = 1f
            navBar.translationY = 0f
            positionRecognizeButton(animate = false)
            return
        }
        if (!dockCollapsed) miniPlayer.visibility = View.VISIBLE
        syncMiniPlayerMetadata()
        syncPlayIcons()
        progressBar.visibility = if (controller.playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
    }

    private fun syncMiniPlayerMetadata() {
        val controller = mediaController ?: return
        if (controller.currentMediaItem == null) {
            miniPlayer.visibility = View.GONE
            return
        }
        miniPlayer.visibility = View.VISIBLE
        val md = controller.mediaMetadata
        tvMiniTitle.text = md.title ?: ""
        tvMiniArtist.text = md.artist ?: ""
        tvMiniTitle.startMarqueeOnOverflow()
        tvMiniArtist.startMarqueeOnOverflow()
        val vid = controller.currentMediaItem?.mediaId?.let { SongItem.extractVideoId(it) }.orEmpty()
        val thumbUrl = md.artworkUri?.toString()?.takeIf { it.isNotBlank() }
            ?: if (vid.length == 11) "https://i.ytimg.com/vi/$vid/hqdefault.jpg" else null
        ivMiniThumb.load(thumbUrl) {
            size(128, 128)
            crossfade(false)
            transformations(CircleCropTransformation())
            allowHardware(false) // Palette reads the pixels.
            listener(onSuccess = { _, result -> tintFrom(result.drawable, thumbUrl) })
            placeholder(R.drawable.bg_rounded)
            error(R.drawable.bg_rounded)
        }
        // The docked pill mirrors the same artwork/labels so the cross-fade shows no stale text.
        tvDockTitle.text = md.title ?: ""
        tvDockArtist.text = md.artist ?: ""
        tvDockTitle.startMarqueeOnOverflow()
        tvDockArtist.startMarqueeOnOverflow()
        ivDockThumb.load(thumbUrl) {
            size(112, 112)
            crossfade(false)
            transformations(RoundedCornersTransformation(12f))
            placeholder(R.drawable.bg_rounded)
            error(R.drawable.bg_rounded)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        currentFocus?.windowToken?.let { imm.hideSoftInputFromWindow(it, 0) }
            ?: imm.hideSoftInputFromWindow(etSearch.windowToken, 0)
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}
