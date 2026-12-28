package com.sonicpulse.music.ui

import android.app.PictureInPictureParams
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.Gravity
import android.view.LayoutInflater
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.palette.graphics.Palette
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import coil.transform.RoundedCornersTransformation
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.common.util.concurrent.ListenableFuture
import com.sonicpulse.music.R
import com.sonicpulse.music.data.AccountPrefs
import com.sonicpulse.music.data.BrowseCardItem
import com.sonicpulse.music.data.LibraryDatabase
import com.sonicpulse.music.data.LyricsResult
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.data.SonicPulseEngine
import com.sonicpulse.music.data.VideoQuality
import com.sonicpulse.music.player.PlaybackService
import com.sonicpulse.music.player.PlaybackStateStore
import com.sonicpulse.music.player.SleepTimerManager
import com.sonicpulse.music.player.SoundState
import com.sonicpulse.music.player.VideoPlaybackState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class NowPlayingActivity : AppCompatActivity() {

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null
    private lateinit var libraryDb: LibraryDatabase

    private lateinit var rootContainer: LinearLayout
    private lateinit var playerTopHeader: FrameLayout
    private lateinit var playerBottomChrome: LinearLayout
    private lateinit var mediaStage: FrameLayout
    private lateinit var artworkContainer: FrameLayout
    private lateinit var videoContainer: FrameLayout
    private lateinit var tvVideoSurface: TextureView
    private lateinit var ivVideoPoster: ImageView
    private lateinit var videoOverlayControls: FrameLayout
    private lateinit var tvVideoQualityChip: TextView
    private lateinit var btnVideoPip: ImageButton
    private lateinit var btnVideoFullscreen: ImageButton
    private lateinit var btnModeSong: FrameLayout
    private lateinit var ivModeSong: ImageView
    private lateinit var btnModeVideo: FrameLayout
    private lateinit var ivModeVideo: ImageView
    private lateinit var pbModeVideoLoading: ProgressBar
    private lateinit var tvLiveLyricLine: TextView

    private lateinit var btnCollapse: ImageButton
    private lateinit var btnNowMore: ImageButton
    private lateinit var tvSleepBadge: TextView
    private lateinit var ivArtwork: ImageView
    private lateinit var pbBuffering: ProgressBar
    private lateinit var tvTitle: TextView
    private lateinit var tvArtist: TextView
    private lateinit var btnShare: ImageButton
    private lateinit var btnFavorite: ImageButton
    private lateinit var seekBar: SeekBar
    private lateinit var tvCurrentTime: TextView
    private lateinit var tvTotalTime: TextView
    private lateinit var btnPrev: ImageButton
    /** The reference's play control is a wide capsule that carries the word, not a bare glyph. */
    private lateinit var btnPlayPause: View
    private lateinit var ivPlayPause: ImageView
    private lateinit var tvPlayPauseLabel: TextView
    private lateinit var btnNext: ImageButton
    private lateinit var tvContext: TextView

    private lateinit var actionQueue: View
    private lateinit var actionSleepTimer: View
    private lateinit var ivSleepTimer: ImageView
    private lateinit var actionShuffle: View
    private lateinit var ivShuffle: ImageView
    private lateinit var actionLyrics: View
    private lateinit var actionRepeat: View
    private lateinit var ivRepeat: ImageView

    /**
     * Colour taken from the current cover art. The reference tints the whole screen - background,
     * play capsule, active toggles - with the artwork rather than a fixed brand colour, which is why
     * the same screen reads pale green on one album and purple on another. Until a cover is read it
     * stays white, and every control is painted from these two values so a repaint is one call.
     */
    private var ambientAccent = Color.WHITE
    private var ambientOnAccent = 0xFF0B0F0C.toInt()

    /** Dark, hue-matched surface for sheets opened from this screen (the queue, the timer). */
    private var ambientSurface = 0xFF141414.toInt()
    private var lastAmbientBackground: Drawable? = null

    private var basePadTop = 0
    private var basePadBottom = 0
    private var lastSysInsets: Insets = Insets.NONE
    private var isVideoFullscreen = false
    private var isInPipUi = false
    private var videoOverlayVisible = true
    private var lastPosterUrl: String? = null
    private var lastShownStatusNonce: Long = 0L
    private var surfaceAttachFrameSeq: Long = 0L
    private var hasRenderedFrameOnThisSurface: Boolean = false
    private var lastActiveVideoToken: String = ""

    private var progressJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var videoStateJob: Job? = null
    private var liveLyricsJob: Job? = null
    private var loadedLyricsSongId: String = ""
    private var currentLyrics: LyricsResult? = null
    private var lastDisplayedLyricIndex: Int = -2

    private var isUserSeeking = false
    private var isCurrentFav = false
    private var lastArtUrl: String? = null
    private var metadataRequestId = 0

    private val hideOverlayRunnable = Runnable {
        if (VideoPlaybackState.isVideoMode.value &&
            mediaController?.isPlaying == true &&
            (hasRenderedFrameOnThisSurface || VideoPlaybackState.activeVideo.value?.firstFrameRendered == true)
        ) {
            setVideoOverlayVisibility(visible = false, animate = true)
        }
    }

    private val fullscreenBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            setVideoFullscreen(false)
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            syncPlayPauseUi()
            animateArtworkState(isPlaying)
            if (isPlaying) {
                startProgressLoop()
                if (VideoPlaybackState.isVideoMode.value && videoOverlayVisible) {
                    scheduleVideoOverlayAutoHide()
                }
            } else {
                progressJob?.cancel()
                updateProgress()
                videoContainer.removeCallbacks(hideOverlayRunnable)
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            syncPlayPauseUi()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            pbBuffering.visibility = if (playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
            syncPlayPauseUi()
            if (playbackState == Player.STATE_READY) {
                syncMetadata()
                updateProgress()
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            syncMetadata()
            updateProgress()
        }

        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            syncMetadata()
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            updateRepeatUi(repeatMode)
        }

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            updateShuffleUi(shuffleModeEnabled)
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                VideoPlaybackState.updateRenderedDimensions(videoSize.width, videoSize.height)
                updateVideoContainerBounds()
            }
        }

        override fun onRenderedFirstFrame() {
            hasRenderedFrameOnThisSurface = true
            VideoPlaybackState.markFirstFrameRendered()
            fadeOutVideoPoster()
            scheduleVideoOverlayAutoHide()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_now_playing)
        AccountPrefs.init(applicationContext)
        libraryDb = LibraryDatabase.get(this)
        onBackPressedDispatcher.addCallback(this, fullscreenBackCallback)

        rootContainer = findViewById(R.id.nowPlayingRoot)
        playerTopHeader = findViewById(R.id.playerTopHeader)
        playerBottomChrome = findViewById(R.id.playerBottomChrome)
        mediaStage = findViewById(R.id.mediaStage)
        artworkContainer = findViewById(R.id.artworkContainer)
        videoContainer = findViewById(R.id.videoContainer)
        tvVideoSurface = findViewById(R.id.tvVideoSurface)
        ivVideoPoster = findViewById(R.id.ivVideoPoster)
        videoOverlayControls = findViewById(R.id.videoOverlayControls)
        tvVideoQualityChip = findViewById(R.id.tvVideoQualityChip)
        btnVideoPip = findViewById(R.id.btnVideoPip)
        btnVideoFullscreen = findViewById(R.id.btnVideoFullscreen)
        btnModeSong = findViewById(R.id.btnModeSong)
        ivModeSong = findViewById(R.id.ivModeSong)
        btnModeVideo = findViewById(R.id.btnModeVideo)
        ivModeVideo = findViewById(R.id.ivModeVideo)
        pbModeVideoLoading = findViewById(R.id.pbModeVideoLoading)
        tvLiveLyricLine = findViewById(R.id.tvLiveLyricLine)

        btnCollapse = findViewById(R.id.btnCollapse)
        btnNowMore = findViewById(R.id.btnNowMore)
        tvSleepBadge = findViewById(R.id.tvSleepBadge)
        ivArtwork = findViewById(R.id.ivNowArtwork)
        // Clipping to a rounded outline rounds all four corners whatever is being shown — placeholder,
        // error art, a bitmap that failed the transformation — which the Coil transformation alone could
        // not guarantee, since centre-crop scales that bitmap (and its baked-in radius) up to fit.
        ivArtwork.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(ARTWORK_CORNER_DP).toFloat())
            }
        }
        ivArtwork.clipToOutline = true
        pbBuffering = findViewById(R.id.pbNowBuffering)
        tvTitle = findViewById(R.id.tvNowTitle)
        tvArtist = findViewById(R.id.tvNowArtist)
        btnShare = findViewById(R.id.btnShare)
        btnFavorite = findViewById(R.id.btnNowFavorite)
        seekBar = findViewById(R.id.nowSeekBar)
        tvCurrentTime = findViewById(R.id.tvNowCurrentTime)
        tvTotalTime = findViewById(R.id.tvNowTotalTime)
        btnPrev = findViewById(R.id.btnNowPrev)
        btnPlayPause = findViewById(R.id.btnNowPlayPause)
        ivPlayPause = findViewById(R.id.ivNowPlayPause)
        tvPlayPauseLabel = findViewById(R.id.tvNowPlayPauseLabel)
        tvContext = findViewById(R.id.tvNowContext)
        btnNext = findViewById(R.id.btnNowNext)

        actionQueue = findViewById(R.id.actionQueue)
        actionSleepTimer = findViewById(R.id.actionSleepTimer)
        ivSleepTimer = findViewById(R.id.ivSleepTimer)
        actionShuffle = findViewById(R.id.actionShuffle)
        ivShuffle = findViewById(R.id.ivShuffle)
        actionLyrics = findViewById(R.id.actionLyrics)
        actionRepeat = findViewById(R.id.actionRepeat)
        ivRepeat = findViewById(R.id.ivNowRepeat)

        styleVideoOverlayButtons()
        tvVideoQualityChip.text = AccountPrefs.videoQuality.badge

        basePadTop = rootContainer.paddingTop
        basePadBottom = rootContainer.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { _, insets ->
            lastSysInsets = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            applyChromeModeLayout()
            insets
        }

        mediaStage.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or2, ob ->
            if ((r - l) != (or2 - ol) || (b - t) != (ob - ot)) {
                mediaStage.post { updateVideoContainerBounds() }
            }
        }

        paintModeToggle(
            videoMode = VideoPlaybackState.isVideoMode.value,
            loading = VideoPlaybackState.isLoadingVideo.value
        )
        setupListeners()
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isInPipUi = isInPictureInPictureMode
        if (isInPictureInPictureMode) {
            videoContainer.removeCallbacks(hideOverlayRunnable)
            videoOverlayControls.visibility = View.GONE
        } else {
            setVideoOverlayVisibility(visible = true, animate = false)
            scheduleVideoOverlayAutoHide()
        }
        applyChromeModeLayout()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        mediaStage.post { updateVideoContainerBounds() }
    }

    override fun finish() {
        if (isVideoFullscreen) {
            setVideoFullscreen(false)
        }
        super.finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, R.anim.stay_still, R.anim.slide_out_down)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.stay_still, R.anim.slide_out_down)
        }
    }

    override fun onStart() {
        super.onStart()
        isInPipUi = isInPictureInPictureMode
        lastShownStatusNonce = VideoPlaybackState.statusMessage.value?.first ?: 0L
        surfaceAttachFrameSeq = VideoPlaybackState.renderedFrameSeq.value
        hasRenderedFrameOnThisSurface = false
        VideoPlaybackState.attachTextureView(tvVideoSurface)
        tvVideoQualityChip.text = VideoPlaybackState.activeVideo.value?.resolutionLabel
            ?: AccountPrefs.videoQuality.badge

        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, token).buildAsync()
        controllerFuture?.addListener({
            val controller = runCatching { controllerFuture?.get() }.getOrNull() ?: return@addListener
            mediaController = controller
            controller.addListener(playerListener)
            syncAll()
        }, ContextCompat.getMainExecutor(this))

        videoStateJob = lifecycleScope.launch {
            launch {
                VideoPlaybackState.isVideoMode.collectLatest {
                    renderVideoModeUi()
                }
            }
            launch {
                VideoPlaybackState.isLoadingVideo.collectLatest {
                    renderVideoModeUi()
                }
            }
            launch {
                VideoPlaybackState.activeVideo.collectLatest { info ->
                    renderActiveVideoInfo(info)
                }
            }
            launch {
                VideoPlaybackState.renderedFrameSeq.collectLatest { seq ->
                    if (seq > surfaceAttachFrameSeq) {
                        hasRenderedFrameOnThisSurface = true
                        fadeOutVideoPoster()
                        scheduleVideoOverlayAutoHide()
                    }
                }
            }
            launch {
                VideoPlaybackState.statusMessage.collectLatest { msgPair ->
                    if (msgPair != null && msgPair.first != lastShownStatusNonce) {
                        lastShownStatusNonce = msgPair.first
                        Toast.makeText(this@NowPlayingActivity, msgPair.second, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        sleepTimerJob = lifecycleScope.launch {
            SleepTimerManager.remainingMs.collectLatest { remaining ->
                val running = remaining == -1L || remaining > 0L
                paintToggle(actionSleepTimer, ivSleepTimer, running)
                if (running) {
                    tvSleepBadge.visibility = View.VISIBLE
                    tvSleepBadge.text = if (remaining == -1L) "End"
                    else "${(remaining + 59_999L) / 60_000L}m"
                    tvSleepBadge.setTextColor(ambientAccent)
                } else {
                    tvSleepBadge.text = ""
                    tvSleepBadge.visibility = View.GONE
                }
            }
        }
    }

    override fun onStop() {
        videoContainer.removeCallbacks(hideOverlayRunnable)
        progressJob?.cancel()
        sleepTimerJob?.cancel()
        videoStateJob?.cancel()
        VideoPlaybackState.detachTextureView(tvVideoSurface)
        mediaController?.removeListener(playerListener)
        mediaController = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onStop()
    }

    private fun setupListeners() {
        btnCollapse.setOnClickListener { finish() }
        btnNowMore.setOnClickListener { showSongOptions() }

        btnModeSong.setOnClickListener {
            bounceView(it, scale = 0.94f)
            requestVideoMode(wantVideo = false)
        }

        btnModeVideo.setOnClickListener {
            bounceView(it, scale = 0.94f)
            requestVideoMode(wantVideo = true)
        }

        videoContainer.setOnClickListener {
            if (!isInPipUi) {
                setVideoOverlayVisibility(visible = !videoOverlayVisible, animate = true)
                if (videoOverlayVisible) scheduleVideoOverlayAutoHide()
            }
        }

        tvVideoQualityChip.setOnClickListener {
            bounceView(it, scale = 0.94f)
            showVideoQualityBottomSheet()
        }

        btnVideoPip.setOnClickListener {
            bounceView(it, scale = 0.92f)
            enterVideoPip()
        }

        btnVideoFullscreen.setOnClickListener {
            bounceView(it, scale = 0.92f)
            setVideoFullscreen(!isVideoFullscreen)
        }

        tvLiveLyricLine.setOnClickListener {
            showLyricsBottomSheet()
        }

        btnShare.setOnClickListener {
            bounceView(it)
            val item = mediaController?.currentMediaItem ?: return@setOnClickListener
            val title = item.mediaMetadata.title?.toString().orEmpty()
            val canonicalId = VideoPlaybackState.canonicalSongId(item)
            val url = SongItem.normalizeUrl(canonicalId.ifBlank { item.mediaId })
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, title)
                putExtra(Intent.EXTRA_TEXT, "$title\n$url")
            }
            startActivity(Intent.createChooser(shareIntent, "Share song"))
        }

        btnFavorite.setOnClickListener {
            bounceView(it)
            val song = currentSong() ?: return@setOnClickListener
            lifecycleScope.launch {
                isCurrentFav = withContext(Dispatchers.IO) { libraryDb.toggleFavorite(song) }
                updateFavoriteIcon()
                mediaController?.sendCustomCommand(PlaybackService.CMD_REFRESH_CONTROLS, Bundle.EMPTY)
                // Bidirectional YouTube Music like sync
                launch(Dispatchers.IO) {
                    runCatching { SonicPulseEngine.syncLikeToYouTube(song.videoId, isCurrentFav) }
                }
            }
        }

        btnPlayPause.setOnClickListener {
            bounceView(it, scale = 0.93f)
            val c = mediaController ?: return@setOnClickListener
            if (c.isPlaying || (c.playWhenReady && c.playbackState == Player.STATE_BUFFERING)) {
                c.pause()
            } else {
                if (c.playbackState == Player.STATE_IDLE) c.prepare()
                if (c.playbackState == Player.STATE_ENDED) c.seekToDefaultPosition()
                c.play()
            }
        }

        btnPrev.setOnClickListener {
            bounceView(it, scale = 0.92f)
            val c = mediaController ?: return@setOnClickListener
            if (c.currentPosition > 4_000L || !c.hasPreviousMediaItem()) {
                c.seekTo(0L)
            } else {
                c.seekToPreviousMediaItem()
            }
        }

        btnNext.setOnClickListener {
            bounceView(it, scale = 0.92f)
            val c = mediaController ?: return@setOnClickListener
            if (c.hasNextMediaItem()) c.seekToNextMediaItem()
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar?) {
                isUserSeeking = true
            }

            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    tvCurrentTime.text = formatTime(progress.toLong())
                    updateLiveLyric(progress.toLong())
                }
            }

            override fun onStopTrackingTouch(bar: SeekBar?) {
                isUserSeeking = false
                bar?.let {
                    mediaController?.seekTo(it.progress.toLong())
                    updateLiveLyric(it.progress.toLong())
                }
            }
        })

        actionQueue.setOnClickListener { showQueueBottomSheet() }
        actionSleepTimer.setOnClickListener { showSleepTimerDialog() }

        actionShuffle.setOnClickListener {
            val c = mediaController ?: return@setOnClickListener
            c.shuffleModeEnabled = !c.shuffleModeEnabled
            Toast.makeText(
                this,
                if (c.shuffleModeEnabled) "Shuffle: On" else "Shuffle: Off",
                Toast.LENGTH_SHORT
            ).show()
        }

        actionLyrics.setOnClickListener { showLyricsBottomSheet() }

        actionRepeat.setOnClickListener {
            val c = mediaController ?: return@setOnClickListener
            val next = when (c.repeatMode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
            c.repeatMode = next
            val label = when (next) {
                Player.REPEAT_MODE_ALL -> "Repeat: All"
                Player.REPEAT_MODE_ONE -> "Repeat: One"
                else -> "Repeat: Off"
            }
            Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestVideoMode(wantVideo: Boolean) {
        if (wantVideo == VideoPlaybackState.isVideoMode.value && !VideoPlaybackState.isLoadingVideo.value) {
            return
        }
        if (wantVideo) {
            hasRenderedFrameOnThisSurface = false
            VideoPlaybackState.attachTextureView(tvVideoSurface)
        } else if (isVideoFullscreen) {
            setVideoFullscreen(false)
        }
        val args = Bundle().apply {
            putBoolean(PlaybackService.EXTRA_WANT_VIDEO, wantVideo)
        }
        mediaController?.sendCustomCommand(PlaybackService.CMD_SET_VIDEO_MODE, args)
    }

    private fun styleVideoOverlayButtons() {
        fun circleBg() = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0x70000000)
            setStroke(dp(1), 0x29FFFFFF)
        }
        btnVideoPip.background = circleBg()
        btnVideoFullscreen.background = circleBg()
        tvVideoQualityChip.background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(0x70000000)
            setStroke(dp(1), 0x2EFFFFFF)
        }
    }

    private fun paintModeToggle(videoMode: Boolean, loading: Boolean) {
        val rOuter = dp(20).toFloat()
        val rInner = dp(6).toFloat()
        val inactiveFill = 0x24FFFFFF
        val inactiveTint = 0xEBFFFFFF.toInt()

        btnModeSong.background = GradientDrawable().apply {
            cornerRadii = floatArrayOf(rOuter, rOuter, rInner, rInner, rInner, rInner, rOuter, rOuter)
            setColor(if (!videoMode) ambientAccent else inactiveFill)
        }
        ImageViewCompat.setImageTintList(
            ivModeSong,
            ColorStateList.valueOf(if (!videoMode) ambientOnAccent else inactiveTint)
        )

        btnModeVideo.background = GradientDrawable().apply {
            cornerRadii = floatArrayOf(rInner, rInner, rOuter, rOuter, rOuter, rOuter, rInner, rInner)
            setColor(if (videoMode) ambientAccent else inactiveFill)
        }
        ivModeVideo.setImageResource(
            if (videoMode) R.drawable.ic_music_video_filled else R.drawable.ic_music_video
        )
        val videoTint = if (videoMode) ambientOnAccent else inactiveTint
        ImageViewCompat.setImageTintList(ivModeVideo, ColorStateList.valueOf(videoTint))
        pbModeVideoLoading.indeterminateTintList = ColorStateList.valueOf(videoTint)
        if (loading) {
            pbModeVideoLoading.visibility = View.VISIBLE
            ivModeVideo.visibility = View.INVISIBLE
        } else {
            pbModeVideoLoading.visibility = View.GONE
            ivModeVideo.visibility = View.VISIBLE
        }
    }

    private fun renderVideoModeUi() {
        val videoMode = VideoPlaybackState.isVideoMode.value
        val loading = VideoPlaybackState.isLoadingVideo.value
        val info = VideoPlaybackState.activeVideo.value
        paintModeToggle(videoMode = videoMode, loading = loading)

        val showVideoStage = videoMode && (info != null || !loading)
        if (showVideoStage) {
            VideoPlaybackState.attachTextureView(tvVideoSurface)
            artworkContainer.visibility = View.GONE
            if (videoContainer.visibility != View.VISIBLE) {
                videoContainer.visibility = View.VISIBLE
                setVideoOverlayVisibility(visible = !isInPipUi, animate = false)
                scheduleVideoOverlayAutoHide()
            }
            updateVideoContainerBounds()
        } else {
            if (!videoMode && isVideoFullscreen) {
                setVideoFullscreen(false)
            }
            videoContainer.removeCallbacks(hideOverlayRunnable)
            videoContainer.visibility = View.GONE
            artworkContainer.visibility = View.VISIBLE
        }
    }

    private fun renderActiveVideoInfo(info: VideoPlaybackState.ActiveVideoInfo?) {
        renderVideoModeUi()
        if (info == null) {
            tvVideoQualityChip.text = AccountPrefs.videoQuality.badge
            lastPosterUrl = null
            lastActiveVideoToken = ""
            hasRenderedFrameOnThisSurface = false
            return
        }
        val token = "${info.playingVideoId}:${info.quality.name}"
        if (token != lastActiveVideoToken || !info.firstFrameRendered) {
            lastActiveVideoToken = token
            if (!info.firstFrameRendered) {
                hasRenderedFrameOnThisSurface = false
            }
        }
        tvVideoQualityChip.text = info.resolutionLabel
        val poster = info.posterUrl ?: lastArtUrl
        if (!hasRenderedFrameOnThisSurface) {
            ivVideoPoster.animate().cancel()
            ivVideoPoster.alpha = 1f
            ivVideoPoster.visibility = View.VISIBLE
            if (poster != null && poster != lastPosterUrl) {
                lastPosterUrl = poster
                ivVideoPoster.load(poster) {
                    crossfade(false)
                }
            }
        } else {
            fadeOutVideoPoster()
        }
        updateVideoContainerBounds()
    }

    private fun fadeOutVideoPoster() {
        if (ivVideoPoster.visibility != View.VISIBLE || ivVideoPoster.alpha <= 0.01f) {
            ivVideoPoster.visibility = View.GONE
            return
        }
        ivVideoPoster.animate()
            .alpha(0f)
            .setDuration(140L)
            .withEndAction {
                if (hasRenderedFrameOnThisSurface) {
                    ivVideoPoster.visibility = View.GONE
                }
            }
            .start()
    }

    private fun updateVideoContainerBounds() {
        val stageW = mediaStage.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val stageH = mediaStage.height.takeIf { it > 0 } ?: return
        val info = VideoPlaybackState.activeVideo.value
        val vw = (info?.videoWidth ?: 16).coerceAtLeast(1)
        val vh = (info?.videoHeight ?: 9).coerceAtLeast(1)
        val ar = (vw.toFloat() / vh.toFloat()).coerceIn(0.55f, 2.45f)

        val lp = videoContainer.layoutParams as FrameLayout.LayoutParams
        val targetW: Int
        val targetH: Int
        if (isVideoFullscreen || isInPipUi) {
            val stageAr = stageW.toFloat() / stageH.toFloat()
            if (stageAr > ar) {
                targetH = stageH
                targetW = (stageH * ar).toInt().coerceAtMost(stageW)
            } else {
                targetW = stageW
                targetH = (stageW / ar).toInt().coerceAtMost(stageH)
            }
        } else {
            val fullWidthH = (stageW / ar).toInt()
            if (fullWidthH <= stageH) {
                targetW = ViewGroup.LayoutParams.MATCH_PARENT
                targetH = fullWidthH.coerceAtLeast(dp(160))
            } else {
                targetH = stageH
                targetW = (stageH * ar).toInt().coerceAtLeast(dp(140))
            }
        }
        if (lp.width != targetW || lp.height != targetH || lp.gravity != Gravity.CENTER) {
            lp.width = targetW
            lp.height = targetH
            lp.gravity = Gravity.CENTER
            videoContainer.layoutParams = lp
        }
    }

    private fun setVideoOverlayVisibility(visible: Boolean, animate: Boolean) {
        if (isInPipUi) {
            videoOverlayVisible = false
            videoOverlayControls.visibility = View.GONE
            return
        }
        videoOverlayVisible = visible
        videoOverlayControls.animate().cancel()
        if (!animate) {
            videoOverlayControls.alpha = if (visible) 1f else 0f
            videoOverlayControls.visibility = if (visible) View.VISIBLE else View.GONE
            return
        }
        if (visible) {
            videoOverlayControls.visibility = View.VISIBLE
            videoOverlayControls.animate().alpha(1f).setDuration(160L).start()
        } else {
            videoOverlayControls.animate().alpha(0f).setDuration(180L).withEndAction {
                if (!videoOverlayVisible) videoOverlayControls.visibility = View.GONE
            }.start()
        }
    }

    private fun scheduleVideoOverlayAutoHide() {
        videoContainer.removeCallbacks(hideOverlayRunnable)
        if (!isInPipUi && VideoPlaybackState.isVideoMode.value && mediaController?.isPlaying == true) {
            videoContainer.postDelayed(hideOverlayRunnable, 3_800L)
        }
    }

    private fun enterVideoPip() {
        if (!VideoPlaybackState.isVideoMode.value) return
        if (isVideoFullscreen) {
            setVideoFullscreen(false)
        }
        val info = VideoPlaybackState.activeVideo.value
        val rawW = (info?.videoWidth ?: 16).coerceAtLeast(1)
        val rawH = (info?.videoHeight ?: 9).coerceAtLeast(1)
        // Android PiP requires aspect ratio between 1:2.39 and 2.39:1
        val ratio = (rawW.toFloat() / rawH.toFloat()).coerceIn(0.42f, 2.38f)
        val safeRational = Rational((ratio * 1000f).toInt(), 1000)
        val params = PictureInPictureParams.Builder()
            .setAspectRatio(safeRational)
            .build()
        runCatching { enterPictureInPictureMode(params) }.onFailure {
            Toast.makeText(this, "Picture-in-Picture is not supported on this device", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setVideoFullscreen(fullscreen: Boolean) {
        if (isVideoFullscreen == fullscreen) return
        isVideoFullscreen = fullscreen
        fullscreenBackCallback.isEnabled = fullscreen
        btnVideoFullscreen.setImageResource(
            if (fullscreen) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen
        )
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        if (fullscreen) {
            insetsController.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            insetsController.show(WindowInsetsCompat.Type.systemBars())
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        applyChromeModeLayout()
        setVideoOverlayVisibility(visible = true, animate = false)
        scheduleVideoOverlayAutoHide()
    }

    private fun applyChromeModeLayout() {
        val videoOnly = isInPipUi || isVideoFullscreen
        if (videoOnly) {
            playerTopHeader.visibility = View.GONE
            playerBottomChrome.visibility = View.GONE
            rootContainer.setPadding(0, 0, 0, 0)
            rootContainer.setBackgroundColor(Color.BLACK)
        } else {
            playerTopHeader.visibility = View.VISIBLE
            playerBottomChrome.visibility = View.VISIBLE
            rootContainer.setPadding(
                0,
                basePadTop + lastSysInsets.top,
                0,
                basePadBottom + lastSysInsets.bottom
            )
            val restored = lastAmbientBackground
            if (restored != null) {
                rootContainer.background = restored
            } else {
                rootContainer.setBackgroundColor(ContextCompat.getColor(this, R.color.bg_dark))
            }
        }
        mediaStage.post { updateVideoContainerBounds() }
    }

    private fun showVideoQualityBottomSheet() {
        val dialog = BottomSheetDialog(this)
        dialog.window?.setBackgroundDrawable(
            android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
        )
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(24))
            background = GradientDrawable().apply {
                val r = dp(28).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setColor(ambientSurface)
            }
        }
        root.addView(View(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(3).toFloat()
                setColor(0x4DFFFFFF)
            }
        }, LinearLayout.LayoutParams(dp(36), dp(4)).apply {
            gravity = Gravity.CENTER
            bottomMargin = dp(14)
        })
        root.addView(TextView(this).apply {
            text = "Video quality"
            textSize = 20f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(4), 0, dp(4), dp(4))
        })
        root.addView(TextView(this).apply {
            text = "360p is default for instant startup · applies live"
            textSize = 12.5f
            setTextColor(0xB3FFFFFF.toInt())
            setPadding(dp(4), 0, dp(4), dp(14))
        })

        val selected = AccountPrefs.videoQuality
        VideoQuality.entries.forEach { tier ->
            val isSelected = tier == selected
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isFocusable = true
                setPadding(dp(14), dp(11), dp(14), dp(11))
                background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    if (isSelected) {
                        setColor(ambientAccent)
                    } else {
                        setColor(0x18FFFFFF)
                    }
                }
                setOnClickListener {
                    dialog.dismiss()
                    if (AccountPrefs.videoQuality != tier) {
                        AccountPrefs.videoQuality = tier
                        tvVideoQualityChip.text = tier.badge
                        mediaController?.sendCustomCommand(PlaybackService.CMD_APPLY_SETTINGS, Bundle.EMPTY)
                        runCatching {
                            startService(Intent(this@NowPlayingActivity, PlaybackService::class.java).apply {
                                action = PlaybackService.ACTION_APPLY_SETTINGS
                            })
                        }
                        Toast.makeText(
                            this@NowPlayingActivity,
                            "Video quality: ${tier.badge}",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
            val check = ImageView(this).apply {
                setImageResource(R.drawable.ic_check)
                visibility = if (isSelected) View.VISIBLE else View.INVISIBLE
                ImageViewCompat.setImageTintList(
                    this,
                    ColorStateList.valueOf(if (isSelected) ambientOnAccent else Color.WHITE)
                )
            }
            row.addView(check, LinearLayout.LayoutParams(dp(20), dp(20)))
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, 0, 0)
            }
            col.addView(TextView(this).apply {
                text = tier.title
                textSize = 14.5f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(if (isSelected) ambientOnAccent else Color.WHITE)
            })
            col.addView(TextView(this).apply {
                text = tier.description
                textSize = 12f
                setTextColor(if (isSelected) ambientOnAccent else 0xB3FFFFFF.toInt())
            })
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            root.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(7) })
        }

        dialog.setContentView(root)
        dialog.show()
    }

    private fun bounceView(view: View, scale: Float = 1.15f) {
        view.animate().scaleX(scale).scaleY(scale).setDuration(85).withEndAction {
            view.animate().scaleX(1f).scaleY(1f).setDuration(110).start()
        }.start()
    }

    private fun setPlayPauseGlyph(isPlaying: Boolean) {
        ivPlayPause.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        tvPlayPauseLabel.text = if (isPlaying) "Pause" else "Play"
    }

    private fun syncPlayPauseUi() {
        val c = mediaController
        val showPause = c != null && (c.isPlaying || (c.playWhenReady && c.playbackState == Player.STATE_BUFFERING))
        setPlayPauseGlyph(showPause)
    }

    /**
     * Paints one of the round toggles. On means filled with the artwork accent and a dark glyph -
     * the reference's state is legible at a glance precisely because the disc itself changes, not
     * only the icon colour, and there are no labels under these buttons to say it instead.
     */
    private fun paintToggle(container: View, icon: ImageView, active: Boolean) {
        if (active) {
            container.setBackgroundResource(R.drawable.bg_player_tile_active)
            container.backgroundTintList = ColorStateList.valueOf(ambientAccent)
            ImageViewCompat.setImageTintList(icon, ColorStateList.valueOf(ambientOnAccent))
        } else {
            container.setBackgroundResource(R.drawable.bg_player_tile)
            container.backgroundTintList = null
            ImageViewCompat.setImageTintList(icon, ColorStateList.valueOf(ambientAccent))
        }
    }

    /** Re-applies the current accent to everything that is tinted by the artwork. */
    private fun repaintAmbient() {
        val accent = ColorStateList.valueOf(ambientAccent)
        seekBar.progressTintList = accent
        seekBar.thumbTintList = accent
        pbBuffering.indeterminateTintList = accent
        btnPlayPause.backgroundTintList = accent
        tvSleepBadge.setTextColor(accent)
        tvLiveLyricLine.setTextColor(ambientAccent)
        paintModeToggle(
            videoMode = VideoPlaybackState.isVideoMode.value,
            loading = VideoPlaybackState.isLoadingVideo.value
        )
        updateShuffleUi(mediaController?.shuffleModeEnabled == true)
        mediaController?.let { updateRepeatUi(it.repeatMode) }
        paintToggle(actionSleepTimer, ivSleepTimer, SleepTimerManager.isActive)
    }

    private fun animateArtworkState(isPlaying: Boolean) {
        val target = if (isPlaying) 1.0f else 0.93f
        ivArtwork.animate()
            .scaleX(target)
            .scaleY(target)
            .setDuration(240)
            .start()
    }

    private fun syncAll() {
        val c = mediaController ?: return
        syncMetadata()
        syncPlayPauseUi()
        animateArtworkState(c.isPlaying)
        pbBuffering.visibility = if (c.playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
        updateRepeatUi(c.repeatMode)
        updateShuffleUi(c.shuffleModeEnabled)
        renderActiveVideoInfo(VideoPlaybackState.activeVideo.value)
        updateProgress()
        if (c.isPlaying) startProgressLoop()
    }

    private fun syncMetadata() {
        val c = mediaController ?: return
        val item = c.currentMediaItem
        val md = c.mediaMetadata
        tvTitle.text = md.title ?: ""
        tvArtist.text = md.artist ?: ""
        // Long titles and credit strings scroll into view rather than being cut at the column edge.
        tvTitle.startMarqueeOnOverflow()
        tvArtist.startMarqueeOnOverflow()
        tvContext.text = md.albumTitle?.toString()?.takeIf { it.isNotBlank() } ?: "Now playing"

        val mediaId = item?.mediaId
        val canonicalId = VideoPlaybackState.canonicalSongId(item)
        val fallbackUrl = if (canonicalId.length == 11) "https://i.ytimg.com/vi/$canonicalId/hqdefault.jpg" else null
        val artUrl = md.artworkUri?.toString()?.takeIf { it.isNotBlank() } ?: fallbackUrl
        if (artUrl != lastArtUrl) {
            lastArtUrl = artUrl
            loadArtworkWithFallback(artUrl, fallbackUrl)
        }

        if (canonicalId != loadedLyricsSongId) {
            loadedLyricsSongId = canonicalId
            currentLyrics = null
            lastDisplayedLyricIndex = -2
            tvLiveLyricLine.animate().cancel()
            tvLiveLyricLine.text = ""
            tvLiveLyricLine.visibility = View.GONE
            liveLyricsJob?.cancel()
            if (canonicalId.isNotBlank()) {
                val cached = SonicPulseEngine.peekCachedLyrics(canonicalId)
                if (cached != null) {
                    currentLyrics = cached
                    if (cached.isSynced && cached.lines.isNotEmpty()) {
                        tvLiveLyricLine.setTextColor(ambientAccent)
                        updateLiveLyric(mediaController?.currentPosition ?: 0L)
                    }
                } else {
                    liveLyricsJob = lifecycleScope.launch {
                        if (mediaController?.playbackState == Player.STATE_BUFFERING) {
                            delay(1_400L)
                        }
                        val res = runCatching { SonicPulseEngine.getLyrics(canonicalId) }.getOrNull()
                        if (canonicalId == loadedLyricsSongId) {
                            currentLyrics = res
                            if (res != null && res.isSynced && res.lines.isNotEmpty()) {
                                tvLiveLyricLine.setTextColor(ambientAccent)
                                updateLiveLyric(mediaController?.currentPosition ?: 0L)
                            }
                        }
                    }
                }
            }
        }

        val requestId = ++metadataRequestId
        lifecycleScope.launch {
            val favorite = mediaId != null && withContext(Dispatchers.IO) { libraryDb.isFavorite(mediaId) }
            // A slow DB read for the previous track must not overwrite the new track's state.
            if (requestId == metadataRequestId) {
                isCurrentFav = favorite
                updateFavoriteIcon()
            }
        }
    }

    private fun updateLiveLyric(posMs: Long) {
        val lyrics = currentLyrics
        if (lyrics == null || !lyrics.isSynced || lyrics.lines.isEmpty()) {
            if (tvLiveLyricLine.visibility != View.GONE) {
                tvLiveLyricLine.visibility = View.GONE
            }
            return
        }
        val lines = lyrics.lines
        val effectivePos = posMs + 140L
        var activeIdx = -1
        for (i in lines.indices) {
            if (lines[i].startMs <= effectivePos) {
                activeIdx = i
            } else {
                break
            }
        }
        if (tvLiveLyricLine.visibility != View.VISIBLE) {
            tvLiveLyricLine.visibility = View.VISIBLE
        }
        if (activeIdx == lastDisplayedLyricIndex) return
        lastDisplayedLyricIndex = activeIdx

        val nextText = if (activeIdx >= 0) {
            lines[activeIdx].text.ifBlank { "♪  ♪  ♪" }
        } else {
            "♪  ♪  ♪"
        }
        val targetAlpha = if (activeIdx >= 0 && lines[activeIdx].text.isNotBlank()) 1f else 0.58f
        tvLiveLyricLine.animate().cancel()
        if (tvLiveLyricLine.text.isNullOrBlank()) {
            tvLiveLyricLine.text = nextText
            tvLiveLyricLine.alpha = targetAlpha
        } else {
            tvLiveLyricLine.animate()
                .alpha(0.22f)
                .setDuration(65L)
                .withEndAction {
                    tvLiveLyricLine.text = nextText
                    tvLiveLyricLine.animate().alpha(targetAlpha).setDuration(135L).start()
                }
                .start()
        }
    }

    private fun loadArtworkWithFallback(primaryUrl: String?, fallbackUrl: String?) {
        ivArtwork.load(primaryUrl) {
            size(540, 540)
            allowHardware(false) // Required for Palette extraction
            crossfade(220)
            transformations(RoundedCornersTransformation(dp(ARTWORK_CORNER_DP).toFloat()))
            placeholder(R.drawable.bg_rounded)
            error(R.drawable.bg_rounded)
            target(
                onSuccess = { drawable ->
                    ivArtwork.setImageDrawable(drawable)
                    val bmp = (drawable as? BitmapDrawable)?.bitmap
                    if (bmp != null) applyAmbientGlassGradient(bmp)
                },
                onError = { drawable ->
                    if (!fallbackUrl.isNullOrBlank() && primaryUrl != fallbackUrl) {
                        loadArtworkWithFallback(fallbackUrl, null)
                    } else {
                        ivArtwork.setImageDrawable(drawable)
                    }
                }
            )
        }
    }

    private fun applyAmbientGlassGradient(bitmap: android.graphics.Bitmap) {
        Palette.from(bitmap).maximumColorCount(12).generate { palette ->
            val baseBg = ContextCompat.getColor(this, R.color.bg_dark)
            val dominant = palette?.getDarkMutedColor(
                palette.getDarkVibrantColor(palette.getDominantColor(baseBg))
            ) ?: baseBg
            val topColor = ColorUtils.blendARGB(dominant, Color.BLACK, 0.42f)
            val midColor = ColorUtils.blendARGB(dominant, baseBg, 0.72f)
            val gradient = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(topColor, midColor, baseBg)
            )
            lastAmbientBackground = gradient
            if (!isInPipUi && !isVideoFullscreen) {
                rootContainer.background = gradient
            }
            ambientSurface = ColorUtils.blendARGB(dominant, Color.BLACK, 0.62f)
            palette?.let { ambientAccent = readableAccent(it) }
            repaintAmbient()
        }
    }

    /**
     * The accent the reference uses is a soft, pale version of the cover's dominant hue - not the
     * saturated swatch Palette offers, and never so dark that a black label on it would be unreadable.
     * Saturation is capped and lightness floored in HSL, which keeps a green cover green and a purple
     * cover purple without any of them turning into a muddy mid-tone.
     */
    private fun readableAccent(palette: Palette): Int {
        val seed = palette.getLightVibrantColor(
            palette.getVibrantColor(palette.getDominantColor(Color.WHITE))
        )
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(seed, hsl)
        hsl[1] = hsl[1].coerceIn(0.18f, 0.46f)
        hsl[2] = hsl[2].coerceAtLeast(0.74f)
        return ColorUtils.HSLToColor(hsl)
    }

    private fun updateFavoriteIcon() {
        btnFavorite.setImageResource(
            if (isCurrentFav) R.drawable.ic_heart_filled else R.drawable.ic_heart_outline
        )
        val tint = if (isCurrentFav) {
            ContextCompat.getColor(this, R.color.accent_heart)
        } else {
            ContextCompat.getColor(this, R.color.text_primary)
        }
        ImageViewCompat.setImageTintList(btnFavorite, ColorStateList.valueOf(tint))
    }

    private fun updateShuffleUi(enabled: Boolean) {
        paintToggle(actionShuffle, ivShuffle, enabled)
    }

    private fun updateRepeatUi(repeatMode: Int) {
        ivRepeat.setImageResource(
            if (repeatMode == Player.REPEAT_MODE_ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat
        )
        paintToggle(actionRepeat, ivRepeat, repeatMode != Player.REPEAT_MODE_OFF)
    }

    private fun showSongOptions() {
        val song = currentSong()
        val task = song?.let { com.sonicpulse.music.download.SongDownloadManager.getTask(it.videoId) }
        val (downloadLabel, downloadIcon) = when (task?.status) {
            com.sonicpulse.music.download.DownloadStatus.DOWNLOADING -> {
                val pct = task.progressPercent
                val label = if (pct >= 0) "Downloading ($pct%) • Pause" else "Downloading… • Pause"
                label to R.drawable.ic_pause
            }
            com.sonicpulse.music.download.DownloadStatus.TAGGING ->
                "Saving to Music…" to R.drawable.ic_download
            com.sonicpulse.music.download.DownloadStatus.QUEUED ->
                "Queued • Pause download" to R.drawable.ic_pause
            com.sonicpulse.music.download.DownloadStatus.PAUSED -> {
                val pct = task.progressPercent
                val label = if (pct >= 0) "Paused ($pct%) • Resume" else "Resume download"
                label to R.drawable.ic_play
            }
            com.sonicpulse.music.download.DownloadStatus.FAILED ->
                "Download failed • Retry" to R.drawable.ic_download
            com.sonicpulse.music.download.DownloadStatus.COMPLETED ->
                "Downloaded • Remove" to R.drawable.ic_download_done
            null -> "Download" to R.drawable.ic_download
        }

        SoundState.init(applicationContext)
        val studioLabel = if (SoundState.enabled) {
            "Sound Studio • ${SoundState.activePresetLabel()}"
        } else {
            "Sound Studio (Effects)"
        }
        val videoQualLabel = "Video quality • ${AccountPrefs.videoQuality.badge}"
        val actions = mutableListOf(
            "studio" to (studioLabel to R.drawable.ic_tune),
            "video_quality" to (videoQualLabel to R.drawable.ic_music_video),
            "download" to (downloadLabel to downloadIcon),
            "details" to ("Song details" to R.drawable.ic_lyrics),
            "radio" to ("Start radio" to R.drawable.ic_trending),
            "playlist" to ("Add to playlist" to R.drawable.ic_add),
            "share" to ("Share" to R.drawable.ic_share),
            "sleep" to ("Sleep timer" to R.drawable.ic_timer),
            "queue" to ("Up next" to R.drawable.ic_queue),
        )
        val sheet = BottomSheetDialog(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(10), dp(22), dp(24))
            background = android.graphics.drawable.GradientDrawable().apply {
                val radius = dp(28).toFloat()
                cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
                setColor(ContextCompat.getColor(this@NowPlayingActivity, R.color.surface_dark))
            }
        }
        val handle = View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(3).toFloat()
                setColor(ContextCompat.getColor(this@NowPlayingActivity, R.color.text_muted))
            }
        }
        content.addView(handle, LinearLayout.LayoutParams(dp(36), dp(4)).apply {
            gravity = Gravity.CENTER
            bottomMargin = dp(16)
        })
        content.addView(TextView(this).apply {
            text = tvTitle.text.ifBlank { "Now playing" }
            textSize = 20f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(ContextCompat.getColor(this@NowPlayingActivity, R.color.text_primary))
            setPadding(0, 0, 0, dp(10))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        actions.forEach { (id, pair) ->
            val (label, icon) = pair
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isFocusable = true
                background = android.util.TypedValue().let { value ->
                    theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)
                    getDrawable(value.resourceId)
                }
                setPadding(dp(10), 0, dp(10), 0)
                setOnClickListener {
                    sheet.dismiss()
                    when (id) {
                        "studio" -> showSoundStudioSheet()
                        "video_quality" -> showVideoQualityBottomSheet()
                        "download" -> handleDownloadOptionClick(song)
                        "details" -> showSongDetails()
                        "radio" -> startRadioFromCurrentSong()
                        "playlist" -> showAddToPlaylist()
                        "share" -> btnShare.performClick()
                        "sleep" -> showSleepTimerDialog()
                        "queue" -> showQueueBottomSheet()
                    }
                }
            }
            val iconTint = when {
                id == "studio" && SoundState.enabled -> ContextCompat.getColor(this@NowPlayingActivity, R.color.studio_cyan)
                id == "video_quality" && VideoPlaybackState.isVideoMode.value -> ambientAccent
                id == "download" && task?.status == com.sonicpulse.music.download.DownloadStatus.COMPLETED -> Color.parseColor("#FFB74D")
                else -> ContextCompat.getColor(this@NowPlayingActivity, R.color.text_secondary)
            }
            val image = ImageView(this).apply {
                setImageResource(icon)
                ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(iconTint))
                contentDescription = null
            }
            row.addView(image, LinearLayout.LayoutParams(dp(24), dp(24)))
            row.addView(TextView(this).apply {
                text = label
                textSize = 16f
                setTextColor(ContextCompat.getColor(this@NowPlayingActivity, R.color.text_primary))
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18), 0, 0, 0)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            content.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)))
        }
        sheet.setContentView(content)
        sheet.show()
    }

    private fun showSoundStudioSheet() {
        val sheet = BottomSheetDialog(this)
        val sheetHeight = (resources.displayMetrics.heightPixels * 0.88f).toInt()
        val container = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                val r = dp(28).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setColor(ContextCompat.getColor(this@NowPlayingActivity, R.color.bg_dark))
            }
            setPadding(0, dp(6), 0, 0)
        }
        val studio = SoundTabView(this, showDoneButton = true).apply {
            onSoundChanged = {
                mediaController?.let { c ->
                    runCatching { c.playbackParameters = SoundState.playbackParameters() }
                    runCatching { c.sendCustomCommand(PlaybackService.CMD_SET_SOUND, Bundle.EMPTY) }
                }
            }
            onDone = { sheet.dismiss() }
        }
        container.addView(studio, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, sheetHeight))
        sheet.setContentView(container)
        sheet.setOnShowListener {
            sheet.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.let { bs ->
                bs.setBackgroundColor(Color.TRANSPARENT)
                BottomSheetBehavior.from(bs).apply {
                    state = BottomSheetBehavior.STATE_EXPANDED
                    skipCollapsed = true
                    isDraggable = false
                }
            }
        }
        sheet.show()
    }

    private fun handleDownloadOptionClick(song: SongItem?) {
        if (song == null || song.videoId.isBlank()) {
            Toast.makeText(this, "No active track to download", Toast.LENGTH_SHORT).show()
            return
        }
        requestDownloadPermissionsIfNeeded()
        val mgr = com.sonicpulse.music.download.SongDownloadManager
        mgr.init(applicationContext)
        val existing = mgr.getTask(song.videoId)
        when (existing?.status) {
            com.sonicpulse.music.download.DownloadStatus.DOWNLOADING,
            com.sonicpulse.music.download.DownloadStatus.QUEUED -> {
                mgr.pause(song.videoId)
                Toast.makeText(this, "Download paused", Toast.LENGTH_SHORT).show()
            }
            com.sonicpulse.music.download.DownloadStatus.TAGGING -> {
                Toast.makeText(this, "Saving song to Music/SonicPulse…", Toast.LENGTH_SHORT).show()
            }
            com.sonicpulse.music.download.DownloadStatus.PAUSED -> {
                mgr.resume(song.videoId)
                Toast.makeText(this, "Resuming download…", Toast.LENGTH_SHORT).show()
            }
            com.sonicpulse.music.download.DownloadStatus.FAILED -> {
                mgr.retry(song.videoId)
                Toast.makeText(this, "Retrying download…", Toast.LENGTH_SHORT).show()
            }
            com.sonicpulse.music.download.DownloadStatus.COMPLETED -> {
                AlertDialog.Builder(this)
                    .setTitle("Remove download?")
                    .setMessage("Delete \"${song.title}\" from device storage?")
                    .setPositiveButton("Delete") { _, _ ->
                        mgr.deleteDownloaded(song.videoId)
                        Toast.makeText(this, "Removed download", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Open Downloads") { _, _ ->
                        startActivity(Intent(this, DownloadsActivity::class.java))
                    }
                    .setNeutralButton("Cancel", null)
                    .show()
            }
            null -> {
                mgr.enqueue(song)
                Toast.makeText(this, "Downloading \"${song.title}\"…", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun requestDownloadPermissionsIfNeeded() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (needed.isNotEmpty()) {
            androidx.core.app.ActivityCompat.requestPermissions(this, needed.toTypedArray(), 9021)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun currentSong(): SongItem? {
        val item = mediaController?.currentMediaItem ?: return null
        val metadata = item.mediaMetadata
        val canonicalId = com.sonicpulse.music.player.VideoPlaybackState.canonicalSongId(item)
            .ifBlank { SongItem.extractVideoId(item.mediaId) }
        val originDur = metadata.extras?.getLong("originDurationSec", 0L)?.takeIf { it > 0L }
        return SongItem(
            videoId = canonicalId,
            title = metadata.title?.toString().orEmpty(),
            artist = metadata.artist?.toString().orEmpty(),
            url = SongItem.normalizeUrl(canonicalId),
            thumbnailUrl = metadata.artworkUri?.toString(),
            durationSec = originDur ?: (metadata.extras?.getLong("durationSec", 0L) ?: 0L)
        )
    }

    private fun startRadioFromCurrentSong() {
        val song = currentSong() ?: return
        lifecycleScope.launch {
            runCatching {
                withContext(Dispatchers.IO) { SonicPulseEngine.getRadioQueue(videoId = song.videoId) }
            }.onSuccess { page ->
                val queue = (listOf(song) + page.songs).distinctBy { it.videoId }
                val items = queue.map { entry ->
                    val extras = Bundle().apply { putLong("durationSec", entry.durationSec) }
                    val metadata = MediaMetadata.Builder()
                        .setTitle(entry.title)
                        .setArtist(entry.artist)
                        .setExtras(extras)
                        .apply { entry.thumbnailUrl?.let { setArtworkUri(Uri.parse(it)) } }
                        .build()
                    MediaItem.Builder().setMediaId(entry.url).setUri(entry.url).setMediaMetadata(metadata).build()
                }
                mediaController?.let { controller ->
                    controller.sendCustomCommand(PlaybackService.CMD_RESET_RADIO_STATE, Bundle.EMPTY)
                    controller.setMediaItems(items, 0, 0L)
                    controller.prepare()
                    controller.play()
                }
            }.onFailure { Toast.makeText(this@NowPlayingActivity, "Could not start radio", Toast.LENGTH_SHORT).show() }
        }
    }

    private data class PlaylistOption(val card: BrowseCardItem, val local: Boolean, val songCount: Int)

    private var isAddingToPlaylist = false

    /**
     * Playlist picker for the playing track. Before, this listed only SonicPulse's own local
     * tables — so anyone signed in (whose playlists live on YouTube Music, including playlists
     * created from the Library tab) hit "Create a local playlist in Library first". Now the
     * account playlists are listed too, and picking one writes through `browse/edit_playlist`
     * so the song appears on every device on that YouTube Music account.
     */
    private fun showAddToPlaylist() {
        val song = currentSong() ?: return
        val sheet = BottomSheetDialog(this)
        val content = playlistSheetShell("Add to playlist", song.title)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // Wrap the list so a long playlist library stays usable: it grows with the rows but is
        // capped at 45% of the screen, and BottomSheetDialog clips anything past its own height.
        val maxListHeight = (resources.displayMetrics.heightPixels * 0.45f).toInt()
        val listScroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(
                    widthMeasureSpec,
                    View.MeasureSpec.makeMeasureSpec(maxListHeight, View.MeasureSpec.AT_MOST)
                )
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            addView(
                list,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }
        val status = TextView(this).apply {
            textSize = 13.5f
            setTextColor(ContextCompat.getColor(this@NowPlayingActivity, R.color.text_secondary))
            setPadding(0, dp(14), 0, dp(6))
            text = "Loading playlists…"
        }

        fun add(option: PlaylistOption) {
            if (isAddingToPlaylist) return
            if (!option.local && song.videoId.isBlank()) {
                Toast.makeText(
                    this@NowPlayingActivity,
                    "This track has no YouTube video id, so it can't sync to a playlist",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            isAddingToPlaylist = true
            status.visibility = View.VISIBLE
            status.text = "Adding to ${option.card.title}…"
            lifecycleScope.launch {
                val outcome = withContext(Dispatchers.IO) {
                    if (option.local) {
                        runCatching { libraryDb.addSongToLocalPlaylist(option.card.browseId, song) }
                    } else {
                        SonicPulseEngine.addToRemotePlaylist(option.card.browseId, song.videoId)
                    }
                }
                isAddingToPlaylist = false
                val message = outcome.fold(
                    {
                        if (option.local) "Added to ${option.card.title}"
                        else "Added to ${option.card.title} · synced to YouTube Music"
                    },
                    { "Could not add: ${it.localizedMessage ?: "unknown error"}" }
                )
                Toast.makeText(this@NowPlayingActivity, message, Toast.LENGTH_SHORT).show()
                status.text = if (outcome.isSuccess) message else "Adding failed — try another playlist"
                if (outcome.isSuccess) {
                    delay(420L)
                    sheet.dismiss()
                }
            }
        }

        content.addView(
            playlistActionRow(
                icon = R.drawable.ic_add,
                title = "New playlist",
                subtitle = if (AccountPrefs.isLoggedIn()) {
                    "Create it on your YouTube Music account"
                } else {
                    "Saved on this device (sign in to sync)"
                }
            ) {
                createPlaylistAndAdd(song) { created -> add(created) }
            }
        )
        content.addView(
            listScroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        content.addView(status)
        sheet.setContentView(content)
        sheet.show()

        lifecycleScope.launch {
            val options = withContext(Dispatchers.IO) { loadPlaylistOptions() }
            if (options.isEmpty()) {
                status.text = "No playlists yet — create one above"
            } else {
                status.visibility = View.GONE
                options.take(20).forEach { option ->
                    list.addView(
                        playlistActionRow(
                            icon = if (option.local) R.drawable.ic_library else R.drawable.ic_queue,
                            thumbnailUrl = option.card.thumbnailUrl,
                            title = option.card.title,
                            subtitle = if (option.local) {
                                "${option.songCount} songs • On this device"
                            } else {
                                "YouTube Music"
                            }
                        ) { add(option) }
                    )
                }
            }
        }
    }

    private suspend fun loadPlaylistOptions(): List<PlaylistOption> = withContext(Dispatchers.IO) {
        val local = runCatching { libraryDb.getLocalPlaylists() }.getOrDefault(emptyList())
            .map { card ->
                PlaylistOption(
                    card = card,
                    local = true,
                    songCount = card.subtitle.substringBefore(" songs").trim().toIntOrNull() ?: 0
                )
            }
        val remote = if (AccountPrefs.isLoggedIn()) {
            runCatching { SonicPulseEngine.getUserPlaylists() }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val remoteOptions = remote
            .filter { SonicPulseEngine.isEditablePlaylist(it.browseId) }
            .filterNot { remoteCard -> local.any { it.card.browseId == remoteCard.browseId } }
            .map { PlaylistOption(it, local = false, songCount = 0) }
        local + remoteOptions
    }

    private fun playlistSheetShell(title: String, subtitle: String): LinearLayout {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(10), dp(22), dp(20))
            background = GradientDrawable().apply {
                val radius = dp(28).toFloat()
                cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
                setColor(ContextCompat.getColor(this@NowPlayingActivity, R.color.surface_dark))
            }
        }
        val handle = View(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(3).toFloat()
                setColor(ContextCompat.getColor(this@NowPlayingActivity, R.color.text_muted))
            }
        }
        content.addView(handle, LinearLayout.LayoutParams(dp(36), dp(4)).apply {
            gravity = Gravity.CENTER
            bottomMargin = dp(16)
        })
        content.addView(TextView(this).apply {
            text = title
            textSize = 20f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(ContextCompat.getColor(this@NowPlayingActivity, R.color.text_primary))
            setPadding(0, 0, 0, dp(2))
        })
        content.addView(TextView(this).apply {
            text = subtitle
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@NowPlayingActivity, R.color.text_muted))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, 0, 0, dp(12))
        })
        return content
    }

    private fun playlistActionRow(
        icon: Int,
        title: String,
        subtitle: String,
        thumbnailUrl: String? = null,
        onClick: () -> Unit
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            background = android.util.TypedValue().let { value ->
                theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)
                getDrawable(value.resourceId)
            }
            setPadding(dp(6), dp(11), dp(6), dp(11))
            setOnClickListener { onClick() }
        }
        val art = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageResource(icon)
            ImageViewCompat.setImageTintList(
                this,
                ColorStateList.valueOf(ContextCompat.getColor(this@NowPlayingActivity, R.color.text_secondary))
            )
            background = GradientDrawable().apply {
                cornerRadius = dp(9).toFloat()
                setColor(ContextCompat.getColor(this@NowPlayingActivity, R.color.surface_elevated))
            }
            setPadding(dp(9), dp(9), dp(9), dp(9))
        }
        if (!thumbnailUrl.isNullOrBlank()) {
            art.setPadding(0, 0, 0, 0)
            art.background = GradientDrawable().apply {
                cornerRadius = dp(9).toFloat()
                setColor(ContextCompat.getColor(this@NowPlayingActivity, R.color.surface_dark))
            }
            ImageViewCompat.setImageTintList(art, null)
            art.load(thumbnailUrl) {
                size(96, 96)
                crossfade(false)
                transformations(RoundedCornersTransformation(dp(12).toFloat()))
                placeholder(icon)
                error(icon)
            }
        }
        row.addView(art, LinearLayout.LayoutParams(dp(40), dp(40)))
        row.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(this@NowPlayingActivity).apply {
                    text = title
                    textSize = 15f
                    setTextColor(ContextCompat.getColor(this@NowPlayingActivity, R.color.text_primary))
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                addView(TextView(this@NowPlayingActivity).apply {
                    text = subtitle
                    textSize = 12f
                    setTextColor(ContextCompat.getColor(this@NowPlayingActivity, R.color.text_muted))
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(14)
            }
        )
        return row
    }

    /** Creates a playlist on the YouTube Music account when signed in, otherwise locally. */
    private fun createPlaylistAndAdd(song: SongItem, onCreated: (PlaylistOption) -> Unit) {
        AppDialogs.showNewPlaylist(
            activity = this,
            onAccount = SonicPulseEngine.canSyncAccount(),
            presetName = ""
        ) { title ->
            lifecycleScope.launch {
                val created = withContext(Dispatchers.IO) {
                    val remoteId = if (SonicPulseEngine.canSyncAccount()) {
                        runCatching { SonicPulseEngine.createRemotePlaylist(title) }
                            .getOrNull()?.getOrNull()
                    } else {
                        null
                    }
                    if (remoteId != null) {
                        BrowseCardItem(
                            browseId = "VL$remoteId",
                            title = title,
                            subtitle = "YouTube Music Playlist",
                            thumbnailUrl = null
                        )
                    } else {
                        libraryDb.createLocalPlaylist(title)
                    }
                }
                val onAccount = !created.browseId.startsWith("LOCAL_PL_")
                Toast.makeText(
                    this@NowPlayingActivity,
                    if (onAccount) "Created \"$title\" on YouTube Music" else "Created \"$title\"",
                    Toast.LENGTH_SHORT
                ).show()
                onCreated(PlaylistOption(card = created, local = !onAccount, songCount = 0))
            }
        }
    }


    private fun showSongDetails() {
        val song = currentSong() ?: return
        val duration = if (song.durationSec > 0) formatTime(song.durationSec * 1000L) else "Unknown"
        val details = mutableListOf(
            "Title" to song.title,
            "Artist" to song.artist,
            "Album" to (mediaController?.mediaMetadata?.albumTitle?.toString() ?: "YouTube Music"),
            "Duration" to duration,
            "Media ID" to song.videoId,
            "Source" to "YouTube Music"
        )
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 10, 24, 24)
        }
        fun renderDetails() {
            content.removeAllViews()
            details.forEach { (label, value) ->
                content.addView(TextView(this).apply {
                    text = label
                    textSize = 13f
                    setTextColor(ContextCompat.getColor(this@NowPlayingActivity, R.color.text_secondary))
                    setPadding(0, 12, 0, 2)
                })
                content.addView(TextView(this).apply {
                    text = value.ifBlank { "Unknown" }
                    textSize = 16f
                    setTextColor(ContextCompat.getColor(this@NowPlayingActivity, R.color.text_primary))
                    setPadding(0, 0, 0, 6)
                })
            }
        }
        renderDetails()
        val scroll = ScrollView(this).apply { addView(content) }
        val dialog = BottomSheetDialog(this).apply { setContentView(scroll) }
        dialog.show()
        lifecycleScope.launch {
            val stream = withContext(Dispatchers.IO) {
                runCatching {
                    val effectiveQuality = com.sonicpulse.music.data.NetworkQualityMonitor.resolveEffectiveQuality(
                        AccountPrefs.audioQuality
                    )
                    SonicPulseEngine.streamResolver.resolve(
                        videoId = song.videoId,
                        audioQuality = effectiveQuality
                    )
                }.getOrNull()
            }
            if (stream != null && dialog.isShowing) {
                details += listOf(
                    "Client" to stream.clientName,
                    "Profile" to stream.profileId,
                    "Itag" to (stream.itag?.toString() ?: "Unknown"),
                    "MIME type" to (stream.mimeType ?: "Unknown"),
                    "Bitrate" to (stream.bitrate?.let { "${it / 1000} kbps" } ?: "Unknown"),
                    "File size" to (stream.contentLengthBytes?.let { "%.1f MB".format(it / 1_048_576f) } ?: "Unknown")
                )
                renderDetails()
            }
        }
    }

    /**
     * Sleep timer, built to the reference sheet: moon, title, two black wheel cards with the captions
     * under them, an "End of song" chip, then "Advanced options" as its own card that folds out two
     * more cards, and Reset / Cancel / OK along the bottom.
     *
     * Colours are measured from the screenshot rather than guessed: the sheet is the artwork-darkened
     * surface, the cards inside it are pure black, and the chip/chevron fill is the accent at about
     * 18%. Everything accent-coloured comes from the artwork so a pink cover gives a pink sheet.
     *
     * It opens pre-filled from whatever is already running, so re-opening shows the time that is left
     * instead of an arbitrary default.
     */
    private fun showSleepTimerDialog() {
        val dialog = BottomSheetDialog(this)
        dialog.window?.setBackgroundDrawable(
            android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
        )
        val running = SleepTimerManager.remainingMs.value
        val endOfSongActive = running == -1L
        val accent = ambientAccent
        val chipFill = ColorUtils.setAlphaComponent(accent, 46)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(16))
            background = GradientDrawable().apply {
                val radius = dp(28).toFloat()
                cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
                setColor(ambientSurface)
            }
        }
        root.addView(View(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(3).toFloat()
                setColor(0x4DFFFFFF)
            }
        }, LinearLayout.LayoutParams(dp(38), dp(4)).apply {
            gravity = Gravity.CENTER
            bottomMargin = dp(10)
        })
        root.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_moon)
            ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(accent))
            contentDescription = null
        }, LinearLayout.LayoutParams(dp(28), dp(28)).apply {
            gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = "Sleep timer"
            textSize = 25f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(18))
        })

        // ── the two wheels ──────────────────────────────────────────────────────────────────────
        val wheels = ArrayList<SleepWheelView>()
        val wheelRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        fun wheel(caption: String, max: Int, initial: Int): SleepWheelView {
            val column = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
            }
            val cardSize = dp(124)
            val card = FrameLayout(this).apply {
                setBackgroundResource(R.drawable.bg_sheet_wheel)
                // The wheel is three 46dp rows and the card is deliberately shorter, so clipping to the
                // card's outline is what cuts the outer digits — exactly how the reference cuts them.
                clipToOutline = true
            }
            // NumberPicker was tried first and abandoned: its digit size lives in a private styleable,
            // so the centre number stayed at the platform default and the neighbour rows never had room
            // to draw. SleepWheelView paints the three rows itself and wraps.
            val picker = SleepWheelView(this, caption).apply { setRange(0, max, initial) }
            wheels.add(picker)
            card.addView(
                picker,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            )
            column.addView(card, LinearLayout.LayoutParams(cardSize, cardSize))
            column.addView(TextView(this).apply {
                text = caption
                textSize = 13f
                setTextColor(0xB3FFFFFF.toInt())
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, 0)
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            wheelRow.addView(column, LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(4); marginEnd = dp(4) })
            return picker
        }
        val remainingMin = if (running > 0L) (running / 60_000L).toInt() else 15
        val hours = wheel("Hour", 23, if (running > 0L) remainingMin / 60 else 0)
        wheelRow.addView(TextView(this).apply {
            text = ":"
            textSize = 34f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            // The colon sits on the card, not on the caption row beneath it.
            setPadding(0, 0, 0, dp(22))
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(122)
        ))
        val minutes = wheel("Minute", 59, if (running > 0L) remainingMin % 60 else 15)
        root.addView(wheelRow)

        // ── end of song, as a chip rather than a checkbox ───────────────────────────────────────
        // Built in two steps: a local function cannot be referenced from a lambda declared above it,
        // and painting the chip needs the chip to exist.
        var endOfSong = endOfSongActive
        val endChip = TextView(this)
        fun paintEndChip() {
            // setBackgroundColor() would swap the rounded drawable out for a ColorDrawable, i.e. a
            // rectangle. The shape has to survive the repaint, so its colour is changed in place.
            val shape = endChip.background as? GradientDrawable ?: GradientDrawable().apply {
                cornerRadius = dp(100).toFloat()
            }
            shape.setColor(if (endOfSong) accent else chipFill)
            endChip.background = shape
            endChip.setTextColor(if (endOfSong) ambientOnAccent else Color.WHITE)
        }
        fun dimWheels(dim: Boolean) {
            // Disabling the container does not disable its children, so the wheels themselves are
            // turned off; otherwise the time keeps scrolling behind a chip that says it is moot.
            wheels.forEach { it.isEnabled = !dim }
        }
        endChip.apply {
            text = "End of song"
            textSize = 14f
            gravity = Gravity.CENTER
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(24), dp(12), dp(24), dp(12))
            isClickable = true
            background = GradientDrawable().apply {
                cornerRadius = dp(100).toFloat()
            }
            setOnClickListener {
                endOfSong = !endOfSong
                paintEndChip()
                dimWheels(endOfSong)
            }
        }
        root.addView(endChip, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.CENTER
            topMargin = dp(16)
        })
        paintEndChip()
        if (endOfSong) dimWheels(true)

        // ── advanced options: a header card that folds out two more cards ────────────────────────
        val advancedBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            alpha = 0f
        }
        fun advancedCard(): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_sheet_wheel)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        fun checkRow(label: String, initial: Boolean): CheckBox = CheckBox(this).apply {
            text = label
            textSize = 15f
            setTextColor(Color.WHITE)
            isChecked = initial
            buttonTintList = ColorStateList.valueOf(accent)
        }
        val stopWhenDone = checkRow("Stop timer at end of current song when timer ends", true)
        val fadeOut = checkRow("Fade out in final minute", true)
        advancedBody.addView(advancedCard().apply {
            addView(stopWhenDone, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })
        advancedBody.addView(advancedCard().apply {
            addView(fadeOut, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })

        val chevron = ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron_down)
            ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(accent))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(chipFill)
            }
            setPadding(dp(9), dp(9), dp(9), dp(9))
        }
        val advancedHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_sheet_wheel)
            setPadding(dp(16), dp(16), dp(14), dp(16))
            isClickable = true
            setOnClickListener {
                val open = advancedBody.visibility != View.VISIBLE
                chevron.animate().rotation(if (open) 180f else 0f).setDuration(180).start()
                if (open) {
                    advancedBody.visibility = View.VISIBLE
                    advancedBody.alpha = 0f
                    advancedBody.animate().alpha(1f).setStartDelay(60).setDuration(160).start()
                } else {
                    // Collapse only after the fade, otherwise the cards snap shut mid-animation.
                    advancedBody.animate().alpha(0f).setDuration(140)
                        .withEndAction { advancedBody.visibility = View.GONE }.start()
                }
            }
            addView(TextView(this@NowPlayingActivity).apply {
                text = "Advanced options"
                textSize = 16f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(Color.WHITE)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(chevron)
        }
        root.addView(advancedHead, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(18) })
        root.addView(advancedBody, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        // ── actions ─────────────────────────────────────────────────────────────────────────────
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(20), dp(2), dp(2))
        }
        fun timerAction(label: String, filled: Boolean, onClick: () -> Unit) = TextView(this).apply {
            text = label
            textSize = 15f
            gravity = Gravity.CENTER
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(22), dp(12), dp(22), dp(12))
            isClickable = true
            if (filled) {
                background = GradientDrawable().apply {
                    cornerRadius = dp(100).toFloat()
                    setColor(accent)
                }
                setTextColor(ambientOnAccent)
            } else {
                setBackgroundResource(R.drawable.bg_sheet_outline)
                setTextColor(Color.WHITE)
            }
            setOnClickListener { onClick() }
        }
        actions.addView(timerAction("Reset", false) {
            SleepTimerManager.cancel()
            Toast.makeText(this, "Sleep timer reset", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        actions.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        actions.addView(timerAction("Cancel", false) { dialog.dismiss() },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(10) })
        actions.addView(timerAction("OK", true) {
            val fade = fadeOut.isChecked
            if (endOfSong) {
                SleepTimerManager.startAtEndOfSong(stopWhenDone.isChecked, fade)
                Toast.makeText(this, "Timer will stop after this song", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            } else {
                val total = hours.value * 60 + minutes.value
                if (total > 0) {
                    SleepTimerManager.start(total, stopWhenDone.isChecked, fade)
                    Toast.makeText(this, "Sleep timer set", Toast.LENGTH_SHORT).show()
                    dialog.dismiss()
                } else {
                    Toast.makeText(this, "Choose a timer duration", Toast.LENGTH_SHORT).show()
                }
            }
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(10) })
        root.addView(actions)

        dialog.setContentView(root)
        expandSheetToFullWidth(dialog)
        dialog.show()
    }

    /**
     * The per-row overflow menu, drawn by hand instead of using android.widget.PopupMenu.
     *
     * The platform popup arrives as a square-cornered system panel with its own text size and shadow —
     * the one element on this screen that belongs to no part of the design — and it cannot be reliably
     * restyled from app code across API levels. A focusable PopupWindow gives the identical behaviour
     * (tap outside dismisses, back closes) on the sheet's own card: 16dp corner, hairline edge, icon
     * rows in the artwork accent, and a fade so it does not just appear.
     */
    /**
     * The row menu, built from the same rounded card the rest of the app uses.
     *
     * It lives in [RowMenu] rather than here because both screens need the identical panel — window-shaped
     * background for the shadow, right-aligned against the anchor, fade in — and a second copy is how the
     * two menus would drift apart.
     */
    private fun showRowMenu(anchor: View, actions: List<RowAction>) {
        RowMenu.show(this, anchor, actions)
    }

    /**
     * Shapes every sheet on this screen the way the reference sheets are shaped: full-bleed, opened
     * straight into the expanded state, and tall enough that the up-next list gets a real number of
     * rows instead of a scrollable strip.
     *
     * Material sizes the sheet from what the content asks for, and a programmatically built view tends
     * to wrap; its own background also paints a rounded panel behind ours, so both are cleared here.
     */
    private fun expandSheetToFullWidth(dialog: BottomSheetDialog, peekFraction: Float = 0.86f) {
        val sheet = dialog.findViewById<View>(
            com.google.android.material.R.id.design_bottom_sheet
        ) ?: return
        val params = sheet.layoutParams
        if (params != null) {
            params.width = ViewGroup.LayoutParams.MATCH_PARENT
            if (params is FrameLayout.LayoutParams) {
                params.marginStart = 0
                params.marginEnd = 0
            }
            sheet.layoutParams = params
        }
        sheet.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        // The behaviour only exists once the sheet has been attached, so the shape is applied on show.
        dialog.setOnShowListener {
            runCatching {
                val behavior = BottomSheetBehavior.from(sheet)
                behavior.peekHeight = (resources.displayMetrics.heightPixels * peekFraction).toInt()
                behavior.isHideable = false
                behavior.state = BottomSheetBehavior.STATE_EXPANDED
            }
        }
        sheet.requestLayout()
    }

    private fun showQueueBottomSheet() {
        val c = mediaController ?: return
        val count = c.mediaItemCount
        if (count == 0) {
            Toast.makeText(this, "Queue is empty", Toast.LENGTH_SHORT).show()
            return
        }

        val dialog = BottomSheetDialog(this)
        dialog.window?.setBackgroundDrawable(
            android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
        )

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, dp(10))
            background = GradientDrawable().apply {
                val radius = dp(28).toFloat()
                cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
                setColor(ambientSurface)
            }
        }
        root.addView(View(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(3).toFloat()
                setColor(0x4DFFFFFF)
            }
        }, LinearLayout.LayoutParams(dp(38), dp(4)).apply {
            gravity = Gravity.CENTER
            bottomMargin = dp(14)
        })
        val heading = TextView(this).apply {
            text = c.mediaMetadata.albumTitle?.toString()?.takeIf { it.isNotBlank() } ?: "Up next"
            textSize = 21f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(20), 0, dp(20), dp(2))
        }
        val subheading = TextView(this).apply {
            textSize = 13f
            setTextColor(0xB3FFFFFF.toInt())
            maxLines = 1
            setPadding(dp(20), 0, dp(20), dp(14))
        }
        root.addView(heading)
        root.addView(subheading)

        // A slot for the refresh action, filled in once the adapter exists: Kotlin will not let a
        // chip declared above the adapter reach forward to it.
        var filterMode = 0
        var redraw: () -> Unit = {}
        val chips = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(20), 0, dp(20), dp(10))
        }
        root.addView(chips)
        // Pairs the view with the filter it stands for, so painting the selection never has to ask
        // a helper declared further down the function.
        val chipViews = ArrayList<Pair<TextView, Int>>()
        fun paintChips() {
            chipViews.forEach { (chip, tag) ->
                val on = tag == filterMode
                chip.setBackgroundResource(
                    if (on) R.drawable.bg_sheet_chip_active else R.drawable.bg_sheet_chip
                )
                chip.backgroundTintList = if (on) ColorStateList.valueOf(ambientAccent) else null
                chip.setTextColor(if (on) ambientOnAccent else 0xCCFFFFFF.toInt())
            }
        }

        val queueItems = (0 until count).map { c.getMediaItemAt(it) }.toMutableList()
        val visible = mutableListOf<Int>()
        var isRequestingMore = false

        fun queueLabel(): String {
            var totalMs = 0L
            queueItems.forEach { item ->
                val fromMeta = item.mediaMetadata.durationMs ?: 0L
                val fromExtras = item.mediaMetadata.extras?.getLong("durationSec", 0L) ?: 0L
                totalMs += if (fromMeta > 0L) fromMeta else fromExtras * 1000L
            }
            val tracks = "${queueItems.size} track" + if (queueItems.size == 1) "" else "s"
            return if (totalMs > 0L) "$tracks  -  ${formatTime(totalMs)}" else tracks
        }

        fun rebuild() {
            visible.clear()
            val current = c.currentMediaItemIndex
            for (i in queueItems.indices) {
                val keep = when (filterMode) {
                    1 -> i > current
                    2 -> i < current
                    else -> true
                }
                if (keep) visible.add(i)
            }
        }
        rebuild()

        val lm = LinearLayoutManager(this@NowPlayingActivity)
        val rv = RecyclerView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.66f).toInt()
            )
            layoutManager = lm
            clipToPadding = false
            setPadding(dp(8), 0, dp(8), dp(6))
        }
        val loadingFooter = ProgressBar(this).apply {
            isIndeterminate = true
            visibility = View.GONE
            setPadding(0, dp(10), 0, dp(10))
        }

        val adapter = object : RecyclerView.Adapter<QueueVH>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): QueueVH =
                QueueVH(
                    LayoutInflater.from(parent.context)
                        .inflate(R.layout.item_queue_song, parent, false)
                )

            override fun onBindViewHolder(holder: QueueVH, position: Int) {
                val idx = visible[position]
                val item = queueItems[idx]
                val isCurrent = idx == c.currentMediaItemIndex
                // The reference paints the playing row as a solid accent capsule with dark ink inside
                // it, and every other row as a barely-there card whose artist line carries the accent.
                holder.itemView.setBackgroundResource(
                    if (isCurrent) R.drawable.bg_queue_current else R.drawable.bg_queue_row
                )
                holder.itemView.backgroundTintList =
                    if (isCurrent) ColorStateList.valueOf(ambientAccent) else null
                val onRow = if (isCurrent) ambientOnAccent else Color.WHITE
                val onRowMuted = if (isCurrent) ambientOnAccent else ambientAccent
                holder.tvCurrentBadge.visibility = if (isCurrent) View.VISIBLE else View.GONE
                holder.tvCurrentBadge.setTextColor(onRow)
                holder.tvTitle.text = item.mediaMetadata.title ?: ""
                holder.tvTitle.setTextColor(onRow)
                holder.tvArtist.text = item.mediaMetadata.artist ?: ""
                holder.tvArtist.setTextColor(onRowMuted)
                val metaMs = item.mediaMetadata.durationMs ?: 0L
                val duration = if (metaMs > 0L) metaMs
                else (item.mediaMetadata.extras?.getLong("durationSec", 0L) ?: 0L) * 1000L
                holder.tvQueueDuration.text = if (duration > 0L) "  -  ${formatTime(duration)}" else ""
                holder.tvQueueDuration.setTextColor(onRowMuted)
                ImageViewCompat.setImageTintList(holder.btnRemove, ColorStateList.valueOf(onRow))
                holder.btnRemove.contentDescription =
                    if (isCurrent) "Playing now" else "Options for this track"
                val vid = SongItem.extractVideoId(item.mediaId)
                val thumbUrl = item.mediaMetadata.artworkUri?.toString()?.takeIf { it.isNotBlank() }
                    ?: if (vid.length == 11) "https://i.ytimg.com/vi/$vid/hqdefault.jpg" else null
                holder.ivThumb.load(thumbUrl) {
                    size(120, 120)
                    crossfade(false)
                    transformations(RoundedCornersTransformation(dp(10).toFloat()))
                    placeholder(R.drawable.bg_rounded)
                    error(R.drawable.bg_rounded)
                }
                holder.itemView.setOnClickListener {
                    val pos = holder.bindingAdapterPosition
                    if (pos in visible.indices) {
                        c.seekTo(visible[pos], 0L)
                        c.play()
                        redraw()
                    }
                }
                holder.btnRemove.setOnClickListener { anchor ->
                    val pos = holder.bindingAdapterPosition
                    if (pos !in visible.indices) return@setOnClickListener
                    val target = visible[pos]
                    val actions = ArrayList<RowAction>()
                    if (target != c.currentMediaItemIndex) {
                        actions.add(RowAction("Play now", R.drawable.ic_play, ambientAccent) {
                            c.seekTo(target, 0L)
                            c.play()
                            redraw()
                        })
                    }
                    if (c.mediaItemCount > 1) {
                        actions.add(RowAction("Remove from queue", R.drawable.ic_close, 0xB3FFFFFF.toInt()) {
                            c.removeMediaItem(target)
                            queueItems.removeAt(target)
                            redraw()
                            subheading.text = queueLabel()
                        })
                    }
                    if (actions.isNotEmpty()) showRowMenu(anchor, actions)
                }
            }

            override fun getItemCount(): Int = visible.size
        }
        redraw = {
            rebuild()
            adapter.notifyDataSetChanged()
        }

        listOf("All", "Up next", "Played").forEachIndexed { tag, label ->
            val chip = TextView(this).apply {
                text = label
                textSize = 13f
                gravity = Gravity.CENTER
                maxLines = 1
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(dp(16), dp(9), dp(16), dp(9))
                isClickable = true
                setBackgroundResource(R.drawable.bg_sheet_chip)
                setOnClickListener {
                    if (filterMode != tag) {
                        filterMode = tag
                        paintChips()
                        redraw()
                        rv.scrollToPosition(
                            if (tag == 0) visible.indexOf(c.currentMediaItemIndex).coerceAtLeast(0)
                            else 0
                        )
                    }
                }
            }
            chipViews.add(chip to tag)
            chips.addView(chip, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) })
        }


        val queueTimelineListener = object : Player.Listener {
            override fun onTimelineChanged(
                timeline: androidx.media3.common.Timeline,
                reason: Int
            ) {
                val newCount = c.mediaItemCount
                if (newCount > queueItems.size) {
                    for (i in queueItems.size until newCount) queueItems.add(c.getMediaItemAt(i))
                    redraw()
                    subheading.text = queueLabel()
                    isRequestingMore = false
                    loadingFooter.visibility = View.GONE
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                redraw()
                val at = visible.indexOf(c.currentMediaItemIndex)
                if (at >= 0) rv.scrollToPosition(at)
            }
        }
        c.addListener(queueTimelineListener)

        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || isRequestingMore) return
                val total = lm.itemCount
                val lastVisible = lm.findLastVisibleItemPosition()
                if (lastVisible >= total - 4) {
                    isRequestingMore = true
                    loadingFooter.visibility = View.VISIBLE
                    c.sendCustomCommand(PlaybackService.CMD_LOAD_MORE_QUEUE, Bundle.EMPTY)
                    // Safety reset in case the network is offline, so scrolling can retry.
                    lifecycleScope.launch {
                        delay(6_000L)
                        if (isRequestingMore) {
                            isRequestingMore = false
                            loadingFooter.visibility = View.GONE
                        }
                    }
                }
            }
        })

        subheading.text = queueLabel()
        paintChips()
        rv.adapter = adapter
        // The reference floats the dock over the bottom of the list instead of parking it underneath,
        // so the list and its footer go into a frame the dock can sit on top of.
        val listFrame = FrameLayout(this)
        listFrame.addView(
            rv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        listFrame.addView(
            loadingFooter,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM
            )
        )
        root.addView(
            listFrame,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.66f).toInt()
            )
        )

        // ── bottom dock: the three toggles that matter here, plus a way to put the sheet away ────
        val dock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_sheet_mini_dock)
            setPadding(dp(10), dp(7), dp(10), dp(7))
        }
        fun dockButton(icon: Int, description: String, active: Boolean, onClick: () -> Unit) =
            ImageView(this).apply {
                setImageResource(icon)
                contentDescription = description
                isClickable = true
                setPadding(dp(11), dp(11), dp(11), dp(11))
                if (active) {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(ambientAccent)
                    }
                    ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(ambientOnAccent))
                } else {
                    ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(0xCCFFFFFF.toInt()))
                }
                setOnClickListener { onClick() }
            }
        dock.addView(dockButton(R.drawable.ic_timer, "Sleep timer", SleepTimerManager.isActive) {
            dialog.dismiss()
            showSleepTimerDialog()
        })
        dock.addView(dockButton(R.drawable.ic_shuffle, "Shuffle", c.shuffleModeEnabled) {
            c.shuffleModeEnabled = !c.shuffleModeEnabled
            Toast.makeText(
                this, if (c.shuffleModeEnabled) "Shuffle: On" else "Shuffle: Off", Toast.LENGTH_SHORT
            ).show()
            dialog.dismiss()
        })
        dock.addView(
            dockButton(
                if (c.repeatMode == Player.REPEAT_MODE_ONE) R.drawable.ic_repeat_one
                else R.drawable.ic_repeat,
                "Repeat",
                c.repeatMode != Player.REPEAT_MODE_OFF
            ) {
                val next = when (c.repeatMode) {
                    Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                    else -> Player.REPEAT_MODE_OFF
                }
                c.repeatMode = next
                Toast.makeText(
                    this,
                    when (next) {
                        Player.REPEAT_MODE_ALL -> "Repeat: All"
                        Player.REPEAT_MODE_ONE -> "Repeat: One"
                        else -> "Repeat: Off"
                    },
                    Toast.LENGTH_SHORT
                ).show()
                dialog.dismiss()
            }
        )
        // Measured: three toggles in one pill (#401135 over a #300928 sheet) and a separate rounded
        // square for the collapse action, so the destructive-ish control is not crowded by toggles.
        val collapse = ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron_down)
            contentDescription = "Close"
            isClickable = true
            ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(ambientOnAccent))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(ambientAccent)
            }
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnClickListener { dialog.dismiss() }
        }
        val dockRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(dock)
            addView(collapse, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(10) })
        }
        listFrame.addView(dockRow, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply { bottomMargin = dp(12) })
        dockRow.bringToFront()

        dialog.setOnDismissListener { c.removeListener(queueTimelineListener) }
        // Posted, because the adapter has just been attached and the RecyclerView has not measured its
        // children yet: scrolling before layout leaves the sheet open at the top of the list.
        rv.post {
            val at = if (filterMode == 0) visible.indexOf(c.currentMediaItemIndex) else 0
            rv.scrollToPosition(if (at >= 0) at else 0)
        }
        dialog.setContentView(root)
        expandSheetToFullWidth(dialog, 0.94f)
        dialog.show()
    }

    private fun showLyricsBottomSheet() {
        val currentItem = mediaController?.currentMediaItem ?: return
        val videoId = VideoPlaybackState.canonicalSongId(currentItem)

        val dialog = BottomSheetDialog(this)
        dialog.window?.setBackgroundDrawable(
            android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
        )
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                val radius = dp(28).toFloat()
                cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
                setColor(ambientSurface)
            }
            setPadding(dp(22), dp(16), dp(22), dp(24))
        }
        val title = TextView(this).apply {
            text = "Lyrics"
            setTextColor(Color.WHITE)
            textSize = 19f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, 18)
        }
        root.addView(title)

        val progress = ProgressBar(this).apply {
            isIndeterminate = true
        }
        root.addView(progress)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.58f).toInt()
            )
            visibility = View.GONE
        }
        val linesContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(linesContainer)
        root.addView(scroll)

        dialog.setContentView(root)
        expandSheetToFullWidth(dialog)
        dialog.show()

        lifecycleScope.launch {
            val result = runCatching { SonicPulseEngine.getLyrics(videoId) }.getOrNull()
            progress.visibility = View.GONE
            scroll.visibility = View.VISIBLE
            if (result == null || result.lines.isEmpty()) {
                linesContainer.addView(TextView(this@NowPlayingActivity).apply {
                    text = "No lyrics available for this track."
                    textSize = 16f
                    setTextColor(getColor(R.color.text_secondary))
                })
            } else if (!result.isSynced) {
                linesContainer.addView(TextView(this@NowPlayingActivity).apply {
                    text = result.lines.joinToString("\n") { it.text }
                    textSize = 16f
                    setTextColor(getColor(R.color.text_primary))
                    setLineSpacing(12f, 1.15f)
                })
            } else {
                val nowPos = mediaController?.currentPosition ?: 0L
                var activeView: View? = null
                var activeLineIdx = -1
                for (i in result.lines.indices) {
                    if (result.lines[i].startMs <= nowPos + 150L) activeLineIdx = i else break
                }
                result.lines.forEachIndexed { idx, line ->
                    val isNow = idx == activeLineIdx
                    val lineView = TextView(this@NowPlayingActivity).apply {
                        text = line.text.ifBlank { "♪" }
                        textSize = if (isNow) 18.5f else 16.5f
                        setTypeface(typeface, if (isNow) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                        setTextColor(if (isNow) ambientAccent else 0xB8FFFFFF.toInt())
                        setPadding(0, dp(7), 0, dp(7))
                        isClickable = true
                        setOnClickListener {
                            mediaController?.seekTo(line.startMs.coerceAtLeast(0L))
                            updateLiveLyric(line.startMs)
                            dialog.dismiss()
                        }
                    }
                    if (isNow) activeView = lineView
                    linesContainer.addView(lineView)
                }
                activeView?.let { target ->
                    scroll.post {
                        scroll.smoothScrollTo(0, (target.top - dp(90)).coerceAtLeast(0))
                    }
                }
            }
        }
    }

    private fun startProgressLoop() {
        progressJob?.cancel()
        progressJob = lifecycleScope.launch {
            while (isActive) {
                updateProgress()
                if (mediaController?.isPlaying != true) break
                val intervalMs = if (currentLyrics?.isSynced == true) 250L else 500L
                delay(intervalMs)
            }
        }
    }

    private fun updateProgress() {
        val c = mediaController ?: return
        val metaDurationSec = c.mediaMetadata.extras?.getLong("durationSec", 0L) ?: 0L
        // A queue restored after a force-stop is deliberately left unprepared, so the session
        // reports no duration yet. The persisted media metadata + cursor still describe the track
        // exactly — without this the seek bar would snap to 0:00 on a song stopped minutes in.
        val duration = if (c.duration > 0L) c.duration else metaDurationSec * 1000L
        var pos = c.currentPosition.coerceAtLeast(0L)
        if (pos <= 0L && !c.isPlaying) {
            pos = PlaybackStateStore.current?.positionMs?.coerceAtLeast(0L) ?: 0L
        }
        if (!isUserSeeking) {
            updateLiveLyric(pos)
        }
        if (duration > 0L) {
            seekBar.isEnabled = true
            seekBar.max = duration.toInt()
            if (!isUserSeeking) {
                seekBar.progress = pos.toInt().coerceIn(0, duration.toInt())
                tvCurrentTime.text = formatTime(pos)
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
        return if (hrs > 0) "%d:%02d:%02d".format(hrs, mins, secs) else "%d:%02d".format(mins, secs)
    }

    private class QueueVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val ivThumb: ImageView = itemView.findViewById(R.id.ivQueueThumb)
        val tvCurrentBadge: TextView = itemView.findViewById(R.id.tvQueueCurrentBadge)
        val tvTitle: TextView = itemView.findViewById(R.id.tvQueueTitle)
        val tvArtist: TextView = itemView.findViewById(R.id.tvQueueArtist)
        val tvQueueDuration: TextView = itemView.findViewById(R.id.tvQueueDuration)
        val btnRemove: ImageButton = itemView.findViewById(R.id.btnQueueRemove)
    }
    companion object {
        /** 22dp reads as a soft square on a 312dp cover; the reference cover corners are ~20dp. */
        private const val ARTWORK_CORNER_DP = 22
    }
}



