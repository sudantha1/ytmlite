package com.sonicpulse.music.ui

import android.content.ComponentName
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.palette.graphics.Palette
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import coil.transform.RoundedCornersTransformation
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.common.util.concurrent.ListenableFuture
import com.sonicpulse.music.R
import com.sonicpulse.music.data.LibraryDatabase
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.data.SonicPulseEngine
import com.sonicpulse.music.player.PlaybackService
import com.sonicpulse.music.player.SleepTimerManager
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
    private lateinit var btnCollapse: ImageButton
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
    private lateinit var btnPlayPause: ImageButton
    private lateinit var btnNext: ImageButton

    private lateinit var actionQueue: View
    private lateinit var actionSleepTimer: View
    private lateinit var ivSleepTimer: ImageView
    private lateinit var tvSleepTimerLabel: TextView
    private lateinit var actionShuffle: View
    private lateinit var ivShuffle: ImageView
    private lateinit var tvShuffleLabel: TextView
    private lateinit var actionLyrics: View
    private lateinit var actionRepeat: View
    private lateinit var ivRepeat: ImageView
    private lateinit var tvRepeatLabel: TextView

    private var progressJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var isUserSeeking = false
    private var isCurrentFav = false
    private var lastArtUrl: String? = null
    private var metadataRequestId = 0

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            btnPlayPause.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
            animateArtworkState(isPlaying)
            if (isPlaying) startProgressLoop() else {
                progressJob?.cancel()
                updateProgress()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            pbBuffering.visibility = if (playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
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
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_now_playing)
        libraryDb = LibraryDatabase.get(this)

        rootContainer = findViewById(R.id.nowPlayingRoot)
        btnCollapse = findViewById(R.id.btnCollapse)
        tvSleepBadge = findViewById(R.id.tvSleepBadge)
        ivArtwork = findViewById(R.id.ivNowArtwork)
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
        btnNext = findViewById(R.id.btnNowNext)

        actionQueue = findViewById(R.id.actionQueue)
        actionSleepTimer = findViewById(R.id.actionSleepTimer)
        ivSleepTimer = findViewById(R.id.ivSleepTimer)
        tvSleepTimerLabel = findViewById(R.id.tvSleepTimerLabel)
        actionShuffle = findViewById(R.id.actionShuffle)
        ivShuffle = findViewById(R.id.ivShuffle)
        tvShuffleLabel = findViewById(R.id.tvShuffleLabel)
        actionLyrics = findViewById(R.id.actionLyrics)
        actionRepeat = findViewById(R.id.actionRepeat)
        ivRepeat = findViewById(R.id.ivNowRepeat)
        tvRepeatLabel = findViewById(R.id.tvNowRepeatLabel)

        val basePadH = rootContainer.paddingLeft
        val basePadTop = rootContainer.paddingTop
        val basePadBottom = rootContainer.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(basePadH, basePadTop + sys.top, basePadH, basePadBottom + sys.bottom)
            insets
        }

        setupListeners()
    }

    override fun finish() {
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
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, token).buildAsync()
        controllerFuture?.addListener({
            val controller = runCatching { controllerFuture?.get() }.getOrNull() ?: return@addListener
            mediaController = controller
            controller.addListener(playerListener)
            syncAll()
        }, ContextCompat.getMainExecutor(this))

        sleepTimerJob = lifecycleScope.launch {
            SleepTimerManager.remainingMs.collectLatest { remaining ->
                val accent = ContextCompat.getColor(this@NowPlayingActivity, R.color.accent_pulse)
                val muted = ContextCompat.getColor(this@NowPlayingActivity, R.color.text_secondary)
                if (remaining > 0L) {
                    val mins = (remaining / 60_000L) + 1L
                    tvSleepBadge.text = "${mins}m"
                    ImageViewCompat.setImageTintList(ivSleepTimer, ColorStateList.valueOf(accent))
                    tvSleepTimerLabel.setTextColor(accent)
                } else {
                    tvSleepBadge.text = ""
                    ImageViewCompat.setImageTintList(ivSleepTimer, ColorStateList.valueOf(muted))
                    tvSleepTimerLabel.setTextColor(muted)
                }
            }
        }
    }

    override fun onStop() {
        progressJob?.cancel()
        sleepTimerJob?.cancel()
        mediaController?.removeListener(playerListener)
        mediaController = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onStop()
    }

    private fun setupListeners() {
        btnCollapse.setOnClickListener { finish() }

        btnShare.setOnClickListener {
            bounceView(it)
            val item = mediaController?.currentMediaItem ?: return@setOnClickListener
            val title = item.mediaMetadata.title?.toString().orEmpty()
            val url = SongItem.normalizeUrl(item.mediaId)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, title)
                putExtra(Intent.EXTRA_TEXT, "$title\n$url")
            }
            startActivity(Intent.createChooser(shareIntent, "Share song"))
        }

        btnFavorite.setOnClickListener {
            bounceView(it)
            val item = mediaController?.currentMediaItem ?: return@setOnClickListener
            val md = item.mediaMetadata
            val song = SongItem(
                videoId = SongItem.extractVideoId(item.mediaId),
                title = md.title?.toString().orEmpty(),
                artist = md.artist?.toString().orEmpty(),
                url = SongItem.normalizeUrl(item.mediaId),
                thumbnailUrl = md.artworkUri?.toString(),
                durationSec = md.extras?.getLong("durationSec", 0L) ?: 0L
            )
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
            if (c.isPlaying) c.pause() else c.play()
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
                if (fromUser) tvCurrentTime.text = formatTime(progress.toLong())
            }

            override fun onStopTrackingTouch(bar: SeekBar?) {
                isUserSeeking = false
                bar?.let { mediaController?.seekTo(it.progress.toLong()) }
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

    private fun bounceView(view: View, scale: Float = 1.15f) {
        view.animate().scaleX(scale).scaleY(scale).setDuration(85).withEndAction {
            view.animate().scaleX(1f).scaleY(1f).setDuration(110).start()
        }.start()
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
        btnPlayPause.setImageResource(if (c.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        animateArtworkState(c.isPlaying)
        pbBuffering.visibility = if (c.playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
        updateRepeatUi(c.repeatMode)
        updateShuffleUi(c.shuffleModeEnabled)
        updateProgress()
        if (c.isPlaying) startProgressLoop()
    }

    private fun syncMetadata() {
        val c = mediaController ?: return
        val item = c.currentMediaItem
        val md = c.mediaMetadata
        tvTitle.text = md.title ?: ""
        tvArtist.text = md.artist ?: ""

        val mediaId = item?.mediaId
        val videoId = mediaId?.let { SongItem.extractVideoId(it) }.orEmpty()
        val fallbackUrl = if (videoId.length == 11) "https://i.ytimg.com/vi/$videoId/hqdefault.jpg" else null
        val artUrl = md.artworkUri?.toString()?.takeIf { it.isNotBlank() } ?: fallbackUrl
        if (artUrl != lastArtUrl) {
            lastArtUrl = artUrl
            loadArtworkWithFallback(artUrl, fallbackUrl)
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

    private fun loadArtworkWithFallback(primaryUrl: String?, fallbackUrl: String?) {
        ivArtwork.load(primaryUrl) {
            size(540, 540)
            allowHardware(false) // Required for Palette extraction
            crossfade(220)
            transformations(RoundedCornersTransformation(34f))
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
            rootContainer.background = gradient
        }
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
        val color = ContextCompat.getColor(
            this,
            if (enabled) R.color.accent_pulse else R.color.text_secondary
        )
        ImageViewCompat.setImageTintList(ivShuffle, ColorStateList.valueOf(color))
        tvShuffleLabel.setTextColor(color)
    }

    private fun updateRepeatUi(repeatMode: Int) {
        val accent = ContextCompat.getColor(this, R.color.accent_pulse)
        val muted = ContextCompat.getColor(this, R.color.text_secondary)
        when (repeatMode) {
            Player.REPEAT_MODE_ONE -> {
                ivRepeat.setImageResource(R.drawable.ic_repeat_one)
                ImageViewCompat.setImageTintList(ivRepeat, ColorStateList.valueOf(accent))
                tvRepeatLabel.text = "One"
                tvRepeatLabel.setTextColor(accent)
            }
            Player.REPEAT_MODE_ALL -> {
                ivRepeat.setImageResource(R.drawable.ic_repeat)
                ImageViewCompat.setImageTintList(ivRepeat, ColorStateList.valueOf(accent))
                tvRepeatLabel.text = "All"
                tvRepeatLabel.setTextColor(accent)
            }
            else -> {
                ivRepeat.setImageResource(R.drawable.ic_repeat)
                ImageViewCompat.setImageTintList(ivRepeat, ColorStateList.valueOf(muted))
                tvRepeatLabel.text = "Repeat"
                tvRepeatLabel.setTextColor(muted)
            }
        }
    }

    private fun showSleepTimerDialog() {
        val options = arrayOf("15 minutes", "30 minutes", "45 minutes", "60 minutes", "Turn off timer")
        val minutes = intArrayOf(15, 30, 45, 60, 0)
        AlertDialog.Builder(this)
            .setTitle("Sleep Timer")
            .setItems(options) { _, which ->
                val mins = minutes[which]
                if (mins == 0) {
                    SleepTimerManager.cancel()
                    Toast.makeText(this, "Sleep timer turned off", Toast.LENGTH_SHORT).show()
                } else {
                    SleepTimerManager.start(mins)
                    Toast.makeText(this, "Sleep timer set for $mins minutes", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun showQueueBottomSheet() {
        val c = mediaController ?: return
        val count = c.mediaItemCount
        if (count == 0) {
            Toast.makeText(this, "Queue is empty", Toast.LENGTH_SHORT).show()
            return
        }

        val dialog = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.surface_dark))
            setPadding(0, 28, 0, 24)
        }
        val header = TextView(this).apply {
            text = "Up Next ($count • Nonstop)"
            setTextColor(Color.WHITE)
            textSize = 18f
            setPadding(44, 8, 44, 18)
        }
        root.addView(header)

        val lm = LinearLayoutManager(this@NowPlayingActivity)
        val rv = RecyclerView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.58f).toInt()
            )
            layoutManager = lm
        }

        val loadingFooter = ProgressBar(this).apply {
            isIndeterminate = true
            visibility = View.GONE
            setPadding(0, 12, 0, 12)
        }

        val queueItems = (0 until c.mediaItemCount).map { c.getMediaItemAt(it) }.toMutableList()
        var isRequestingMore = false

        val adapter = object : RecyclerView.Adapter<QueueVH>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): QueueVH {
                val view = LayoutInflater.from(parent.context).inflate(R.layout.item_queue_song, parent, false)
                return QueueVH(view)
            }

            override fun onBindViewHolder(holder: QueueVH, position: Int) {
                val item = queueItems[position]
                val isCurrent = position == c.currentMediaItemIndex
                holder.tvTitle.text = item.mediaMetadata.title ?: ""
                holder.tvTitle.setTextColor(
                    if (isCurrent) getColor(R.color.accent_pulse) else getColor(R.color.text_primary)
                )
                holder.tvArtist.text = item.mediaMetadata.artist ?: ""
                val vid = SongItem.extractVideoId(item.mediaId)
                val thumbUrl = item.mediaMetadata.artworkUri?.toString()?.takeIf { it.isNotBlank() }
                    ?: if (vid.length == 11) "https://i.ytimg.com/vi/$vid/hqdefault.jpg" else null
                holder.ivThumb.load(thumbUrl) {
                    size(120, 120)
                    crossfade(false)
                    transformations(RoundedCornersTransformation(10f))
                    placeholder(R.drawable.bg_rounded)
                    error(R.drawable.bg_rounded)
                }
                holder.itemView.setOnClickListener {
                    val idx = holder.bindingAdapterPosition
                    if (idx in 0 until c.mediaItemCount) {
                        val oldIdx = c.currentMediaItemIndex
                        c.seekTo(idx, 0L)
                        c.play()
                        if (oldIdx in queueItems.indices) notifyItemChanged(oldIdx)
                        notifyItemChanged(idx)
                    }
                }
                holder.btnRemove.setOnClickListener {
                    val idx = holder.bindingAdapterPosition
                    if (idx in 0 until c.mediaItemCount && c.mediaItemCount > 1) {
                        c.removeMediaItem(idx)
                        queueItems.removeAt(idx)
                        header.text = "Up Next (${queueItems.size} • Nonstop)"
                        notifyItemRemoved(idx)
                    }
                }
            }

            override fun getItemCount(): Int = queueItems.size
        }

        fun syncQueueFromPlayer() {
            val newCount = c.mediaItemCount
            if (newCount > queueItems.size) {
                val oldSize = queueItems.size
                for (i in oldSize until newCount) {
                    queueItems.add(c.getMediaItemAt(i))
                }
                adapter.notifyItemRangeInserted(oldSize, newCount - oldSize)
                header.text = "Up Next ($newCount • Nonstop)"
                isRequestingMore = false
                loadingFooter.visibility = View.GONE
            }
        }

        val queueTimelineListener = object : Player.Listener {
            override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                syncQueueFromPlayer()
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                adapter.notifyItemRangeChanged(0, queueItems.size)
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
                    // Safety reset in case network is offline so user can retry scroll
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

        dialog.setOnDismissListener {
            c.removeListener(queueTimelineListener)
        }

        rv.adapter = adapter
        rv.scrollToPosition(c.currentMediaItemIndex.coerceAtLeast(0))
        root.addView(rv)
        root.addView(loadingFooter)
        dialog.setContentView(root)
        dialog.show()

        // If queue is short on open, proactively load more nonstop songs right away
        if (count <= 15) {
            isRequestingMore = true
            loadingFooter.visibility = View.VISIBLE
            c.sendCustomCommand(PlaybackService.CMD_LOAD_MORE_QUEUE, Bundle.EMPTY)
        }
    }

    private fun showLyricsBottomSheet() {
        val currentItem = mediaController?.currentMediaItem ?: return
        val videoId = SongItem.extractVideoId(currentItem.mediaId)

        val dialog = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.surface_dark))
            setPadding(48, 36, 48, 44)
        }
        val title = TextView(this).apply {
            text = "Lyrics"
            setTextColor(Color.WHITE)
            textSize = 19f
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
                (resources.displayMetrics.heightPixels * 0.55f).toInt()
            )
            visibility = View.GONE
        }
        val tvLyrics = TextView(this).apply {
            setTextColor(getColor(R.color.text_primary))
            textSize = 16f
            setLineSpacing(12f, 1.15f)
        }
        scroll.addView(tvLyrics)
        root.addView(scroll)

        dialog.setContentView(root)
        dialog.show()

        lifecycleScope.launch {
            val result = runCatching { SonicPulseEngine.getLyrics(videoId) }.getOrNull()
            progress.visibility = View.GONE
            scroll.visibility = View.VISIBLE
            if (result == null || result.lines.isEmpty()) {
                tvLyrics.text = "No lyrics available for this track."
                tvLyrics.setTextColor(getColor(R.color.text_secondary))
            } else {
                tvLyrics.text = result.lines.joinToString("\n") { it.text }
            }
        }
    }

    private fun startProgressLoop() {
        progressJob?.cancel()
        progressJob = lifecycleScope.launch {
            while (isActive) {
                updateProgress()
                if (mediaController?.isPlaying != true) break
                delay(500L)
            }
        }
    }

    private fun updateProgress() {
        val c = mediaController ?: return
        val duration = c.duration
        val pos = c.currentPosition.coerceAtLeast(0L)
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
        val tvTitle: TextView = itemView.findViewById(R.id.tvQueueTitle)
        val tvArtist: TextView = itemView.findViewById(R.id.tvQueueArtist)
        val btnRemove: ImageButton = itemView.findViewById(R.id.btnQueueRemove)
    }
}
