package com.sonicpulse.music

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.google.common.util.concurrent.ListenableFuture
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.data.YouTubeMusicEngine
import com.sonicpulse.music.player.PlaybackService
import com.sonicpulse.music.ui.SongAdapter
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null
    private lateinit var adapter: SongAdapter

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
    private lateinit var btnPrev: Button
    private lateinit var btnPlayPause: Button
    private lateinit var btnNext: Button

    private var progressJob: Job? = null
    private var isUserSeeking = false

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Permission result handled by system */ }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            btnPlayPause.text = if (isPlaying) "⏸" else "▶"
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
                updateProgress()
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            syncMetadataWithController()
            updateProgress()
        }

        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            syncMetadataWithController()
        }

        override fun onPlayerError(error: PlaybackException) {
            progressBar.visibility = View.GONE
            tvPlayerSubtitle.text = "Error: ${error.localizedMessage ?: "Playback failed"}"
            btnPlayPause.text = "▶"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        findViewById<TextView>(R.id.tvVersion).text = "v${BuildConfig.VERSION_NAME}"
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
        btnPrev = findViewById(R.id.btnPrev)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        btnNext = findViewById(R.id.btnNext)

        requestNotificationPermissionIfNeeded()
        setupRecyclerView()
        setupListeners()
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
    }

    override fun onStop() {
        progressJob?.cancel()
        mediaController?.removeListener(playerListener)
        mediaController = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onStop()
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
        adapter = SongAdapter { songs, index -> playQueue(songs, index) }
        rvSongs.layoutManager = LinearLayoutManager(this)
        rvSongs.adapter = adapter
    }

    private fun setupListeners() {
        btnSearch.setOnClickListener { performSearch() }

        etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                performSearch()
                true
            } else {
                false
            }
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
                if (songs.isEmpty()) {
                    adapter.submitList(emptyList())
                    tvStatus.text = "No songs found"
                    tvStatus.visibility = View.VISIBLE
                } else {
                    tvStatus.visibility = View.GONE
                    adapter.submitList(songs)
                }
            }.onFailure { error ->
                progressBar.visibility = View.GONE
                tvStatus.visibility = View.VISIBLE
                tvStatus.text = "Search error: ${error.localizedMessage ?: "Unknown error"}"
            }
        }
    }

    private fun playQueue(songs: List<SongItem>, startIndex: Int) {
        val controller = mediaController ?: return
        val mediaItems = songs.map { item ->
            val metadata = MediaMetadata.Builder()
                .setTitle(item.title)
                .setArtist(item.artist)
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

        miniPlayer.visibility = View.VISIBLE
        progressBar.visibility = View.VISIBLE
        controller.setMediaItems(mediaItems, startIndex, 0L)
        controller.prepare()
        controller.play()
        syncMetadataWithController()
    }

    private fun syncUiWithController() {
        val controller = mediaController ?: return
        if (controller.currentMediaItem == null) {
            miniPlayer.visibility = View.GONE
            return
        }
        miniPlayer.visibility = View.VISIBLE
        syncMetadataWithController()
        btnPlayPause.text = if (controller.isPlaying) "⏸" else "▶"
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
            placeholder(R.color.bg_dark)
            error(R.color.bg_dark)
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
