package com.sonicpulse.music.ui

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.recyclerview.widget.RecyclerView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView.ViewHolder
import coil.load
import coil.transform.RoundedCornersTransformation
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.sonicpulse.music.R
import com.sonicpulse.music.data.DownloadFormat
import com.sonicpulse.music.data.DownloadState
import com.sonicpulse.music.data.DownloadTask
import com.sonicpulse.music.player.DownloadEngine
import com.sonicpulse.music.player.DownloadNotifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * A row of the Downloads list: a section header, or one download.
 *
 * Headers live inside the list rather than above it so the "downloading" block scrolls away and the saved
 * block can be reached in one flick even when eight songs are in flight.
 */
private data class DownloadRow(
    val key: String,
    val header: String? = null,
    val task: DownloadTask? = null
)

/**
 * The Downloads sheet.
 *
 * Sections are ordered by what needs attention: queued and running first, then paused and failed (both
 * waiting on the user), then saved. Each in-flight row shows the same four numbers as the notification —
 * bytes down, total, speed, time left — because those are what make a slow download explicable instead of
 * just silent.
 *
 * The list is driven by [DownloadEngine.tasks], so it needs no manual refresh and stays correct while the
 * sheet is open. Live progress is applied through DiffUtil payloads, which touch only the numbers and the
 * bar: rebinding the whole row several times a second would reload artwork and make the list shimmer.
 */
object DownloadsSheet {

    private const val PAYLOAD_PROGRESS = "progress"

    fun show(activity: Activity, onPlay: (DownloadTask) -> Unit = {}) {
        val dialog = BottomSheetDialog(activity)
        val context = activity
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(context.getColor(R.color.surface_dark))
            setPadding(0, 20, 0, 16)
        }

        root.addView(headerBlock(context, dialog))

        val summary = TextView(context).apply {
            setTextColor(context.getColor(R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(context, 22), 0, dp(context, 22), dp(context, 10))
        }
        root.addView(summary)

        val controls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 18), 0, dp(context, 18), dp(context, 12))
        }
        val pauseAll = chip(context, "Pause all") { DownloadEngine.pauseAll() }
        val resumeAll = chip(context, "Resume all") { DownloadEngine.resumeAll() }
        val openFolder = chip(context, "Open file") {
            DownloadEngine.tasks.value.firstOrNull { it.isFinished }?.let {
                DownloadNotifier.openExternally(context, it.contentUri)
            }
        }
        controls.addView(pauseAll)
        controls.addView(resumeAll)
        controls.addView(openFolder)
        root.addView(controls)

        val divider = View(context).apply {
            setBackgroundColor(context.getColor(R.color.divider_dark))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        }
        root.addView(divider)

        val adapter = DownloadRowAdapter(context, onPlay)
        val list = RecyclerView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (context.resources.displayMetrics.heightPixels * 0.58f).toInt()
            )
            setPadding(dp(context, 6), dp(context, 6), dp(context, 6), dp(context, 6))
            clipToPadding = false
            layoutManager = LinearLayoutManager(context)
            this.adapter = adapter
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        root.addView(list)

        val empty = TextView(context).apply {
            text = "Nothing downloaded yet.\n\nUse ⋮ → Download in the player and the song is saved to " +
                "Music/SonicPulse, where it stays playable without a connection."
            setTextColor(context.getColor(R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(0f, 1.35f)
            setPadding(dp(context, 22), dp(context, 26), dp(context, 22), dp(context, 26))
            visibility = View.GONE
        }
        root.addView(empty)

        dialog.setContentView(root)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        dialog.setOnDismissListener { scope.cancel() }
        dialog.show()

        var lastSignature = ""
        scope.launch {
            DownloadEngine.tasks.collect { tasks ->
                adapter.submitRows(buildRows(tasks))
                empty.visibility = if (tasks.isEmpty()) View.VISIBLE else View.GONE
                list.visibility = if (tasks.isEmpty()) View.GONE else View.VISIBLE
                controls.visibility = if (tasks.isEmpty()) View.GONE else View.VISIBLE
                pauseAll.visibility =
                    if (tasks.any { it.state == DownloadState.RUNNING || it.state == DownloadState.QUEUED })
                        View.VISIBLE else View.GONE
                resumeAll.visibility =
                    if (tasks.any { it.state == DownloadState.PAUSED || it.state == DownloadState.FAILED })
                        View.VISIBLE else View.GONE
                openFolder.visibility =
                    if (tasks.any { it.isFinished }) View.VISIBLE else View.GONE
                val signature = "${tasks.size}:${tasks.count { it.isInFlight }}"
                if (signature != lastSignature) {
                    lastSignature = signature
                    summary.text = summaryLine(tasks)
                }
            }
        }
        scope.launch { summary.text = summaryLine(DownloadEngine.tasks.value) }
    }

    private fun summaryLine(tasks: List<DownloadTask>): String {
        val active = tasks.count { it.isInFlight }
        val saved = tasks.filter { it.isFinished }
        val savedBytes = saved.sumOf { if (totalKnown(it)) it.totalBytes else it.doneBytes }
        return buildString {
            if (active > 0) append("$active active  ·  ")
            append("${saved.size} saved")
            if (savedBytes > 0L) append("  ·  ${DownloadFormat.bytes(savedBytes)}")
            append("  ·  Music/SonicPulse")
        }
    }

    private fun totalKnown(task: DownloadTask): Boolean = task.totalBytes > 0L

    private fun buildRows(tasks: List<DownloadTask>): List<DownloadRow> {
        val rows = ArrayList<DownloadRow>(tasks.size + 2)
        val inFlight = tasks.filter {
            it.state == DownloadState.RUNNING || it.state == DownloadState.QUEUED
        }
        val waiting = tasks.filter {
            it.state == DownloadState.PAUSED || it.state == DownloadState.FAILED
        }
        val saved = tasks.filter { it.isFinished }
        if (inFlight.isNotEmpty()) {
            rows.add(DownloadRow("h:active", "DOWNLOADING"))
            inFlight.forEach { rows.add(DownloadRow("t:${it.videoId}", task = it)) }
        }
        if (waiting.isNotEmpty()) {
            rows.add(DownloadRow("h:waiting", "PAUSED & NEEDS ATTENTION"))
            waiting.forEach { rows.add(DownloadRow("t:${it.videoId}", task = it)) }
        }
        if (saved.isNotEmpty()) {
            rows.add(DownloadRow("h:saved", "SAVED ON THIS PHONE"))
            saved.forEach { rows.add(DownloadRow("t:${it.videoId}", task = it)) }
        }
        return rows
    }

    // ---------------------------------------------------------------- header

    /**
     * Title low-left, close in the top-right corner.
     *
     * The ✕ deliberately sits above the title rather than beside it: the sheet's top edge is where a thumb
     * already is after the flick that opened it, and a close control inline with the heading forces a reach
     * past the list's first row. A FrameLayout gives both corners to their own anchor without a nested row.
     */
    private fun headerBlock(context: Context, dialog: BottomSheetDialog): View {
        val frame = FrameLayout(context).apply {
            setPadding(dp(context, 22), dp(context, 10), dp(context, 10), dp(context, 2))
        }
        frame.addView(
            View(context).apply { background = pill(context, 0x33FFFFFF, dp(context, 3)) },
            FrameLayout.LayoutParams(dp(context, 34), dp(context, 3)).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            }
        )
        frame.addView(
            TextView(context).apply {
                text = "Downloads"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            },
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.START or Gravity.BOTTOM
                topMargin = dp(context, 26)
            }
        )
        frame.addView(
            ImageView(context).apply {
                setImageResource(R.drawable.ic_close)
                imageTintList =
                    android.content.res.ColorStateList.valueOf(context.getColor(R.color.text_secondary))
                setPadding(dp(context, 9), dp(context, 9), dp(context, 9), dp(context, 9))
                isClickable = true
                contentDescription = "Close"
                background = selectableBackground(
                    context, android.R.attr.selectableItemBackgroundBorderless
                )
                setOnClickListener { dialog.dismiss() }
            },
            FrameLayout.LayoutParams(dp(context, 42), dp(context, 42)).apply {
                gravity = Gravity.TOP or Gravity.END
            }
        )
        return frame
    }

    // ---------------------------------------------------------------- adapter

    private class DownloadRowAdapter(
        private val context: Context,
        private val onPlay: (DownloadTask) -> Unit
    ) : ListAdapter<DownloadRow, ViewHolder>(DIFF) {

        fun submitRows(rows: List<DownloadRow>) = submitList(rows)

        override fun getItemViewType(position: Int): Int =
            if (getItem(position).header != null) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
            if (viewType == 0) HeaderHolder(
                TextView(parent.context).apply {
                    setTextColor(context.getColor(R.color.text_muted))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    letterSpacing = 0.09f
                    setPadding(dp(context, 18), dp(context, 16), dp(context, 18), dp(context, 6))
                }
            ) else TaskHolder(build(parent))

        /** Full bind. RecyclerView calls this whenever no payload is supplied. */
        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val row = getItem(position)
            if (holder is HeaderHolder) {
                holder.text.text = row.header
                return
            }
            if (holder is TaskHolder) {
                row.task?.let { holder.bindFull(context, it, onPlay) }
            }
        }

        /**
         * Partial bind. RecyclerView demands both overloads: with a payload list it comes here, and only
         * the transfer numbers are rewritten, which is what keeps artwork from reloading several times a
         * second while a file is coming down.
         */
        override fun onBindViewHolder(
            holder: ViewHolder,
            position: Int,
            payloads: MutableList<Any>
        ) {
            val row = getItem(position)
            val task = row.task
            if (payloads.isNotEmpty() && holder is TaskHolder && task != null &&
                payloads.contains(PAYLOAD_PROGRESS)
            ) {
                holder.bindProgress(task)
                return
            }
            onBindViewHolder(holder, position)
        }

        private companion object {
            val DIFF = object : DiffUtil.ItemCallback<DownloadRow>() {
                override fun areItemsTheSame(oldItem: DownloadRow, newItem: DownloadRow) =
                    oldItem.key == newItem.key

                override fun areContentsTheSame(oldItem: DownloadRow, newItem: DownloadRow) =
                    oldItem.task == newItem.task && oldItem.header == newItem.header

                override fun getChangePayload(oldItem: DownloadRow, newItem: DownloadRow): Any? {
                    val a = oldItem.task ?: return null
                    val b = newItem.task ?: return null
                    // Only the transfer numbers changed: repaint the numbers, leave the artwork alone.
                    val metadataChanged = a.title != b.title || a.artist != b.artist ||
                        a.artUrl != b.artUrl || a.state != b.state || a.error != b.error
                    return if (metadataChanged) null else PAYLOAD_PROGRESS
                }
            }
        }
    }

    private class HeaderHolder(val text: TextView) : ViewHolder(text)

    /**
     * One download row.
     *
     * Layout is fixed rather than state-dependent: art, two lines of identity, a line of transfer numbers,
     * a bar, and a trailing column with the percentage above the action. Keeping the skeleton identical
     * means rows do not jump as a task moves between queued, running and saved.
     */
    private class TaskHolder(private val shell: LinearLayout) : ViewHolder(shell) {

        private val art = shell.findViewWithTag<ImageView>("art")
        private val title = shell.findViewWithTag<TextView>("title")
        private val artist = shell.findViewWithTag<TextView>("artist")
        private val numbers = shell.findViewWithTag<TextView>("numbers")
        private val percent = shell.findViewWithTag<TextView>("percent")
        private val fill = shell.findViewWithTag<View>("fill")
        private val tail = shell.findViewWithTag<LinearLayout>("tail")
        private var loadedArt: String? = null
        private var current: DownloadTask? = null

        fun bindFull(context: Context, task: DownloadTask, onPlay: (DownloadTask) -> Unit) {
            current = task
            title.text = task.title.ifBlank { task.videoId }
            title.startMarqueeOnOverflow()
            artist.text = task.artist.ifBlank { "Unknown artist" }
            artist.startMarqueeOnOverflow()
            if (task.artUrl != loadedArt) {
                loadedArt = task.artUrl
                val radius = (10 * context.resources.displayMetrics.density)
                art.load(task.artUrl) {
                    placeholder(R.drawable.bg_player_tile)
                    error(R.drawable.bg_player_tile)
                    crossfade(false)
                    size(96)
                    transformations(RoundedCornersTransformation(radius))
                }
            }
            tail.removeAllViews()
            when (task.state) {
                DownloadState.RUNNING, DownloadState.QUEUED -> {
                    tail.addView(
                        chip(context, if (task.state == DownloadState.RUNNING) "Pause" else "Cancel") {
                            if (task.state == DownloadState.RUNNING) DownloadEngine.pause(task.videoId)
                            else DownloadEngine.cancel(task.videoId)
                        }
                    )
                }
                DownloadState.PAUSED -> {
                    tail.addView(chip(context, "Resume") { DownloadEngine.resume(task.videoId) })
                    tail.addView(chip(context, "Remove") { DownloadEngine.cancel(task.videoId) })
                }
                DownloadState.FAILED -> {
                    tail.addView(chip(context, "Retry") { DownloadEngine.retry(task.videoId) })
                    tail.addView(chip(context, "Remove") { DownloadEngine.cancel(task.videoId) })
                }
                DownloadState.DONE -> {
                    tail.addView(chip(context, "Play") { onPlay(task) })
                    tail.addView(chip(context, "Delete") { DownloadEngine.removeDownload(task.videoId) })
                }
            }
            shell.setOnClickListener {
                if (task.state == DownloadState.DONE) {
                    DownloadNotifier.openExternally(context, task.contentUri)
                }
            }
            bindProgress(task)
        }

        fun bindProgress(task: DownloadTask) {
            // A task that has every byte but no saved file must not read as "100%" — the number people
            // trust for "done". Failed says failed.
            percent.text = when {
                task.state == DownloadState.FAILED -> "failed"
                task.isFinished -> "saved"
                task.totalBytes > 0L -> "${task.percent}%"
                task.state == DownloadState.RUNNING -> "…"
                else -> "—"
            }
            numbers.text = DownloadFormat.detailLine(task)
            val fraction = if (task.isFinished) 1f else task.fraction
            val params = fill.layoutParams as? LinearLayout.LayoutParams ?: return
            val previous = params.weight
            params.weight = fraction
            fill.layoutParams = params
            (fill.parent as? View)?.let { track ->
                track.alpha = if (task.state == DownloadState.RUNNING) 1f else 0.55f
            }
            if (previous != fraction && fraction > 0f) {
                fill.animate().cancel()
            }
            val accent = when (task.state) {
                DownloadState.FAILED -> 0xFFFF6B6B.toInt()
                DownloadState.PAUSED -> 0xFFB3B3B3.toInt()
                DownloadState.DONE -> 0xFF7BE0A0.toInt()
                else -> Color.WHITE
            }
            fill.background = pill(fill.context, accent, dp(fill.context, 3))
            itemView.alpha = if (task.state == DownloadState.QUEUED) 0.82f else 1f
        }
    }

    private fun build(parent: ViewGroup): LinearLayout {
        val context = parent.context
        val shell = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 16), dp(context, 12), dp(context, 16), dp(context, 12))
            isClickable = true
            background = selectableItemBackground(context)
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).also { it.bottomMargin = dp(context, 2) }
        }
        val art = ImageView(context).apply {
            tag = "art"
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = pill(context, 0x14FFFFFF, dp(context, 10))
            layoutParams = LinearLayout.LayoutParams(dp(context, 46), dp(context, 46))
        }
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).also {
                it.marginStart = dp(context, 12)
            }
        }
        val identity = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context).apply {
            tag = "title"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val percent = TextView(context).apply {
            tag = "percent"
            setTextColor(context.getColor(R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.END
            setPadding(dp(context, 8), 0, 0, 0)
        }
        identity.addView(title)
        identity.addView(percent)
        val artist = TextView(context).apply {
            tag = "artist"
            setTextColor(context.getColor(R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(context, 1), 0, 0)
        }
        val numbers = TextView(context).apply {
            tag = "numbers"
            setTextColor(context.getColor(R.color.text_muted))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(context, 4), 0, 0)
        }
        val track = LinearLayout(context).apply {
            tag = "track"
            orientation = LinearLayout.HORIZONTAL
            weightSum = 1f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 5)
            ).also { it.topMargin = dp(context, 7) }
            background = pill(context, 0x1FFFFFFF, dp(context, 3))
        }
        val fill = View(context).apply {
            tag = "fill"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0f)
            background = pill(context, Color.WHITE, dp(context, 3))
        }
        val rest = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }
        track.addView(fill)
        track.addView(rest)
        val tail = LinearLayout(context).apply {
            tag = "tail"
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            setPadding(dp(context, 10), 0, 0, 0)
        }
        column.addView(identity)
        column.addView(artist)
        column.addView(numbers)
        column.addView(track)
        shell.addView(art)
        shell.addView(column)
        shell.addView(tail)
        return shell
    }

    // ---------------------------------------------------------------- small pieces

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private fun pill(context: Context, color: Int, radius: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = radius.toFloat()
        }

    private fun selectableItemBackground(context: Context): android.graphics.drawable.Drawable? =
        selectableBackground(context, android.R.attr.selectableItemBackground)

    private fun selectableBackground(context: Context, attr: Int): android.graphics.drawable.Drawable? {
        val out = TypedValue()
        val found = context.theme.resolveAttribute(attr, out, true)
        return if (found && out.resourceId != 0) runCatching {
            androidx.core.content.ContextCompat.getDrawable(context, out.resourceId)
        }.getOrNull() else null
    }

    private fun chip(context: Context, label: String, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            setTextColor(context.getColor(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            background = context.getDrawable(R.drawable.bg_sheet_chip)
            setPadding(dp(context, 12), dp(context, 7), dp(context, 12), dp(context, 7))
            isClickable = true
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).also { it.marginEnd = dp(context, 8); it.topMargin = dp(context, 4) }
        }
}
