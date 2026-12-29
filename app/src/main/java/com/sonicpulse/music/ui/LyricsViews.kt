package com.sonicpulse.music.ui

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.lifecycleScope
import androidx.media3.session.MediaController
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.sonicpulse.music.data.lyrics.LyricLine
import com.sonicpulse.music.data.lyrics.LyricsQuery
import com.sonicpulse.music.data.lyrics.LyricsRepository
import com.sonicpulse.music.data.lyrics.LyricsResult
import com.sonicpulse.music.data.lyrics.LyricsSettings
import com.sonicpulse.music.data.lyrics.LyricsSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Full-height synced lyrics: follows playback, highlights word by word and can retime a song. */
class LyricsSheet(
    private val activity: AppCompatActivity,
    private val query: LyricsQuery,
    private val fallback: LyricsQuery?,
    private val accent: Int,
    private val surface: Int,
    private val controller: () -> MediaController?,
    private val onChanged: (LyricsResult?) -> Unit,
) {
    private val dialog = BottomSheetDialog(activity)
    private val container = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val scroll = ScrollView(activity)
    private val progress = ProgressBar(activity)
    private val sourceLabel = chip("Source") { chooseSource() }
    private val offsetLabel = chip("0.0s") { setSongOffset(0) }
    private var result: LyricsResult? = null
    private var lineViews: List<TextView> = emptyList()
    private var activeIndex = -1
    private var touchedAt = 0L
    private var loadJob: Job? = null
    private var tickJob: Job? = null

    fun show() {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                val r = dp(28).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setColor(surface)
            }
            setPadding(dp(20), dp(16), dp(20), dp(12))
        }
        val bar = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(sourceLabel)
            addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(chip("−0.5") { setSongOffset(LyricsSettings.songOffsetMs(query.videoId) - 500) })
            addView(offsetLabel)
            addView(chip("+0.5") { setSongOffset(LyricsSettings.songOffsetMs(query.videoId) + 500) })
        }
        root.addView(bar)
        root.addView(progress)
        container.setPadding(0, dp(12), 0, dp(160))
        scroll.addView(container)
        scroll.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_MOVE) touchedAt = System.currentTimeMillis()
            false
        }
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (activity.resources.displayMetrics.heightPixels * 0.74f).toInt()
            )
        )
        dialog.setContentView(root)
        (root.parent as? View)?.setBackgroundColor(Color.TRANSPARENT)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.behavior.isDraggable = false
        if (LyricsSettings.keepScreenOn) root.keepScreenOn = true
        dialog.setOnDismissListener {
            loadJob?.cancel()
            tickJob?.cancel()
        }
        dialog.show()
        showOffset()
        load(LyricsSettings.enabledOrder, skipCache = false)
        tickJob = activity.lifecycleScope.launch {
            while (isActive) {
                tick()
                delay(if ((result?.timing ?: 0) == 2) 60L else 200L)
            }
        }
    }

    private fun load(order: List<LyricsSource>, skipCache: Boolean) {
        loadJob?.cancel()
        progress.visibility = View.VISIBLE
        loadJob = activity.lifecycleScope.launch {
            val prefer = LyricsSettings.preferWordSync
            var found = LyricsRepository.fetch(query, order, prefer, skipCache) { render(it) }
            if (found == null && fallback != null) {
                found = LyricsRepository.fetch(fallback, order, prefer, skipCache) { render(it) }
            }
            progress.visibility = View.GONE
            if (found != null) {
                render(found)
                onChanged(found)
            } else if (result == null) {
                message("No lyrics found for this song.\nTap \"Source\" to try one source at a time.")
            }
        }
    }

    private fun message(text: String) {
        container.removeAllViews()
        lineViews = emptyList()
        container.addView(TextView(activity).apply {
            this.text = text
            textSize = 16f
            setTextColor(DIM)
        })
    }

    private fun render(lyrics: LyricsResult) {
        if (lyrics == result && lineViews.isNotEmpty()) return
        result = lyrics
        activeIndex = -1
        sourceLabel.text = lyrics.source + if (lyrics.timing == 0) " · not synced" else ""
        container.removeAllViews()
        lineViews = lyrics.lines.map { line ->
            TextView(activity).apply {
                text = line.text.ifBlank { "♪" }
                textSize = LyricsSettings.textSizeSp.toFloat()
                setTypeface(Typeface.DEFAULT, if (lyrics.isSynced) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (lyrics.isSynced) DIM else Color.WHITE)
                gravity = if (LyricsSettings.centered) Gravity.CENTER_HORIZONTAL else Gravity.START
                setPadding(0, dp(LyricsSettings.lineGapDp), 0, dp(LyricsSettings.lineGapDp))
                if (lyrics.isSynced && LyricsSettings.tapToSeek) {
                    setOnClickListener {
                        controller()?.seekTo(
                            (line.startMs - LyricsSettings.totalOffsetMs(query.videoId)).coerceAtLeast(0L)
                        )
                        touchedAt = 0L
                    }
                }
                container.addView(this, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
    }

    private fun tick() {
        val lyrics = result ?: return
        if (!lyrics.isSynced || lineViews.size != lyrics.lines.size) return
        val pos = (controller()?.currentPosition ?: return) + LyricsSettings.totalOffsetMs(query.videoId)
        val index = lyrics.lines.indexOfLast { it.startMs <= pos + 80L }
        if (index != activeIndex) {
            lineViews.getOrNull(activeIndex)?.apply {
                text = lyrics.lines[activeIndex].text.ifBlank { "♪" }
                setTextColor(DIM)
            }
            activeIndex = index
            val view = lineViews.getOrNull(index) ?: return
            view.setTextColor(accent)
            if (LyricsSettings.autoScroll && System.currentTimeMillis() - touchedAt > 4_000L) {
                view.post { scroll.smoothScrollTo(0, (view.top - scroll.height / 3).coerceAtLeast(0)) }
            }
        }
        val line = lyrics.lines.getOrNull(index) ?: return
        if (line.words.isNotEmpty()) paintWords(lineViews[index], line, pos)
    }

    /** Words already sung take the accent colour; the rest stay white. */
    private fun paintWords(view: TextView, line: LyricLine, pos: Long) {
        val text = StringBuilder()
        var sung = 0
        line.words.forEach { word ->
            text.append(word.text)
            if (word.startMs <= pos) sung = text.length
            if (word.spaceAfter) text.append(' ')
        }
        val span = SpannableString(text.toString().trimEnd())
        span.setSpan(ForegroundColorSpan(accent), 0, sung.coerceAtMost(span.length), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        view.setTextColor(Color.WHITE)
        view.text = span
    }

    private fun chooseSource() {
        val picker = BottomSheetDialog(activity)
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(24))
        }
        fun entry(title: String, info: String, selected: Boolean, pick: () -> Unit) {
            val row = LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(14), dp(10))
                background = GradientDrawable().apply {
                    cornerRadius = dp(18).toFloat()
                    setColor(if (selected) ColorUtils.setAlphaComponent(accent, 0x30) else 0x12FFFFFF)
                    if (selected) setStroke(dp(1), accent)
                }
                setOnClickListener {
                    picker.dismiss()
                    pick()
                }
            }
            row.addView(TextView(activity).apply {
                text = title.take(1).uppercase()
                textSize = 16f
                gravity = Gravity.CENTER
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(accent)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0x1FFFFFFF)
                }
            }, LinearLayout.LayoutParams(dp(38), dp(38)))
            row.addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply {
                    text = title
                    textSize = 15f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                })
                addView(TextView(activity).apply {
                    text = info
                    textSize = 12f
                    setTextColor(DIM)
                })
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
            if (selected) row.addView(TextView(activity).apply {
                text = "✓"
                textSize = 18f
                setTextColor(accent)
            })
            list.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) })
        }

        list.addView(View(activity).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(2).toFloat()
                setColor(0x55FFFFFF)
            }
        }, LinearLayout.LayoutParams(dp(36), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(8)
        })
        list.addView(TextView(activity).apply {
            text = "Lyrics source"
            textSize = 19f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(4), dp(14), 0, dp(4))
        })

        fun use(order: List<LyricsSource>) {
            result = null
            message("Searching…")
            sourceLabel.text = "Source"
            load(order, skipCache = true)
        }
        entry("Best available", "Ask every enabled source again", false) { use(LyricsSettings.enabledOrder) }
        LyricsSource.entries
            .filter { it != LyricsSource.SIMPMUSIC || query.isVideo }
            .forEach { source ->
                entry(source.label, source.info, result?.source == source.label) { use(listOf(source)) }
            }

        val frame = ScrollView(activity).apply {
            background = GradientDrawable().apply {
                val r = dp(28).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setColor(ColorUtils.blendARGB(surface, Color.BLACK, 0.35f))
            }
            addView(list)
        }
        picker.setContentView(frame)
        (frame.parent as? View)?.setBackgroundColor(Color.TRANSPARENT)
        picker.behavior.skipCollapsed = true
        picker.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        picker.show()
    }

    private fun setSongOffset(value: Int) {
        LyricsSettings.setSongOffsetMs(query.videoId, value)
        showOffset()
        activeIndex = -1
        lineViews.forEach { if (result?.isSynced == true) it.setTextColor(DIM) }
        onChanged(result)
    }

    private fun showOffset() {
        offsetLabel.text = "%+.1fs".format(LyricsSettings.songOffsetMs(query.videoId) / 1000f)
    }

    private fun chip(label: String, onClick: () -> Unit) = TextView(activity).apply {
        text = label
        textSize = 13f
        setTextColor(Color.WHITE)
        setPadding(dp(12), dp(7), dp(12), dp(7))
        background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(0x22FFFFFF)
        }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(6) }
        setOnClickListener { onClick() }
    }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

    private companion object {
        const val DIM = 0x80FFFFFF.toInt()
    }
}
