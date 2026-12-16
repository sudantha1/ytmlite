package com.sonicpulse.music

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import coil.transform.CircleCropTransformation
import coil.transform.RoundedCornersTransformation
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.common.util.concurrent.ListenableFuture
import com.sonicpulse.music.data.AccountPrefs
import com.sonicpulse.music.data.AuthManager
import com.sonicpulse.music.data.BrowseCardItem
import com.sonicpulse.music.data.HomeChip
import com.sonicpulse.music.data.LibraryDatabase
import com.sonicpulse.music.data.SearchFilterType
import com.sonicpulse.music.data.SearchResultItem
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.data.SonicPulseEngine
import com.sonicpulse.music.player.PlaybackService
import com.sonicpulse.music.ui.ChipAdapter
import com.sonicpulse.music.ui.HomeFeedAdapter
import com.sonicpulse.music.ui.LoginActivity
import com.sonicpulse.music.ui.NowPlayingActivity
import com.sonicpulse.music.ui.RecentSearchAdapter
import com.sonicpulse.music.ui.SearchResultAdapter
import com.sonicpulse.music.ui.SongAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private enum class MainTab { HOME, SEARCH, LIBRARY }
    private enum class LibraryFilter(val label: String) {
        FAVORITES("Favorites"),
        RECENT("Recently Played"),
        LIKED_YTM("Liked Songs"),
        PLAYLISTS_YTM("Playlists")
    }

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null
    private lateinit var libraryDb: LibraryDatabase

    private lateinit var progressBar: ProgressBar
    private lateinit var bottomNav: BottomNavigationView

    // Home views
    private lateinit var homeContainer: LinearLayout
    private lateinit var btnHomeHistory: ImageButton
    private lateinit var btnHomeAccount: ImageView
    private lateinit var rvHomeChips: RecyclerView
    private lateinit var tvHomeStatus: TextView
    private lateinit var rvHomeFeed: RecyclerView

    // Search views
    private lateinit var searchContainer: LinearLayout
    private lateinit var etSearch: EditText
    private lateinit var btnClearSearch: ImageButton
    private lateinit var rvSearchFilters: RecyclerView
    private lateinit var recentSearchesContainer: LinearLayout
    private lateinit var btnClearRecentSearches: TextView
    private lateinit var rvRecentSearches: RecyclerView
    private lateinit var tvSearchStatus: TextView
    private lateinit var rvSearchResults: RecyclerView

    // Library views
    private lateinit var libraryContainer: LinearLayout
    private lateinit var btnLibraryAccount: ImageView
    private lateinit var rvLibraryFilters: RecyclerView
    private lateinit var tvLibraryStatus: TextView
    private lateinit var rvLibrary: RecyclerView

    // Floating Pill Mini-Player
    private lateinit var miniPlayer: LinearLayout
    private lateinit var ivMiniThumb: ImageView
    private lateinit var tvMiniTitle: TextView
    private lateinit var tvMiniArtist: TextView
    private lateinit var btnMiniPrev: ImageButton
    private lateinit var btnMiniPlayPause: ImageButton
    private lateinit var btnMiniNext: ImageButton

    // Adapters
    private lateinit var homeChipAdapter: ChipAdapter
    private lateinit var homeFeedAdapter: HomeFeedAdapter
    private lateinit var searchFilterAdapter: ChipAdapter
    private lateinit var recentSearchAdapter: RecentSearchAdapter
    private lateinit var searchResultAdapter: SearchResultAdapter
    private lateinit var libraryFilterAdapter: ChipAdapter
    private lateinit var librarySongAdapter: SongAdapter
    private lateinit var libraryCollectionAdapter: SearchResultAdapter

    // State
    private var currentTab = MainTab.HOME
    private var favoriteUrls: Set<String> = emptySet()
    private var homeChips: List<HomeChip> = emptyList()
    private var activeHomeChipIndex = -1
    private var homeLoaded = false
    private var homeLoadJob: Job? = null

    private var activeSearchFilter = SearchFilterType.SONGS
    private var lastSearchQuery = ""
    private var searchJob: Job? = null

    private var libraryFilters: List<LibraryFilter> = listOf(LibraryFilter.FAVORITES, LibraryFilter.RECENT)
    private var activeLibraryFilter = LibraryFilter.FAVORITES
    private var libraryLoadJob: Job? = null

    private var lastPlaybackError: String? = null

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Handled by OS */ }

    private val loginLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        updateAccountAvatars()
        rebuildLibraryFilters()
        if (result.resultCode == RESULT_OK) {
            homeLoaded = false
            activeHomeChipIndex = -1
            loadHomeFeed(force = true)
            if (currentTab == MainTab.LIBRARY) loadLibraryTab()
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            btnMiniPlayPause.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            progressBar.visibility = if (playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
            if (playbackState == Player.STATE_READY) {
                lastPlaybackError = null
                syncMiniPlayerMetadata()
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            lastPlaybackError = null
            syncMiniPlayerMetadata()
            if (currentTab == MainTab.LIBRARY && activeLibraryFilter == LibraryFilter.RECENT) {
                lifecycleScope.launch {
                    delay(250L)
                    loadLibraryTab()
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
            btnMiniPlayPause.setImageResource(R.drawable.ic_play)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        AccountPrefs.init(this)
        SonicPulseEngine.init(this)
        libraryDb = LibraryDatabase.get(this)

        bindViews()
        findViewById<TextView>(R.id.tvVersion).text = "v${BuildConfig.VERSION_NAME}"

        requestNotificationPermissionIfNeeded()
        setupAdapters()
        setupListeners()
        refreshFavoriteUrls()
        updateAccountAvatars()
        rebuildLibraryFilters()
        loadHomeFeed(force = false)
    }

    override fun onStart() {
        super.onStart()
        val sessionToken = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, sessionToken).buildAsync()
        controllerFuture?.addListener({
            val controller = runCatching { controllerFuture?.get() }.getOrNull() ?: return@addListener
            mediaController = controller
            controller.addListener(playerListener)
            syncMiniPlayerWithController()
        }, ContextCompat.getMainExecutor(this))

        refreshFavoriteUrls()
        if (currentTab == MainTab.LIBRARY) {
            loadLibraryTab()
        }
    }

    override fun onStop() {
        mediaController?.removeListener(playerListener)
        mediaController = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onStop()
    }

    private fun bindViews() {
        progressBar = findViewById(R.id.progressBar)
        bottomNav = findViewById(R.id.bottomNav)

        homeContainer = findViewById(R.id.homeContainer)
        btnHomeHistory = findViewById(R.id.btnHomeHistory)
        btnHomeAccount = findViewById(R.id.btnHomeAccount)
        rvHomeChips = findViewById(R.id.rvHomeChips)
        tvHomeStatus = findViewById(R.id.tvHomeStatus)
        rvHomeFeed = findViewById(R.id.rvHomeFeed)

        searchContainer = findViewById(R.id.searchContainer)
        etSearch = findViewById(R.id.etSearch)
        btnClearSearch = findViewById(R.id.btnClearSearch)
        rvSearchFilters = findViewById(R.id.rvSearchFilters)
        recentSearchesContainer = findViewById(R.id.recentSearchesContainer)
        btnClearRecentSearches = findViewById(R.id.btnClearRecentSearches)
        rvRecentSearches = findViewById(R.id.rvRecentSearches)
        tvSearchStatus = findViewById(R.id.tvSearchStatus)
        rvSearchResults = findViewById(R.id.rvSearchResults)

        libraryContainer = findViewById(R.id.libraryContainer)
        btnLibraryAccount = findViewById(R.id.btnLibraryAccount)
        rvLibraryFilters = findViewById(R.id.rvLibraryFilters)
        tvLibraryStatus = findViewById(R.id.tvLibraryStatus)
        rvLibrary = findViewById(R.id.rvLibrary)

        miniPlayer = findViewById(R.id.miniPlayer)
        ivMiniThumb = findViewById(R.id.ivMiniThumb)
        tvMiniTitle = findViewById(R.id.tvMiniTitle)
        tvMiniArtist = findViewById(R.id.tvMiniArtist)
        btnMiniPrev = findViewById(R.id.btnMiniPrev)
        btnMiniPlayPause = findViewById(R.id.btnMiniPlayPause)
        btnMiniNext = findViewById(R.id.btnMiniNext)
    }

    private fun setupAdapters() {
        homeChipAdapter = ChipAdapter { index ->
            if (index == activeHomeChipIndex) {
                activeHomeChipIndex = -1
                homeChipAdapter.submit(homeChips.map { it.title }, -1)
                loadHomeFeed(force = true, chip = null)
            } else {
                activeHomeChipIndex = index
                homeChipAdapter.submit(homeChips.map { it.title }, index)
                loadHomeFeed(force = true, chip = homeChips.getOrNull(index))
            }
        }
        rvHomeChips.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        rvHomeChips.adapter = homeChipAdapter

        homeFeedAdapter = HomeFeedAdapter(
            onSongClick = { songs, idx -> playQueue(songs, idx) },
            onCollectionClick = { card -> openCollectionSheet(card) }
        )
        rvHomeFeed.layoutManager = LinearLayoutManager(this)
        rvHomeFeed.adapter = homeFeedAdapter

        searchFilterAdapter = ChipAdapter { idx ->
            val filter = SearchFilterType.entries.getOrNull(idx) ?: return@ChipAdapter
            if (activeSearchFilter != filter) {
                activeSearchFilter = filter
                searchFilterAdapter.submit(SearchFilterType.entries.map { it.label }, idx)
                if (lastSearchQuery.isNotBlank()) {
                    executeSearch(lastSearchQuery, recordHistory = false)
                }
            }
        }
        rvSearchFilters.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        rvSearchFilters.adapter = searchFilterAdapter
        searchFilterAdapter.submit(SearchFilterType.entries.map { it.label }, 0)

        recentSearchAdapter = RecentSearchAdapter(
            onQueryClick = { query ->
                etSearch.setText(query)
                etSearch.setSelection(query.length)
                executeSearch(query, recordHistory = true)
            },
            onInsertClick = { query ->
                etSearch.setText(query)
                etSearch.setSelection(query.length)
                etSearch.requestFocus()
            }
        )
        rvRecentSearches.layoutManager = LinearLayoutManager(this)
        rvRecentSearches.adapter = recentSearchAdapter

        searchResultAdapter = SearchResultAdapter(
            onSongClick = { songs, idx -> playQueue(songs, idx) },
            onFavoriteClick = { song -> toggleFavorite(song) },
            onCollectionClick = { card -> openCollectionSheet(card) }
        )
        rvSearchResults.layoutManager = LinearLayoutManager(this)
        rvSearchResults.adapter = searchResultAdapter

        libraryFilterAdapter = ChipAdapter { idx ->
            val filter = libraryFilters.getOrNull(idx) ?: return@ChipAdapter
            if (activeLibraryFilter != filter) {
                activeLibraryFilter = filter
                libraryFilterAdapter.submit(libraryFilters.map { it.label }, idx)
                loadLibraryTab()
            }
        }
        rvLibraryFilters.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        rvLibraryFilters.adapter = libraryFilterAdapter

        librarySongAdapter = SongAdapter(
            onClick = { songs, idx -> playQueue(songs, idx) },
            onFavoriteClick = { song -> toggleFavorite(song) }
        )
        libraryCollectionAdapter = SearchResultAdapter(
            onSongClick = { songs, idx -> playQueue(songs, idx) },
            onFavoriteClick = { song -> toggleFavorite(song) },
            onCollectionClick = { card -> openCollectionSheet(card) }
        )
        rvLibrary.layoutManager = LinearLayoutManager(this)
        rvLibrary.adapter = librarySongAdapter
    }

    private fun setupListeners() {
        bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_home -> switchTab(MainTab.HOME)
                R.id.nav_search -> switchTab(MainTab.SEARCH)
                R.id.nav_library -> switchTab(MainTab.LIBRARY)
                else -> return@setOnItemSelectedListener false
            }
            true
        }

        btnHomeHistory.setOnClickListener {
            activeLibraryFilter = LibraryFilter.RECENT
            bottomNav.selectedItemId = R.id.nav_library
            val idx = libraryFilters.indexOf(LibraryFilter.RECENT).coerceAtLeast(0)
            libraryFilterAdapter.submit(libraryFilters.map { it.label }, idx)
            loadLibraryTab()
        }

        btnHomeAccount.setOnClickListener { showAccountDialog() }
        btnLibraryAccount.setOnClickListener { showAccountDialog() }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val hasText = !s.isNullOrEmpty()
                btnClearSearch.visibility = if (hasText) View.VISIBLE else View.GONE
                if (!hasText) {
                    lastSearchQuery = ""
                    showRecentSearchesState()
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

        btnClearSearch.setOnClickListener {
            etSearch.setText("")
            lastSearchQuery = ""
            showRecentSearchesState()
        }

        btnClearRecentSearches.setOnClickListener {
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { libraryDb.clearSearchHistory() }
                loadRecentSearches()
            }
        }

        miniPlayer.setOnClickListener {
            val detail = lastPlaybackError
            if (detail != null) {
                AlertDialog.Builder(this)
                    .setTitle("Playback Error")
                    .setMessage(detail)
                    .setPositiveButton("Open Player") { _, _ ->
                        startActivity(Intent(this, NowPlayingActivity::class.java))
                    }
                    .setNegativeButton("Close", null)
                    .show()
            } else {
                startActivity(Intent(this, NowPlayingActivity::class.java))
            }
        }

        btnMiniPrev.setOnClickListener {
            val c = mediaController ?: return@setOnClickListener
            if (c.currentPosition > 4_000L || !c.hasPreviousMediaItem()) c.seekTo(0L) else c.seekToPreviousMediaItem()
        }

        btnMiniPlayPause.setOnClickListener {
            val c = mediaController ?: return@setOnClickListener
            if (c.isPlaying) c.pause() else c.play()
        }

        btnMiniNext.setOnClickListener {
            val c = mediaController ?: return@setOnClickListener
            if (c.hasNextMediaItem()) c.seekToNextMediaItem()
        }
    }

    private fun switchTab(tab: MainTab) {
        currentTab = tab
        if (tab != MainTab.SEARCH) hideKeyboard()
        homeContainer.visibility = if (tab == MainTab.HOME) View.VISIBLE else View.GONE
        searchContainer.visibility = if (tab == MainTab.SEARCH) View.VISIBLE else View.GONE
        libraryContainer.visibility = if (tab == MainTab.LIBRARY) View.VISIBLE else View.GONE

        when (tab) {
            MainTab.HOME -> if (!homeLoaded) loadHomeFeed(force = false)
            MainTab.SEARCH -> {
                if (lastSearchQuery.isBlank()) {
                    showRecentSearchesState()
                }
            }
            MainTab.LIBRARY -> {
                rebuildLibraryFilters()
                loadLibraryTab()
            }
        }
    }

    // ---- HOME TAB ----

    private fun loadHomeFeed(force: Boolean, chip: HomeChip? = null) {
        if (homeLoaded && !force && chip == null) return
        homeLoadJob?.cancel()
        progressBar.visibility = View.VISIBLE
        if (!homeLoaded || chip != null) {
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
                progressBar.visibility = View.GONE
                homeLoaded = true
                if (chip == null && data.chips.isNotEmpty()) {
                    homeChips = data.chips
                    rvHomeChips.visibility = View.VISIBLE
                    homeChipAdapter.submit(homeChips.map { it.title }, activeHomeChipIndex)
                }
                if (data.speedDialSongs.isEmpty() && data.sections.isEmpty()) {
                    tvHomeStatus.text = "No recommendations available right now.\nTap Account or Search to explore."
                    tvHomeStatus.visibility = View.VISIBLE
                    homeFeedAdapter.submit(emptyList(), emptyList())
                } else {
                    tvHomeStatus.visibility = View.GONE
                    homeFeedAdapter.submit(data.speedDialSongs, data.sections)
                }
            }.onFailure { err ->
                progressBar.visibility = View.GONE
                tvHomeStatus.text = "Could not load Home: ${err.localizedMessage ?: "Network error"}\nTap here to retry"
                tvHomeStatus.visibility = View.VISIBLE
                tvHomeStatus.setOnClickListener { loadHomeFeed(force = true, chip = chip) }
            }
        }
    }

    // ---- SEARCH TAB ----

    private fun showRecentSearchesState() {
        rvSearchFilters.visibility = View.GONE
        rvSearchResults.visibility = View.GONE
        tvSearchStatus.visibility = View.GONE
        recentSearchesContainer.visibility = View.VISIBLE
        loadRecentSearches()
    }

    private fun loadRecentSearches() {
        lifecycleScope.launch {
            val recent = withContext(Dispatchers.IO) { libraryDb.getRecentSearches() }
            recentSearchAdapter.submit(recent)
            if (recent.isEmpty()) {
                recentSearchesContainer.visibility = View.GONE
                if (lastSearchQuery.isBlank()) {
                    tvSearchStatus.text = "Search songs, videos, albums, or playlists"
                    tvSearchStatus.visibility = View.VISIBLE
                }
            } else if (lastSearchQuery.isBlank()) {
                recentSearchesContainer.visibility = View.VISIBLE
                tvSearchStatus.visibility = View.GONE
            }
        }
    }

    private fun executeSearch(query: String, recordHistory: Boolean) {
        lastSearchQuery = query
        hideKeyboard()
        recentSearchesContainer.visibility = View.GONE
        rvSearchFilters.visibility = View.VISIBLE
        tvSearchStatus.visibility = View.VISIBLE
        tvSearchStatus.text = "Searching ${activeSearchFilter.label.lowercase()}..."
        rvSearchResults.visibility = View.GONE
        progressBar.visibility = View.VISIBLE

        if (recordHistory) {
            lifecycleScope.launch(Dispatchers.IO) { libraryDb.addSearchQuery(query) }
        }

        searchJob?.cancel()
        searchJob = lifecycleScope.launch {
            runCatching {
                SonicPulseEngine.search(query, activeSearchFilter)
            }.onSuccess { results ->
                progressBar.visibility = View.GONE
                if (results.isEmpty()) {
                    tvSearchStatus.text = "No results found for \"$query\""
                    tvSearchStatus.visibility = View.VISIBLE
                    rvSearchResults.visibility = View.GONE
                } else {
                    tvSearchStatus.visibility = View.GONE
                    rvSearchResults.visibility = View.VISIBLE
                    searchResultAdapter.submit(results, favoriteUrls)
                }
            }.onFailure { err ->
                progressBar.visibility = View.GONE
                tvSearchStatus.text = "Search error: ${err.localizedMessage ?: "Network error"}"
                tvSearchStatus.visibility = View.VISIBLE
            }
        }
    }

    // ---- LIBRARY TAB ----

    private fun rebuildLibraryFilters() {
        libraryFilters = if (AccountPrefs.isLoggedIn()) {
            listOf(
                LibraryFilter.FAVORITES,
                LibraryFilter.RECENT,
                LibraryFilter.LIKED_YTM,
                LibraryFilter.PLAYLISTS_YTM
            )
        } else {
            listOf(LibraryFilter.FAVORITES, LibraryFilter.RECENT)
        }
        if (activeLibraryFilter !in libraryFilters) {
            activeLibraryFilter = LibraryFilter.FAVORITES
        }
        libraryFilterAdapter.submit(
            libraryFilters.map { it.label },
            libraryFilters.indexOf(activeLibraryFilter).coerceAtLeast(0)
        )
    }

    private fun loadLibraryTab() {
        libraryLoadJob?.cancel()
        tvLibraryStatus.visibility = View.GONE

        when (activeLibraryFilter) {
            LibraryFilter.FAVORITES -> {
                rvLibrary.adapter = librarySongAdapter
                libraryLoadJob = lifecycleScope.launch {
                    val favs = withContext(Dispatchers.IO) { libraryDb.getFavorites() }
                    favoriteUrls = favs.map { it.url }.toSet()
                    librarySongAdapter.submitList(favs, favoriteUrls)
                    if (favs.isEmpty()) {
                        tvLibraryStatus.text = "No favorites yet • Tap the heart icon on any song"
                        tvLibraryStatus.visibility = View.VISIBLE
                    }
                }
            }

            LibraryFilter.RECENT -> {
                rvLibrary.adapter = librarySongAdapter
                libraryLoadJob = lifecycleScope.launch {
                    val (history, favs) = withContext(Dispatchers.IO) {
                        libraryDb.getHistory() to libraryDb.getFavoriteUrls()
                    }
                    favoriteUrls = favs
                    librarySongAdapter.submitList(history, favoriteUrls)
                    if (history.isEmpty()) {
                        tvLibraryStatus.text = "No recently played tracks yet"
                        tvLibraryStatus.visibility = View.VISIBLE
                    }
                }
            }

            LibraryFilter.LIKED_YTM -> {
                rvLibrary.adapter = librarySongAdapter
                progressBar.visibility = View.VISIBLE
                tvLibraryStatus.text = "Loading YouTube Music Liked Songs..."
                tvLibraryStatus.visibility = View.VISIBLE
                libraryLoadJob = lifecycleScope.launch {
                    runCatching { SonicPulseEngine.getLikedSongs() }
                        .onSuccess { songs ->
                            progressBar.visibility = View.GONE
                            librarySongAdapter.submitList(songs, favoriteUrls)
                            if (songs.isEmpty()) {
                                tvLibraryStatus.text = "No liked songs found on your YouTube Music account"
                                tvLibraryStatus.visibility = View.VISIBLE
                            } else {
                                tvLibraryStatus.visibility = View.GONE
                            }
                        }
                        .onFailure { err ->
                            progressBar.visibility = View.GONE
                            tvLibraryStatus.text = "Failed to load Liked Songs: ${err.localizedMessage}"
                            tvLibraryStatus.visibility = View.VISIBLE
                        }
                }
            }

            LibraryFilter.PLAYLISTS_YTM -> {
                rvLibrary.adapter = libraryCollectionAdapter
                progressBar.visibility = View.VISIBLE
                tvLibraryStatus.text = "Loading YouTube Music Playlists..."
                tvLibraryStatus.visibility = View.VISIBLE
                libraryLoadJob = lifecycleScope.launch {
                    runCatching { SonicPulseEngine.getUserPlaylists() }
                        .onSuccess { playlists ->
                            progressBar.visibility = View.GONE
                            libraryCollectionAdapter.submit(
                                playlists.map { SearchResultItem.Collection(it) },
                                favoriteUrls
                            )
                            if (playlists.isEmpty()) {
                                tvLibraryStatus.text = "No playlists found on your YouTube Music account"
                                tvLibraryStatus.visibility = View.VISIBLE
                            } else {
                                tvLibraryStatus.visibility = View.GONE
                            }
                        }
                        .onFailure { err ->
                            progressBar.visibility = View.GONE
                            tvLibraryStatus.text = "Failed to load Playlists: ${err.localizedMessage}"
                            tvLibraryStatus.visibility = View.VISIBLE
                        }
                }
            }
        }
    }

    // ---- COLLECTION (ALBUM / PLAYLIST) BOTTOM SHEET ----

    private fun openCollectionSheet(card: BrowseCardItem) {
        val dialog = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.surface_dark))
            setPadding(0, 28, 0, 24)
        }
        val header = TextView(this).apply {
            text = card.title
            setTextColor(Color.WHITE)
            textSize = 18f
            setPadding(44, 6, 44, 14)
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
                (resources.displayMetrics.heightPixels * 0.6f).toInt()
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
            runCatching { SonicPulseEngine.getCollectionSongs(card.browseId) }
                .onSuccess { songs ->
                    progress.visibility = View.GONE
                    if (songs.isEmpty()) {
                        status.text = "No tracks found in ${card.title}"
                        status.visibility = View.VISIBLE
                    } else {
                        rv.visibility = View.VISIBLE
                        sheetAdapter.submitList(songs, favoriteUrls)
                    }
                }
                .onFailure { err ->
                    progress.visibility = View.GONE
                    status.text = "Could not load tracks: ${err.localizedMessage}"
                    status.visibility = View.VISIBLE
                }
        }
    }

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
                val pad = (4 * resources.displayMetrics.density).toInt()
                view.setPadding(pad, pad, pad, pad)
                view.setImageResource(R.drawable.ic_account)
            }
        }
    }

    private fun showAccountDialog() {
        val loggedIn = AccountPrefs.isLoggedIn()
        val message = if (loggedIn) {
            buildString {
                append(AccountPrefs.accountName.ifBlank { "Google Account Connected" })
                if (AccountPrefs.accountHandle.isNotBlank()) append("\n${AccountPrefs.accountHandle}")
                if (AccountPrefs.accountEmail.isNotBlank()) append("\n${AccountPrefs.accountEmail}")
                append("\n\nBotGuard PO Token: Automatic (isolated process)")
            }
        } else {
            "Sign in with your Google Account to access personalized YouTube Music recommendations, Liked Songs, and Playlists.\n\nSigned-out playback also works automatically with BotGuard PO Tokens."
        }

        val builder = AlertDialog.Builder(this)
            .setTitle("YouTube Music Account")
            .setMessage(message)
            .setNegativeButton("Close", null)

        if (loggedIn) {
            builder.setPositiveButton("Refresh Feed") { _, _ ->
                activeHomeChipIndex = -1
                loadHomeFeed(force = true)
            }
            builder.setNeutralButton("Sign Out") { _, _ ->
                lifecycleScope.launch {
                    AuthManager.signOut()
                    updateAccountAvatars()
                    rebuildLibraryFilters()
                    activeHomeChipIndex = -1
                    loadHomeFeed(force = true)
                    if (currentTab == MainTab.LIBRARY) loadLibraryTab()
                    Toast.makeText(this@MainActivity, "Signed out", Toast.LENGTH_SHORT).show()
                }
            }
        } else {
            builder.setPositiveButton("Google Sign-In") { _, _ ->
                loginLauncher.launch(Intent(this, LoginActivity::class.java))
            }
        }
        builder.show()
    }

    // ---- PLAYBACK & FAVORITES ----

    private fun refreshFavoriteUrls() {
        lifecycleScope.launch {
            favoriteUrls = withContext(Dispatchers.IO) { libraryDb.getFavoriteUrls() }
            librarySongAdapter.updateFavorites(favoriteUrls)
            searchResultAdapter.updateFavorites(favoriteUrls)
        }
    }

    private fun toggleFavorite(song: SongItem) {
        lifecycleScope.launch {
            val isNowFav = withContext(Dispatchers.IO) { libraryDb.toggleFavorite(song) }
            favoriteUrls = if (isNowFav) favoriteUrls + song.url else favoriteUrls - song.url
            if (currentTab == MainTab.LIBRARY && activeLibraryFilter == LibraryFilter.FAVORITES) {
                loadLibraryTab()
            } else {
                librarySongAdapter.updateFavorites(favoriteUrls)
                searchResultAdapter.updateFavorites(favoriteUrls)
            }
            mediaController?.sendCustomCommand(PlaybackService.CMD_REFRESH_CONTROLS, Bundle.EMPTY)
        }
    }

    @OptIn(UnstableApi::class)
    private fun playQueue(songs: List<SongItem>, startIndex: Int) {
        val controller = mediaController ?: run {
            Toast.makeText(this, "Player starting...", Toast.LENGTH_SHORT).show()
            return
        }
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
                .setCustomCacheKey(item.url)
                .setMediaMetadata(metadata)
                .build()
        }

        miniPlayer.visibility = View.VISIBLE
        progressBar.visibility = View.VISIBLE
        controller.setMediaItems(mediaItems, startIndex, 0L)
        controller.prepare()
        controller.play()
        syncMiniPlayerMetadata()
    }

    private fun syncMiniPlayerWithController() {
        val controller = mediaController ?: return
        if (controller.currentMediaItem == null) {
            miniPlayer.visibility = View.GONE
            return
        }
        miniPlayer.visibility = View.VISIBLE
        syncMiniPlayerMetadata()
        btnMiniPlayPause.setImageResource(if (controller.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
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
        ivMiniThumb.load(md.artworkUri) {
            size(128, 128)
            crossfade(false)
            transformations(RoundedCornersTransformation(14f))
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
        imm.hideSoftInputFromWindow(etSearch.windowToken, 0)
    }
}
