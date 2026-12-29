package com.sonicpulse.music.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import coil.load
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.sonicpulse.music.R
import com.sonicpulse.music.data.SearchFilterType
import com.sonicpulse.music.data.SearchResultItem
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.data.SonicPulseEngine
import com.sonicpulse.music.data.recognition.RecognizedTrack
import com.sonicpulse.music.data.recognition.ShazamClient
import com.sonicpulse.music.data.recognition.ShazamSignatureGenerator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import kotlin.math.sqrt

/** "What's playing?": listens through the microphone and names the song, styled after Metrolist. */
class RecognitionActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SONG = "song"
        private const val SAMPLE_RATE = 16_000
        private const val BACKGROUND = 0xFF250208.toInt()
        private const val ACCENT = 0xFFFF7567.toInt()
        private const val ACCENT_SOFT = 0xFFFF8E80.toInt()
        private const val CONTAINER = 0xFF862136.toInt()
        private const val INK = 0xFF660004.toInt()
        private const val TEXT = 0xFFFFDADD.toInt()
        private const val MUTED = 0xFFD9959B.toInt()

        fun songFrom(data: Intent?): SongItem? = runCatching {
            val o = JSONObject(data?.getStringExtra(EXTRA_SONG)!!)
            SongItem(
                o.getString("videoId"), o.getString("title"), o.getString("artist"), o.getString("url"),
                o.optString("thumbnail").ifEmpty { null }, o.optLong("duration")
            )
        }.getOrNull()
    }

    private lateinit var content: LinearLayout
    private var job: Job? = null

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) listen() else showMessage("Microphone needed", "Allow the microphone to recognise songs")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BACKGROUND)
        }
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        bar.addView(backButton(this) { finish() })
        bar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        bar.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_history)
            setColorFilter(MUTED)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            contentDescription = "Recognition history"
            setOnClickListener { showHistory() }
        }, dp(44), dp(44))
        root.addView(bar)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), 0, dp(24), dp(24))
        }
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(root)
        if (savedInstanceState == null) start() else showReady()
    }

    override fun onStop() {
        super.onStop()
        // The microphone is only used while this screen is visible.
        if (job?.isActive == true) {
            job?.cancel()
            showReady()
        }
    }

    private fun start() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) listen() else permission.launch(Manifest.permission.RECORD_AUDIO)
    }

    // ---- Listening ----

    private fun listen() {
        job?.cancel()
        content.removeAllViews()
        val title = label("Listening…", 30f, TEXT, true)
        val timer = label("0:00", 20f, MUTED, true)
        val blob = MicBlobView(this, ACCENT, ACCENT_SOFT, INK).apply { active = true }
        val bars = LevelBarsView(this, ACCENT_SOFT)
        content.addView(title)
        content.addView(timer, spaced(6))
        content.addView(blob, LinearLayout.LayoutParams(dp(240), dp(240)).apply { topMargin = dp(32) })
        content.addView(bars, LinearLayout.LayoutParams(dp(220), dp(48)).apply { topMargin = dp(20) })
        content.addView(label("Hold your phone near the music", 15f, MUTED, false), spaced(20))
        content.addView(pill("✕   Cancel", CONTAINER, TEXT) { finish() }, LinearLayout.LayoutParams(-2, dp(52)).apply {
            topMargin = dp(28)
        })

        job = lifecycleScope.launch {
            try {
                val track = record(
                    onLevel = { level, seconds ->
                        blob.level = level
                        bars.push(level)
                        timer.text = "0:%02d".format(seconds)
                    },
                    onSearching = { searching -> title.text = if (searching) "Searching…" else "Listening…" }
                )
                if (track == null) showMessage("No match found", "Try again closer to the speaker")
                else showMatch(track)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showMessage("Could not recognise", e.localizedMessage ?: "Check your connection")
            }
        }
    }

    /** Records up to 12 s, asking once after 6 s so well known songs answer sooner. */
    @SuppressLint("MissingPermission")
    private suspend fun record(onLevel: (Float, Int) -> Unit, onSearching: (Boolean) -> Unit): RecognizedTrack? {
        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, SAMPLE_RATE)
        )
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) throw IOException("The microphone is busy")
            recorder.startRecording()
            val audio = ByteArray(SAMPLE_RATE * 2 * 12)
            var filled = 0
            for (checkpoint in intArrayOf(6, 12)) {
                val target = SAMPLE_RATE * 2 * checkpoint
                while (filled < target) {
                    currentCoroutineContext().ensureActive()
                    val read = withContext(Dispatchers.IO) {
                        recorder.read(audio, filled, minOf(3_200, target - filled))
                    }
                    if (read <= 0) throw IOException("The microphone stopped")
                    onLevel(loudness(audio, filled, read), (filled + read) / (SAMPLE_RATE * 2))
                    filled += read
                }
                onSearching(true)
                val clip = audio.copyOf(filled)
                val signature = withContext(Dispatchers.Default) { ShazamSignatureGenerator.fromI16(clip) }
                val track = ShazamClient.recognize(signature, checkpoint * 1000L)
                if (track != null) return track
                onSearching(false)
            }
            return null
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
        }
    }

    private fun loudness(audio: ByteArray, from: Int, count: Int): Float {
        var sum = 0.0
        var samples = 0
        var i = from
        while (i + 1 < from + count) {
            val v = ((audio[i].toInt() and 0xff) or (audio[i + 1].toInt() shl 8)).toShort().toDouble()
            sum += v * v
            samples++
            i += 2
        }
        return if (samples == 0) 0f else (sqrt(sum / samples) / 4_000.0).toFloat().coerceIn(0f, 1f)
    }

    // ---- Results ----

    private fun showReady() = showMessage("Tap to recognise", "Play some music nearby")

    private fun showMessage(heading: String, detail: String) {
        content.removeAllViews()
        content.addView(label(heading, 26f, TEXT, true))
        content.addView(label(detail, 15f, MUTED, false), spaced(8))
        content.addView(MicBlobView(this, ACCENT, ACCENT_SOFT, INK).apply {
            contentDescription = "Listen"
            setOnClickListener { start() }
        }, LinearLayout.LayoutParams(dp(220), dp(220)).apply { topMargin = dp(36) })
    }

    private fun showMatch(track: RecognizedTrack) {
        remember(track)
        content.removeAllViews()
        content.addView(pill("✓   Match found", CONTAINER, TEXT, radius = 12) {}, LinearLayout.LayoutParams(-2, dp(42)))
        content.addView(ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(CONTAINER, 28)
            clipToOutline = true
            load(track.artworkUrl.ifBlank { null }) { crossfade(true) }
        }, LinearLayout.LayoutParams(dp(230), dp(230)).apply { topMargin = dp(20) })
        content.addView(label(track.title, 24f, TEXT, true), spaced(22))
        content.addView(label(track.artist, 17f, MUTED, false), spaced(6))
        if (track.album.isNotBlank()) content.addView(label(track.album, 14f, MUTED, false), spaced(4))

        val play = pill("▶   Play in SonicPulse", ACCENT, INK) {}
        play.setOnClickListener { play(track, play) }
        content.addView(play, LinearLayout.LayoutParams(-1, dp(58)).apply { topMargin = dp(26) })
        val again = LinearLayout(this)
        again.addView(pill("🎤   Re-listen", CONTAINER, TEXT) { start() }, LinearLayout.LayoutParams(0, -1, 1f))
        again.addView(pill("✕", CONTAINER, TEXT) { finish() }, LinearLayout.LayoutParams(dp(68), -1).apply {
            marginStart = dp(4)
        })
        content.addView(again, LinearLayout.LayoutParams(-1, dp(58)).apply { topMargin = dp(8) })
    }

    private fun play(track: RecognizedTrack, button: TextView) {
        button.isEnabled = false
        button.text = "Finding…"
        lifecycleScope.launch {
            val found = runCatching {
                SonicPulseEngine.search("${track.title} ${track.artist}", SearchFilterType.SONGS)
                    .filterIsInstance<SearchResultItem.Song>().firstOrNull()?.song
            }.getOrNull()
            // Shazam's own video link is the fallback when the search finds nothing.
            val song = found ?: track.videoId.takeIf { it.isNotBlank() }?.let {
                SongItem(
                    it, track.title, track.artist, "https://music.youtube.com/watch?v=$it",
                    track.artworkUrl.ifBlank { null }, 0L
                )
            }
            if (song == null) {
                button.isEnabled = true
                button.text = "Not found — tap to retry"
                return@launch
            }
            val json = JSONObject().put("videoId", song.videoId).put("title", song.title).put("artist", song.artist)
                .put("url", song.url).put("thumbnail", song.thumbnailUrl.orEmpty()).put("duration", song.durationSec)
            setResult(RESULT_OK, Intent().putExtra(EXTRA_SONG, json.toString()))
            finish()
        }
    }

    // ---- History ----

    private val prefs get() = getSharedPreferences("sonicpulse_recognition", Context.MODE_PRIVATE)

    private fun history(): List<RecognizedTrack> = runCatching {
        val array = JSONArray(prefs.getString("history", "[]"))
        (0 until array.length()).map {
            val o = array.getJSONObject(it)
            RecognizedTrack(
                o.getString("title"), o.getString("artist"), o.optString("album"),
                o.optString("art"), o.optString("videoId")
            )
        }
    }.getOrDefault(emptyList())

    private fun remember(track: RecognizedTrack) {
        val array = JSONArray()
        (listOf(track) + history().filterNot { it.title == track.title && it.artist == track.artist }).take(50).forEach {
            array.put(
                JSONObject().put("title", it.title).put("artist", it.artist).put("album", it.album)
                    .put("art", it.artworkUrl).put("videoId", it.videoId)
            )
        }
        prefs.edit().putString("history", array.toString()).apply()
    }

    private fun showHistory() {
        val sheet = BottomSheetDialog(this)
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BACKGROUND)
            setPadding(dp(18), dp(18), dp(18), dp(28))
        }
        list.addView(label("Recognition history", 20f, TEXT, true).apply { gravity = Gravity.START })
        val entries = history()
        if (entries.isEmpty()) {
            list.addView(label("Songs you recognise appear here", 14f, MUTED, false), spaced(16))
        }
        entries.forEach { track ->
            list.addView(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(ImageView(context).apply {
                    background = rounded(CONTAINER, 8)
                    clipToOutline = true
                    load(track.artworkUrl.ifBlank { null })
                }, dp(48), dp(48))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(label(track.title, 15f, TEXT, true).apply { gravity = Gravity.START })
                    addView(label(track.artist, 13f, MUTED, false).apply { gravity = Gravity.START })
                }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
                setOnClickListener {
                    sheet.dismiss()
                    job?.cancel()
                    showMatch(track)
                }
            }, spaced(12))
        }
        sheet.setContentView(android.widget.ScrollView(this).apply { addView(list) })
        sheet.show()
    }

    // ---- Pieces ----

    private fun label(value: String, size: Float, color: Int, bold: Boolean) = TextView(this).apply {
        text = value
        textSize = size
        gravity = Gravity.CENTER
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun pill(value: String, fill: Int, color: Int, radius: Int = 30, onClick: () -> Unit) =
        label(value, 16f, color, true).apply {
            background = rounded(fill, radius)
            setPadding(dp(22), 0, dp(22), 0)
            setOnClickListener { onClick() }
        }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
    }

    private fun spaced(top: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
