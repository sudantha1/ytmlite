package com.sonicpulse.music.ui

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.metrolist.innertubex.extraction.AudioQuality
import com.sonicpulse.music.BuildConfig
import com.sonicpulse.music.R
import com.sonicpulse.music.data.HomePrefs
import com.sonicpulse.music.data.AccountPrefs
import com.sonicpulse.music.data.VideoQuality
import com.sonicpulse.music.player.DirectAudioCache
import com.sonicpulse.music.player.PlaybackService
import com.sonicpulse.music.player.PlaybackStateStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Home-screen Settings: stream quality, video streaming quality (360p default), offline cache budget
 * (live LRU trim + usage) and the resume-after-force-stop switch. Quality/cache changes are pushed to
 * the running [PlaybackService] so the current track picks them up without a restart.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var tvCacheValue: TextView
    private lateinit var tvCacheUsage: TextView
    private lateinit var pbCacheUsage: ProgressBar
    private lateinit var sliderCache: Slider
    private lateinit var switchResume: MaterialSwitch

    private val qualityRows by lazy {
        listOf(
            findViewById<LinearLayout>(R.id.optQualityAuto) to
                findViewById<ImageView>(R.id.ivQualityAutoCheck),
            findViewById<LinearLayout>(R.id.optQualityLow) to
                findViewById<ImageView>(R.id.ivQualityLowCheck),
            findViewById<LinearLayout>(R.id.optQualityHigh) to
                findViewById<ImageView>(R.id.ivQualityHighCheck),
            findViewById<LinearLayout>(R.id.optQualityMp4) to
                findViewById<ImageView>(R.id.ivQualityMp4Check)
        )
    }
    private val qualityValues = listOf(
        AudioQuality.AUTO,
        AudioQuality.LOW,
        AudioQuality.HIGH,
        AudioQuality.MP4
    )

    private val videoQualityRows by lazy {
        listOf(
            findViewById<LinearLayout>(R.id.optVideo144) to
                findViewById<ImageView>(R.id.ivVideo144Check),
            findViewById<LinearLayout>(R.id.optVideo240) to
                findViewById<ImageView>(R.id.ivVideo240Check),
            findViewById<LinearLayout>(R.id.optVideo360) to
                findViewById<ImageView>(R.id.ivVideo360Check),
            findViewById<LinearLayout>(R.id.optVideo480) to
                findViewById<ImageView>(R.id.ivVideo480Check),
            findViewById<LinearLayout>(R.id.optVideo720) to
                findViewById<ImageView>(R.id.ivVideo720Check),
            findViewById<LinearLayout>(R.id.optVideo1080) to
                findViewById<ImageView>(R.id.ivVideo1080Check)
        )
    }
    private val videoQualityValues = listOf(
        VideoQuality.P144,
        VideoQuality.P240,
        VideoQuality.P360,
        VideoQuality.P480,
        VideoQuality.P720,
        VideoQuality.P1080
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        AccountPrefs.init(this)
        DirectAudioCache.init(this)

        val root = findViewById<LinearLayout>(R.id.settingsRoot)
        val basePadTop = root.paddingTop
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(0, basePadTop + sys.top, 0, sys.bottom)
            insets
        }

        tvCacheValue = findViewById(R.id.tvCacheValue)
        tvCacheUsage = findViewById(R.id.tvCacheUsage)
        pbCacheUsage = findViewById(R.id.pbCacheUsage)
        sliderCache = findViewById(R.id.sliderCache)
        switchResume = findViewById(R.id.switchResume)

        findViewById<ImageButton>(R.id.btnSettingsBack).setOnClickListener { finish() }
        findViewById<TextView>(R.id.tvSettingsVersion).text =
            "SonicPulse v${BuildConfig.VERSION_NAME} · preferences stay on this device"

        setupQualityOptions()
        setupVideoQualityOptions()
        setupCacheControls()
        setupResumeRow()
        findViewById<TextView>(R.id.btnHomeSections).setOnClickListener { showHomeSections() }
        findViewById<TextView>(R.id.btnOpenLinks).setOnClickListener { openLinkSettings() }
        findViewById<TextView>(R.id.btnLyricsSettings).setOnClickListener {
            startActivity(android.content.Intent(this, LyricsSettingsActivity::class.java))
        }
    }

    /** Android only lets the user hand web links to an app, from this system screen. */
    private fun openLinkSettings() {
        val uri = android.net.Uri.fromParts("package", packageName, null)
        android.widget.Toast.makeText(
            this, "Turn on \"Open supported links\" and tick every link", android.widget.Toast.LENGTH_LONG
        ).show()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            val opened = runCatching {
                startActivity(android.content.Intent(android.provider.Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS, uri))
            }.isSuccess
            if (opened) return
        }
        runCatching {
            startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
        }
    }

    override fun onResume() {
        super.onResume()
        renderVideoQuality(AccountPrefs.videoQuality)
        refreshCacheUsage()
    }

    // ---- STREAM QUALITY ----

    private fun setupQualityOptions() {
        val tvAutoDesc = findViewById<TextView>(R.id.tvQualityAutoDesc)
        com.sonicpulse.music.data.NetworkQualityMonitor.init(applicationContext)
        lifecycleScope.launch {
            com.sonicpulse.music.data.NetworkQualityMonitor.snapshot.collect { snap ->
                tvAutoDesc.text = "Adapts to network speed · ${snap.humanSummary()}"
            }
        }
        qualityRows.forEachIndexed { index, (row, check) ->
            row.setOnClickListener {
                val quality = qualityValues[index]
                if (AccountPrefs.audioQuality == quality) return@setOnClickListener
                AccountPrefs.audioQuality = quality
                renderQuality(quality)
                // Cache entries are namespaced per quality, so switching never replays a file
                // recorded at a different bitrate — just re-apply the budget and wake the session.
                lifecycleScope.launch(Dispatchers.IO) { DirectAudioCache.applyMaxSize() }
                pushSettingsToPlayer()
                Toast.makeText(
                    this,
                    "Stream quality: ${qualityLabel(quality)}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        renderQuality(AccountPrefs.audioQuality)
    }

    private fun renderQuality(selected: AudioQuality) {
        qualityRows.forEachIndexed { index, (row, check) ->
            val isSelected = qualityValues[index] == selected
            row.setBackgroundResource(
                if (isSelected) R.drawable.bg_settings_option_selected else R.drawable.bg_settings_option
            )
            check.visibility = if (isSelected) View.VISIBLE else View.INVISIBLE
        }
    }

    private fun qualityLabel(quality: AudioQuality): String = when (quality) {
        AudioQuality.AUTO -> "Auto"
        AudioQuality.LOW -> "Data saver"
        AudioQuality.HIGH -> "High"
        AudioQuality.MP4 -> "MP4 / AAC"
    }

    // ---- VIDEO STREAMING QUALITY ----

    private fun setupVideoQualityOptions() {
        videoQualityRows.forEachIndexed { index, (row, _) ->
            row.setOnClickListener {
                val quality = videoQualityValues[index]
                if (AccountPrefs.videoQuality == quality) return@setOnClickListener
                AccountPrefs.videoQuality = quality
                renderVideoQuality(quality)
                pushSettingsToPlayer()
                Toast.makeText(
                    this,
                    "Video quality: ${quality.badge}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        renderVideoQuality(AccountPrefs.videoQuality)
    }

    private fun renderVideoQuality(selected: VideoQuality) {
        videoQualityRows.forEachIndexed { index, (row, check) ->
            val isSelected = videoQualityValues[index] == selected
            row.setBackgroundResource(
                if (isSelected) R.drawable.bg_settings_option_selected else R.drawable.bg_settings_option
            )
            check.visibility = if (isSelected) View.VISIBLE else View.INVISIBLE
        }
    }

    // ---- CACHE BUDGET ----

    private fun setupCacheControls() {
        sliderCache.valueFrom = 0f
        sliderCache.valueTo = CACHE_MAX_MB.toFloat()
        sliderCache.stepSize = CACHE_STEP_MB.toFloat()
        sliderCache.value = currentCacheMb().toFloat()
        tvCacheValue.text = cacheLabel(currentCacheMb())

        sliderCache.addOnChangeListener { _, value, fromUser ->
            if (!fromUser) return@addOnChangeListener
            tvCacheValue.text = cacheLabel(value.toInt())
        }
        sliderCache.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) = Unit

            override fun onStopTrackingTouch(slider: Slider) {
                saveCacheLimit(slider.value.toInt())
            }
        })

        val presets = listOf(
            R.id.btnCachePreset50 to 50,
            R.id.btnCachePreset150 to 150,
            R.id.btnCachePreset300 to 300,
            R.id.btnCachePreset600 to 600
        )
        presets.forEach { (id, mb) ->
            findViewById<TextView>(id).setOnClickListener {
                sliderCache.value = mb.toFloat()
                tvCacheValue.text = cacheLabel(mb)
                saveCacheLimit(mb)
            }
        }

        findViewById<TextView>(R.id.btnClearCache).setOnClickListener { confirmClearCache() }
    }

    private fun currentCacheMb(): Int {
        // Snap to the slider's step: Material Slider throws if `value` is off-grid, and a stale
        // preference (e.g. the historic 150 MB default written by an older build) must never
        // crash the screen.
        val mb = (AccountPrefs.audioCacheMaxBytes / MB).toInt().coerceAtLeast(0)
        return (mb / CACHE_STEP_MB * CACHE_STEP_MB).coerceIn(0, CACHE_MAX_MB)
    }

    private fun cacheLabel(mb: Int): String = if (mb <= 0) "Off" else "$mb MB"

    private fun saveCacheLimit(mb: Int) {
        val clampedMb = mb.coerceAtLeast(0)
        AccountPrefs.audioCacheMaxBytes = clampedMb * MB
        tvCacheValue.text = cacheLabel(clampedMb)
        lifecycleScope.launch {
            val reclaimed = withContext(Dispatchers.IO) {
                val before = DirectAudioCache.usageBytes()
                DirectAudioCache.applyMaxSize()
                (before - DirectAudioCache.usageBytes()).coerceAtLeast(0L)
            }
            refreshCacheUsage()
            pushSettingsToPlayer()
            if (reclaimed > 0L) {
                Toast.makeText(this@SettingsActivity, "${formatBytes(reclaimed)} trimmed", Toast.LENGTH_SHORT)
                    .show()
            }
        }
    }

    private fun refreshCacheUsage() {
        lifecycleScope.launch {
            val stats = withContext(Dispatchers.IO) {
                DirectAudioCache.usageBytes() to DirectAudioCache.cachedTrackCount()
            }
            val (used, tracks) = stats
            val budget = AccountPrefs.audioCacheMaxBytes
            tvCacheUsage.text = if (budget <= 0L) {
                "Caching is off · ${formatBytes(used)} stored"
            } else {
                "${formatBytes(used)} of ${formatBytes(budget)} · $tracks ${if (tracks == 1) "track" else "tracks"}"
            }
            pbCacheUsage.progress = if (budget > 0L) {
                ((used * 1000L) / budget).toInt().coerceIn(0, 1000)
            } else {
                0
            }
        }
    }

    private fun confirmClearCache() {
        AlertDialog.Builder(this)
            .setTitle("Clear offline cache?")
            .setMessage("Cached songs are deleted from this device. Your liked tracks, playlists and history are not affected.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Clear") { _, _ ->
                lifecycleScope.launch {
                    val reclaimed = withContext(Dispatchers.IO) { DirectAudioCache.clearAll() }
                    refreshCacheUsage()
                    Toast.makeText(
                        this@SettingsActivity,
                        "${formatBytes(reclaimed)} of cache cleared",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            .show()
    }

    // ---- RESUME ----

    private fun setupResumeRow() {
        switchResume.isChecked = AccountPrefs.resumeLastTrack
        findViewById<LinearLayout>(R.id.rowResume).setOnClickListener {
            val next = !switchResume.isChecked
            switchResume.isChecked = next
            AccountPrefs.resumeLastTrack = next
            if (!next) {
                // Drop the saved queue so the next cold start really does begin empty.
                lifecycleScope.launch(Dispatchers.IO) { PlaybackStateStore.clear(applicationContext) }
                Toast.makeText(this, "Next launch starts with an empty player", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Last song will be restored on launch", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** Let the live session re-resolve the current track with the new quality / cache budget. */
    private fun pushSettingsToPlayer() {
        runCatching {
            startService(Intent(this, PlaybackService::class.java).apply {
                action = PlaybackService.ACTION_APPLY_SETTINGS
            })
        }
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 MB"
        val mb = bytes.toDouble() / MB
        return when {
            mb >= 1024 -> String.format(Locale.US, "%.2f GB", mb / 1024.0)
            mb >= 10 -> String.format(Locale.US, "%.0f MB", mb)
            else -> String.format(Locale.US, "%.1f MB", mb)
        }
    }

    private companion object {
        const val MB = 1024L * 1024L
        const val CACHE_STEP_MB = 25
        const val CACHE_MAX_MB = 1000
    }

    /** Switches for each shelf the home tab has shown. */
    private fun showHomeSections() {
        fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
        val list = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.surface_dark))
            setPadding(dp(20), dp(16), dp(20), dp(24))
        }
        list.addView(TextView(this).apply {
            text = "Home sections"
            textSize = 20f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.text_primary))
        })
        val hidden = HomePrefs.hidden(this)
        val keys = HomePrefs.known(this)
        if (keys.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "Open the Home tab once, then choose its sections here."
                setTextColor(getColor(R.color.text_secondary))
                setPadding(0, dp(12), 0, 0)
            })
        }
        keys.forEach { key ->
            list.addView(com.google.android.material.materialswitch.MaterialSwitch(this).apply {
                text = key
                textSize = 15f
                setTextColor(getColor(R.color.text_primary))
                minHeight = dp(52)
                isChecked = key !in hidden
                setOnCheckedChangeListener { _, checked -> HomePrefs.setHidden(context, key, !checked) }
            })
        }
        com.google.android.material.bottomsheet.BottomSheetDialog(this).apply {
            setContentView(android.widget.ScrollView(context).apply { addView(list) })
            show()
        }
    }
}
