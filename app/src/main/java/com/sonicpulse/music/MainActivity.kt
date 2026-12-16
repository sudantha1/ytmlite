package com.sonicpulse.music

import android.content.Context
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.data.YouTubeMusicEngine
import com.sonicpulse.music.ui.SongAdapter
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var player: ExoPlayer
    private lateinit var adapter: SongAdapter

    private lateinit var etSearch: EditText
    private lateinit var btnSearch: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var tvStatus: TextView
    private lateinit var rvSongs: RecyclerView

    private lateinit var miniPlayer: LinearLayout
    private lateinit var ivPlayerThumb: ImageView
    private lateinit var tvPlayerTitle: TextView
    private lateinit var tvPlayerSubtitle: TextView
    private lateinit var btnPlayPause: Button

    private var playJob: Job? = null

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
        ivPlayerThumb = findViewById(R.id.ivPlayerThumb)
        tvPlayerTitle = findViewById(R.id.tvPlayerTitle)
        tvPlayerSubtitle = findViewById(R.id.tvPlayerSubtitle)
        btnPlayPause = findViewById(R.id.btnPlayPause)

        setupPlayer()
        setupRecyclerView()
        setupListeners()
    }

    private fun setupPlayer() {
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        player = ExoPlayer.Builder(this)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .build()

        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                btnPlayPause.text = if (isPlaying) "⏸" else "▶"
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_BUFFERING) {
                    progressBar.visibility = View.VISIBLE
                } else {
                    progressBar.visibility = View.GONE
                }
            }
        })
    }

    private fun setupRecyclerView() {
        adapter = SongAdapter { song -> playSong(song) }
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
            if (player.isPlaying) {
                player.pause()
            } else {
                player.play()
            }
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

    private fun playSong(song: SongItem) {
        playJob?.cancel()
        miniPlayer.visibility = View.VISIBLE
        tvPlayerTitle.text = song.title
        tvPlayerSubtitle.text = "Loading audio..."
        btnPlayPause.text = "…"
        ivPlayerThumb.load(song.thumbnailUrl) {
            size(144, 144)
            crossfade(false)
        }
        progressBar.visibility = View.VISIBLE

        playJob = lifecycleScope.launch {
            runCatching {
                YouTubeMusicEngine.getAudioStreamUrl(song.url)
            }.onSuccess { streamUrl ->
                tvPlayerSubtitle.text = song.artist
                player.setMediaItem(MediaItem.fromUri(streamUrl))
                player.prepare()
                player.play()
            }.onFailure { error ->
                progressBar.visibility = View.GONE
                tvPlayerSubtitle.text = "Error: ${error.localizedMessage ?: "Failed"}"
                btnPlayPause.text = "▶"
            }
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(etSearch.windowToken, 0)
    }

    override fun onDestroy() {
        player.release()
        super.onDestroy()
    }
}
