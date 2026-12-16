package com.sonicpulse.music

import android.Manifest
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.widget.ImageViewCompat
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
import coil.transform.RoundedCornersTransformation
import com.google.common.util.concurrent.ListenableFuture
import com.sonicpulse.music.data.AccountPrefs
import com.sonicpulse.music.data.LibraryDatabase
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.data.YouTubeMusicEngine
import com.sonicpulse.music.player.PlaybackService
import com.sonicpulse.music.ui.LoginActivity
import com.sonicpulse.music.ui.SongAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private enum class Tab { SEARCH, FAVORITES, RECENT }

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null
    private lateinit var adapter: SongAdapter
    private lateinit var libraryDb: LibraryDatabase

    private lateinit var btnAccount: ImageButton
    private lateinit var tabSearch: TextView
    private lateinit var tabFavorites: TextView
    private lateinit var tabRecent: TextView
    private lateinit var searchBarContainer: LinearLayout
    private lateinit var etSearch: EditText
    private lateinit var btnSearch: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var tvStatus: TextView
    private lateinit var rvSongs: RecyclerView

    private lateinit var miniPlayer: LinearLayout
    private lateinit var seekBar: SeekBar
    private lateinit var tvCurrentTime: TextView
    private lateinit var tvTotalTime: TextView
    private lateinit var ivPlayerThumb: ImageView
    private lateinit var tvPlayerTitle: TextView
    private lateinit var tvPlayerSubtitle: TextView
    private lateinit var btnPlayerFav: ImageButton
    private lateinit var btnRepeat: ImageButton
    private lateinit var btnPrev: ImageButton
    private lateinit var btnPlayPause: ImageButton
    private lateinit var btnNext: ImageButton

    private var currentTab = Tab.SEARCH
    private var lastSearchResults: List<SongItem> = emptyList()
    private var favoriteUrls: Set<String> = emptySet()
    private var progressJob: Job? = null
    private var isUserSeeking = false
    private var lastPlaybackError: String? = null

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Handled by OS */ }

    private val loginLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        updateAccountIcon()
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            btnPlayPause.setImageResource(
                if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
            )
            if (isPlaying) {
                startProgressLoop()
            } else {
                progressJob?.cancel()
                updateProgress()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            progressBar.visibility =
                if (playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
            if (playbackState == Player.STATE_READY) {
                lastPlaybackError = null
                syncMetadataWithController()
                updateProgress()
            }
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            updateRepeatButton(repeatMode)
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            lastPlaybackError = null
            syncMetadataWithController()
            updateProgress()
            if (currentTab == Tab.RECENT) {
                lifecycleScope.launch {
                    delay(250L)
                    loadTabContent()
                }
            }
        }

        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            syncMetadataWithController()
        }

        override fun onPlayerError(error: PlaybackException) {
            progressBar.visibility = View.GONE
            val causeMsg = error.cause?.localizedMessage ?: error.localizedMessage ?: error.errorCodeName
            lastPlaybackError = "${error.errorCodeName}\n\n$causeMsg"
            tvPlayerSubtitle.text = "Tap for error: $causeMsg"
            btnPlayPause.setImageResource(R.drawable.ic_play)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        AccountPrefs.init(this)
        libraryDb = LibraryDatabase.get(this)

        findViewById<TextView>(R.id.tvVersion).text = "v${BuildConfig.VERSION_NAME}"
        btnAccount = findViewById(R.id.btnAccount)
        tabSearch = findViewById(R.id.tabSearch)
        tabFavorites = findViewById(R.id.tabFavorites)
        tabRecent = findViewById(R.id.tabRecent)
        searchBarContainer = findViewById(R.id.searchBarContainer)
        etSearch = findViewById(R.id.etSearch)
        btnSearch = findViewById(R.id.btnSearch)
        progressBar = findViewById(R.id.progressBar)
        tvStatus = findViewById(R.id.tvStatus)
        rvSongs = findViewById(R.id.rvSongs)

        miniPlayer = findViewById(R.id.miniPlayer)
        seekBar = findViewById(R.id.seekBar)
        tvCurrentTime = findViewById(R.id.tvCurrentTime)
        tvTotalTime = findViewById(R.id.tvTotalTime)
        ivPlayerThumb = findViewById(R.id.ivPlayerThumb)
        tvPlayerTitle = findViewById(R.id.tvPlayerTitle)
        tvPlayerSubtitle = findViewById(R.id.tvPlayerSubtitle)
        btnPlayerFav = findViewById(R.id.btnPlayerFav)
        btnRepeat = findViewById(R.id.btnRepeat)
        btnPrev = findViewById(R.id.btnPrev)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        btnNext = findViewById(R.id.btnNext)

        requestNotificationPermissionIfNeeded()
        setupRecyclerView()
        setupListeners()
        refreshFavoriteUrls()
        updateTabStyles()
        updateAccountIcon()
    }

    override fun onStart() {
        super.onStart()
        val sessionToken = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, sessionToken).buildAsync()
        controllerFuture?.addListener({
            val controller = runCatching { controllerFuture?.get() }.getOrNull() ?: return@addListener
            mediaController = controller
            controller.addListener(playerListener)
            syncUiWithController()
        }, ContextCompat.getMainExecutor(this))

        if (currentTab != Tab.SEARCH) {
            loadTabContent()
        }
    }

    override fun onStop() {
        progressJob?.cancel()
        mediaController?.removeListener(playerListener)
        mediaController = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onStop()
    }

    private fun updateAccountIcon() {
        val color = if (AccountPrefs.isLoggedIn()) {
            ContextCompat.getColor(this, R.color.accent_pulse)
        } else {
            Color.parseColor("#9AA0A6")
        }
        ImageViewCompat.setImageTintList(btnAccount, ColorStateList.valueOf(color))
    }

    private fun showAccountAndPoTokenDialog() {
        val loggedIn = AccountPrefs.isLoggedIn()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 28, 48, 12)
        }

        val tvAccountStatus = TextView(this).apply {
            text = if (loggedIn) {
                "Google Account: Connected"
            } else {
                "Google Account: Not signed in"
            }
            setTextColor(if (loggedIn) Color.parseColor("#4ADE80") else Color.parseColor("#9AA0A6"))
            textSize = 14f
        }
        container.addView(tvAccountStatus)

        val etVisitor = EditText(this).apply {
            hint = "Visitor Data (auto-filled on Google Login)"
            setText(AccountPrefs.visitorData)
            textSize = 13f
        }
        container.addView(etVisitor)

        val etPoToken = EditText(this).apply {
            hint = "Web PO Token (optional, fixes 403 errors)"
            setText(AccountPrefs.poToken)
            textSize = 13f
        }
        container.addView(etPoToken)

        val builder = AlertDialog.Builder(this)
            .setTitle("Account & PO Token")
            .setView(container)
            .setPositiveButton("Save Tokens") { _, _ ->
                AccountPrefs.visitorData = etVisitor.text.toString().trim()
                AccountPrefs.poToken = etPoToken.text.toString().trim()
                YouTubeMusicEngine.clearAllStreamCache()
                Toast.makeText(this, "Saved PO Token settings", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)

        if (loggedIn) {
            builder.setNeutralButton("Sign Out") { _, _ ->
                AccountPrefs.clearAccount()
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().flush()
                YouTubeMusicEngine.clearAllStreamCache()
                updateAccountIcon()
                Toast.makeText(this, "Signed out", Toast.LENGTH_SHORT).show()
            }
        } else {
            builder.setNeutralButton("Google Sign-In") { _, _ ->
                loginLauncher.launch(Intent(this, LoginActivity::class.java))
            }
        }

        builder.show()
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

    private fun setupRecyclerView() {
        adapter = SongAdapter(
            onClick = { songs, index -> playQueue(songs, index) },
            onFavoriteClick = { song -> toggleFavorite(song) }
        )
        rvSongs.layoutManager = LinearLayoutManager(this)
        rvSongs.adapter = adapter
    }

    private fun setupListeners() {
        btnAccount.setOnClickListener { showAccountAndPoTokenDialog() }

        tvPlayerSubtitle.setOnClickListener {
            val detail = lastPlaybackError ?: return@setOnClickListener
            AlertDialog.Builder(this)
                .setTitle("Playback Error Details")
                .setMessage(detail)
                .setPositiveButton("OK", null)
                .show()
        }

        tabSearch.setOnClickListener { switchTab(Tab.SEARCH) }
        tabFavorites.setOnClickListener { switchTab(Tab.FAVORITES) }
        tabRecent.setOnClickListener { switchTab(Tab.RECENT) }

        btnSearch.setOnClickListener { performSearch() }

        etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                performSearch()
                true
            } else {
                false
            }
        }

        btnPlayerFav.setOnClickListener {
            val item = mediaController?.currentMediaItem ?: return@setOnClickListener
            val metadata = item.mediaMetadata
            val song = SongItem(
                title = metadata.title?.toString().orEmpty(),
                artist = metadata.artist?.toString().orEmpty(),
                url = item.mediaId,
                thumbnailUrl = metadata.artworkUri?.toString(),
                durationSec = metadata.extras?.getLong("durationSec", 0L) ?: 0L
            )
            toggleFavorite(song)
        }

        btnRepeat.setOnClickListener {
            val controller = mediaController ?: return@setOnClickListener
            val nextMode = when (controller.repeatMode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
            controller.repeatMode = nextMode
            val label = when (nextMode) {
                Player.REPEAT_MODE_ALL -> "Repeat: All"
                Player.REPEAT_MODE_ONE -> "Repeat: One"
                else -> "Repeat: Off"
            }
            Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
        }

        btnPlayPause.setOnClickListener {
            val controller = mediaController ?: return@setOnClickListener
            if (controller.isPlaying) controller.pause() else controller.play()
        }

        btnPrev.setOnClickListener {
            val controller = mediaController ?: return@setOnClickListener
            if (controller.hasPreviousMediaItem()) {
                controller.seekToPreviousMediaItem()
            } else {
                controller.seekTo(0L)
            }
        }

        btnNext.setOnClickListener {
            val controller = mediaController ?: return@setOnClickListener
            if (controller.hasNextMediaItem()) {
                controller.seekToNextMediaItem()
            }
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar?) {
                isUserSeeking = true
            }

            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    tvCurrentTime.text = formatTime(progress.toLong())
                }
            }

            override fun onStopTrackingTouch(bar: SeekBar?) {
                isUserSeeking = false
                bar?.let { mediaController?.seekTo(it.progress.toLong()) }
            }
        })
    }

    private fun switchTab(tab: Tab) {
        if (currentTab == tab) return
        currentTab = tab
        if (tab != Tab.SEARCH) hideKeyboard()
        updateTabStyles()
        loadTabContent()
    }

    private fun updateTabStyles() {
        val activeBg = ContextCompat.getColor(this, R.color.accent_pulse)
        val inactiveBg = ContextCompat.getColor(this, R.color.surface_dark)
        val activeText = Color.WHITE
        val inactiveText = Color.parseColor("#9AA0A6")

        val tabs = listOf(
            tabSearch to Tab.SEARCH,
            tabFavorites to Tab.FAVORITES,
            tabRecent to Tab.RECENT
        )
        for ((view, tab) in tabs) {
            val isSelected = tab == currentTab
            ViewCompat.setBackgroundTintList(
                view,
                ColorStateList.valueOf(if (isSelected) activeBg else inactiveBg)
            )
            view.setTextColor(if (isSelected) activeText else inactiveText)
        }
        searchBarContainer.visibility = if (currentTab == Tab.SEARCH) View.VISIBLE else View.GONE
    }

    private fun loadTabContent() {
        when (currentTab) {
            Tab.SEARCH -> {
                if (lastSearchResults.isEmpty()) {
                    adapter.submitList(emptyList(), favoriteUrls)
                    tvStatus.text = "Search any YouTube Music track to play"
                    tvStatus.visibility = View.VISIBLE
                } else {
                    tvStatus.visibility = View.GONE
                    adapter.submitList(lastSearchResults, favoriteUrls)
                }
            }

            Tab.FAVORITES -> {
                lifecycleScope.launch {
                    val favs = withContext(Dispatchers.IO) { libraryDb.getFavorites() }
                    favoriteUrls = favs.map { it.url }.toSet()
                    if (currentTab != Tab.FAVORITES) return@launch
                    adapter.submitList(favs, favoriteUrls)
                    if (favs.isEmpty()) {
                        tvStatus.text = "No favorites yet • Tap the heart icon on any song"
                        tvStatus.visibility = View.VISIBLE
                    } else {
                        tvStatus.visibility = View.GONE
                    }
                    updatePlayerFavoriteIcon()
                }
            }

            Tab.RECENT -> {
                lifecycleScope.launch {
                    val (history, favUrls) = withContext(Dispatchers.IO) {
                        libraryDb.getHistory() to libraryDb.getFavoriteUrls()
                    }
                    favoriteUrls = favUrls
                    if (currentTab != Tab.RECENT) return@launch
                    adapter.submitList(history, favoriteUrls)
                    if (history.isEmpty()) {
                        tvStatus.text = "No recently played tracks yet"
                        tvStatus.visibility = View.VISIBLE
                    } else {
                        tvStatus.visibility = View.GONE
                    }
                    updatePlayerFavoriteIcon()
                }
            }
        }
    }

    private fun refreshFavoriteUrls() {
        lifecycleScope.launch {
            favoriteUrls = withContext(Dispatchers.IO) { libraryDb.getFavoriteUrls() }
            adapter.updateFavorites(favoriteUrls)
            updatePlayerFavoriteIcon()
        }
    }

    private fun toggleFavorite(song: SongItem) {
        lifecycleScope.launch {
            val isNowFav = withContext(Dispatchers.IO) {
                libraryDb.toggleFavorite(song)
            }
            favoriteUrls = if (isNowFav) {
                favoriteUrls + song.url
            } else {
                favoriteUrls - song.url
            }
            if (currentTab == Tab.FAVORITES) {
                loadTabContent()
            } else {
                adapter.updateFavorites(favoriteUrls)
            }
            updatePlayerFavoriteIcon()
        }
    }

    private fun performSearch() {
        val query = etSearch.text.toString().trim()
        if (query.isEmpty()) return

        hideKeyboard()
        progressBar.visibility = View.VISIBLE
        tvStatus.visibility = View.VISIBLE
        tvStatus.text = "Searching..."

        lifecycleScope.launch {
            runCatching {
                YouTubeMusicEngine.searchSongs(query)
            }.onSuccess { songs ->
                progressBar.visibility = View.GONE
                lastSearchResults = songs
                if (currentTab != Tab.SEARCH) return@onSuccess
                if (songs.isEmpty()) {
                    adapter.submitList(emptyList(), favoriteUrls)
                    tvStatus.text = "No songs found"
                    tvStatus.visibility = View.VISIBLE
                } else {
                    tvStatus.visibility = View.GONE
                    adapter.submitList(songs, favoriteUrls)
                }
            }.onFailure { error ->
                progressBar.visibility = View.GONE
                if (currentTab == Tab.SEARCH) {
                    tvStatus.visibility = View.VISIBLE
                    tvStatus.text = "Search error: ${error.localizedMessage ?: "Unknown error"}"
                }
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun playQueue(songs: List<SongItem>, startIndex: Int) {
        val controller = mediaController ?: return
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
        syncMetadataWithController()
    }

    private fun syncUiWithController() {
        val controller = mediaController ?: return
        updateRepeatButton(controller.repeatMode)
        if (controller.currentMediaItem == null) {
            miniPlayer.visibility = View.GONE
            return
        }
        miniPlayer.visibility = View.VISIBLE
        syncMetadataWithController()
        btnPlayPause.setImageResource(
            if (controller.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        )
        progressBar.visibility =
            if (controller.playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
        updateProgress()
        if (controller.isPlaying) {
            startProgressLoop()
        }
    }

    private fun syncMetadataWithController() {
        val controller = mediaController ?: return
        val metadata = controller.mediaMetadata
        tvPlayerTitle.text = metadata.title ?: ""
        tvPlayerSubtitle.text = metadata.artist ?: ""
        ivPlayerThumb.load(metadata.artworkUri) {
            size(144, 144)
            crossfade(false)
            transformations(RoundedCornersTransformation(12f))
            placeholder(R.drawable.bg_rounded)
            error(R.drawable.bg_rounded)
        }
        updatePlayerFavoriteIcon()
    }

    private fun updatePlayerFavoriteIcon() {
        val currentUrl = mediaController?.currentMediaItem?.mediaId
        val isFav = currentUrl != null && favoriteUrls.contains(currentUrl)
        btnPlayerFav.setImageResource(
            if (isFav) R.drawable.ic_heart_filled else R.drawable.ic_heart_outline
        )
    }

    private fun updateRepeatButton(repeatMode: Int) {
        val accent = ContextCompat.getColor(this, R.color.accent_pulse)
        when (repeatMode) {
            Player.REPEAT_MODE_ONE -> {
                ViewCompat.setBackgroundTintList(btnRepeat, ColorStateList.valueOf(accent))
                ImageViewCompat.setImageTintList(btnRepeat, ColorStateList.valueOf(Color.WHITE))
            }

            Player.REPEAT_MODE_ALL -> {
                ViewCompat.setBackgroundTintList(btnRepeat, ColorStateList.valueOf(Color.TRANSPARENT))
                ImageViewCompat.setImageTintList(btnRepeat, ColorStateList.valueOf(accent))
            }

            else -> {
                ViewCompat.setBackgroundTintList(btnRepeat, ColorStateList.valueOf(Color.TRANSPARENT))
                ImageViewCompat.setImageTintList(
                    btnRepeat,
                    ColorStateList.valueOf(Color.parseColor("#7A818C"))
                )
            }
        }
    }

    private fun startProgressLoop() {
        progressJob?.cancel()
        progressJob = lifecycleScope.launch {
            while (isActive) {
                updateProgress()
                if (mediaController?.isPlaying != true) break
                delay(1000L)
            }
        }
    }

    private fun updateProgress() {
        val controller = mediaController ?: return
        val duration = controller.duration
        val position = controller.currentPosition.coerceAtLeast(0L)
        if (duration > 0L) {
            seekBar.isEnabled = true
            seekBar.max = duration.toInt()
            if (!isUserSeeking) {
                seekBar.progress = position.toInt().coerceIn(0, duration.toInt())
                tvCurrentTime.text = formatTime(position)
            }
            tvTotalTime.text = formatTime(duration)
        } else {
            seekBar.isEnabled = false
            seekBar.max = 100
            seekBar.progress = 0
            tvCurrentTime.text = "0:00"
            tvTotalTime.text = "0:00"
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val hrs = totalSec / 3600
        val mins = (totalSec % 3600) / 60
        val secs = totalSec % 60
        return if (hrs > 0) {
            "%d:%02d:%02d".format(hrs, mins, secs)
        } else {
            "%d:%02d".format(mins, secs)
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(etSearch.windowToken, 0)
    }
}
