package com.sonicpulse.music.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.load
import coil.transform.RoundedCornersTransformation
import com.google.common.util.concurrent.ListenableFuture
import com.sonicpulse.music.R
import com.sonicpulse.music.data.DownloadFormat
import com.sonicpulse.music.data.DownloadState
import com.sonicpulse.music.data.DownloadStore
import com.sonicpulse.music.data.DownloadTask
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.player.DownloadEngine
import com.sonicpulse.music.player.DownloadNotifier
import com.sonicpulse.music.player.PlaybackService
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * The Downloads page — a full screen rather than a sheet.
 *
 * A sheet is the wrong container for this content. A download list is watched over minutes, not seconds:
 * it gets opened, left open while a file comes down, and scrolled between what is still moving and what is
 * already saved. A half-expanded sheet covering half the display makes all three awkward, and leaves no
 * room for the header that answers the only question a download page really has — is anything still going?
 *
 * The structure follows the collection screens users already know: artwork block, a title card with the
 * count and total time, Shuffle / Play all, then the list, with in-progress tasks pinned above the saved
 * ones so pending work is never buried under finished work.
 *
 * Every playback path here goes through [PlaybackService]. A saved track is read from its file by the data
 * source, which is why Play all still works with the radio off.
 */
class DownloadsActivity : AppCompatActivity() {

    private enum class SortKey { DATE, TITLE, ARTIST, SIZE, DURATION }

    private var sortKey = SortKey.DATE
    private var sortDescending = true
    private var query = ""
    private var selectMode = false
    private val selected = HashSet<String>()

    private lateinit var list: RecyclerView
    private lateinit var adapter: DownloadsAdapter

    // Built inside onCreateViewHolder, so the first flow emission can arrive before any of them exists.
    // lateinit here would throw UninitializedPropertyAccessException on the very first render pass.
    private var tvMeta: TextView? = null
    private var tvSortLabel: TextView? = null
    private var btnShuffle: LinearLayout? = null
    private var btnPlayAll: LinearLayout? = null
    private var searchBox: LinearLayout? = null
    private var etSearch: EditText? = null

    /** Saved downloads in the order the list shows them, so a row tap can index into the real queue. */
    private var savedTasks: List<DownloadTask> = emptyList()

    private var mediaController: MediaController? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        DownloadNotifier.ensureChannel(this)
        DownloadEngine.init(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.bg_dark))
        }
        root.addView(topBar())
        list = RecyclerView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            layoutManager = LinearLayoutManager(this@DownloadsActivity)
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(0, 0, 0, dp(30))
        }
        adapter = DownloadsAdapter()
        list.adapter = adapter
        root.addView(list)
        setContentView(root)

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }

        lifecycleScope.launch {
            DownloadEngine.tasks.collectLatest { tasks -> render(tasks) }
        }
    }

    override fun onStart() {
        super.onStart()
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, token).buildAsync()
        controllerFuture?.addListener({
            mediaController = runCatching { controllerFuture?.get() }.getOrNull()
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onStop() {
        mediaController = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onStop()
    }

    // ---------------------------------------------------------------- top bar

    private fun topBar(): View {
        val bar = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56))
        }
        bar.addView(
            iconButton(R.drawable.ic_arrow_back, "Back") { finish() },
            FrameLayout.LayoutParams(dp(46), dp(46)).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                marginStart = dp(6)
            }
        )
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        actions.addView(iconButton(R.drawable.ic_edit, "Select") { toggleSelectMode() })
        actions.addView(iconButton(R.drawable.ic_more, "More") { showPageMenu(it) })
        actions.addView(iconButton(R.drawable.ic_delete, "Delete") { onDeleteClicked() })
        bar.addView(
            actions,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                marginEnd = dp(6)
            }
        )
        return bar
    }

    private fun iconButton(iconRes: Int, description: String, onClick: (View) -> Unit): ImageView =
        ImageView(this).apply {
            setImageResource(iconRes)
            ImageViewCompat.setImageTintList(this, tintList(Color.WHITE))
            contentDescription = description
            setPadding(dp(11), dp(11), dp(11), dp(11))
            isClickable = true
            isFocusable = true
            background = themeDrawable(android.R.attr.selectableItemBackgroundBorderless)
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
            setOnClickListener { onClick(it) }
        }

    private fun tintList(value: Int): android.content.res.ColorStateList =
        android.content.res.ColorStateList.valueOf(value)

    /** The theme's own ripple, resolved rather than invented, so presses feel like the rest of the app. */
    private fun themeDrawable(attr: Int): android.graphics.drawable.Drawable? {
        val out = TypedValue()
        val found = theme.resolveAttribute(attr, out, true)
        return if (found && out.resourceId != 0) runCatching {
            ContextCompat.getDrawable(this, out.resourceId)
        }.getOrNull() else null
    }

    // ---------------------------------------------------------------- rendering

    private fun render(tasks: List<DownloadTask>) {
        val active = queueOrder(tasks.filter { it.isInFlight || it.state == DownloadState.FAILED })
        val saved = sortedSaved(
            tasks.filter { it.isFinished }.filter { task ->
                query.isBlank() || task.title.contains(query, true) || task.artist.contains(query, true)
            }
        )
        savedTasks = saved

        val entries = ArrayList<Entry>(tasks.size + 4)
        entries.add(Entry.Header)
        if (active.isNotEmpty()) {
            entries.add(Entry.Label("DOWNLOADING  ${active.size}"))
            active.forEach { entries.add(Entry.Active(it)) }
        }
        entries.add(Entry.SortBar)
        when {
            saved.isNotEmpty() -> {
                entries.add(Entry.Label(if (selectMode) "SELECTED  ${selected.size}" else "SAVED  ${saved.size}"))
                saved.forEach { entries.add(Entry.Saved(it, selectMode, selected.contains(it.videoId))) }
            }
            query.isNotBlank() -> entries.add(Entry.Label("NO SAVED SONGS MATCH THIS SEARCH"))
            active.isEmpty() -> entries.add(Entry.Label("NOTHING SAVED YET"))
        }
        adapter.submitList(entries)
        refreshCounts(tasks)
    }

    /**
     * The order a queue reads in: what is moving, then what is waiting to move, then what is stopped, then
     * what failed — and inside each group, oldest request first, because that is the order they were
     * promised. A list that reshuffles on every progress tick cannot be tapped reliably, so only the state
     * and the enqueue time decide position.
     */
    private fun queueOrder(tasks: List<DownloadTask>): List<DownloadTask> {
        fun rank(task: DownloadTask): Int = when (task.state) {
            DownloadState.RUNNING -> 0
            DownloadState.QUEUED -> 1
            DownloadState.PAUSED -> 2
            DownloadState.FAILED -> 3
            DownloadState.DONE -> 4
        }
        return tasks.sortedWith(compareBy({ rank(it) }, { it.createdAt }))
    }

    /**
     * Removing a queued or running transfer is deliberate, so it asks. Cancel is also the only place bytes
     * are thrown away: the pill on the row pauses, and only the cross deletes.
     */
    private fun confirmRemoveActive(task: DownloadTask) {
        AlertDialog.Builder(this)
            .setTitle("Cancel this download?")
            .setMessage("${task.title.ifBlank { "This song" }} will be removed from the queue and any bytes already fetched are deleted.")
            .setNegativeButton("Keep it", null)
            .setPositiveButton("Cancel download") { _, _ ->
                DownloadEngine.cancel(task.videoId)
                render(DownloadEngine.tasks.value)
            }
            .show()
    }

    private fun sortedSaved(tasks: List<DownloadTask>): List<DownloadTask> {
        val comparator: Comparator<DownloadTask> = when (sortKey) {
            SortKey.DATE -> compareBy { it.updatedAt }
            SortKey.TITLE -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.title }
            SortKey.ARTIST -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.artist }
            SortKey.SIZE -> compareBy { if (it.totalBytes > 0L) it.totalBytes else it.doneBytes }
            SortKey.DURATION -> compareBy { it.durationSec }
        }
        return if (sortDescending) tasks.sortedWith(comparator.reversed()) else tasks.sortedWith(comparator)
    }

    private fun refreshCounts(tasks: List<DownloadTask> = DownloadEngine.tasks.value) {
        val active = tasks.count { it.isInFlight }
        val saved = tasks.filter { it.isFinished }
        val minutes = saved.sumOf { it.durationSec } / 60L
        val bytes = saved.sumOf { if (it.totalBytes > 0L) it.totalBytes else it.doneBytes }
        tvMeta?.text = when {
            selectMode -> "${selected.size} selected"
            tasks.isEmpty() -> "No downloads on this phone"
            else -> buildString {
                append(saved.size).append(if (saved.size == 1) " song" else " songs")
                if (minutes > 0L) {
                    append(" · ").append(minutes)
                        .append(if (minutes == 1L) " minute" else " minutes")
                }
                if (bytes > 0L) append(" · ").append(DownloadFormat.bytes(bytes))
                if (active > 0) append(" · $active in progress")
            }
        }
        val playable = savedTasks.isNotEmpty() && !selectMode
        btnPlayAll?.alpha = if (playable) 1f else 0.4f
        btnPlayAll?.isClickable = playable
        btnShuffle?.alpha = if (playable) 1f else 0.4f
        btnShuffle?.isClickable = playable
        tvSortLabel?.text = when (sortKey) {
            SortKey.DATE -> "Date added"
            SortKey.TITLE -> "Title"
            SortKey.ARTIST -> "Artist"
            SortKey.SIZE -> "Size"
            SortKey.DURATION -> "Duration"
        } + if (sortDescending) "  ↓" else "  ↑"
    }

    private fun toggleSelectMode() {
        selectMode = !selectMode
        selected.clear()
        render(DownloadEngine.tasks.value)
    }

    private fun onDeleteClicked() {
        val targets = if (selectMode && selected.isNotEmpty()) {
            savedTasks.filter { selected.contains(it.videoId) }
        } else {
            savedTasks
        }
        if (targets.isEmpty()) {
            tip(if (selectMode) "Select a download first" else "Nothing to delete")
            return
        }
        AlertDialog.Builder(this)
            .setTitle(if (targets.size == 1) "Delete this download?" else "Delete ${targets.size} downloads?")
            .setMessage(
                "The files are removed from Music/${DownloadStore.PUBLISHED_FOLDER}. " +
                    "Streaming is not affected."
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                targets.forEach { DownloadEngine.removeDownload(it.videoId) }
                selected.clear()
                render(DownloadEngine.tasks.value)
            }
            .show()
    }

    private fun showPageMenu(anchor: View) {
        RowMenu.show(
            this, anchor, listOf(
                RowAction("Refresh", R.drawable.ic_settings, Color.WHITE) {
                    render(DownloadEngine.tasks.value)
                },
                RowAction("Pause all", R.drawable.ic_pause, Color.WHITE) { DownloadEngine.pauseAll() },
                RowAction("Resume all", R.drawable.ic_play, Color.WHITE) { DownloadEngine.resumeAll() },
                RowAction(
                    if (selectMode) "Exit select mode" else "Select downloads",
                    R.drawable.ic_edit, Color.WHITE
                ) { toggleSelectMode() },
                RowAction("Show in files", R.drawable.ic_share, Color.WHITE) {
                    savedTasks.firstOrNull()?.let { DownloadNotifier.openExternally(this, it.contentUri) }
                        ?: tip("Nothing saved yet")
                }
            )
        )
    }

    private fun showRowMenu(anchor: View, task: DownloadTask) {
        RowMenu.show(
            this, anchor, listOf(
                RowAction("Play now", R.drawable.ic_play, Color.WHITE) {
                    playAt(savedTasks.indexOfFirst { it.videoId == task.videoId })
                },
                RowAction("Open in another app", R.drawable.ic_share, Color.WHITE) {
                    DownloadNotifier.openExternally(this, task.contentUri)
                },
                RowAction("Delete download", R.drawable.ic_delete, 0xFFFF6B6B.toInt()) {
                    DownloadEngine.removeDownload(task.videoId)
                    render(DownloadEngine.tasks.value)
                }
            )
        )
    }

    private fun tip(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    // ---------------------------------------------------------------- playback

    private fun playAt(index: Int) = playSaved(index, shuffle = false)

    /**
     * Queues the saved downloads through the app's player.
     *
     * The media id stays a watch URL on purpose: the data source recognises it, finds the downloaded file,
     * and reads that instead of resolving a stream — so the queue behaves exactly like any other queue while
     * being completely offline.
     */
    private fun playSaved(startIndex: Int, shuffle: Boolean) {
        val songs = savedTasks.map {
            SongItem(
                videoId = it.videoId,
                title = it.title,
                artist = it.artist,
                url = "https://www.youtube.com/watch?v=${it.videoId}",
                thumbnailUrl = it.artUrl ?: "https://i.ytimg.com/vi/${it.videoId}/hqdefault.jpg",
                durationSec = it.durationSec
            )
        }
        if (songs.isEmpty()) return
        val controller = mediaController ?: run {
            tip("Player is still starting…")
            return
        }
        val order = if (shuffle) songs.shuffled() else songs
        val items = order.map { song ->
            val extras = Bundle().apply { putLong("durationSec", song.durationSec) }
            val metadata = MediaMetadata.Builder()
                .setTitle(song.title)
                .setArtist(song.artist)
                .setExtras(extras)
                .apply { song.thumbnailUrl?.let { setArtworkUri(Uri.parse(it)) } }
                .build()
            MediaItem.Builder().setMediaId(song.url).setUri(song.url).setMediaMetadata(metadata).build()
        }
        val start = if (shuffle) 0 else startIndex.coerceIn(items.indices)
        controller.sendCustomCommand(PlaybackService.CMD_RESET_RADIO_STATE, Bundle.EMPTY)
        controller.setMediaItems(items, start, 0L)
        controller.prepare()
        controller.play()
        startActivity(Intent(this, NowPlayingActivity::class.java))
    }

    // ---------------------------------------------------------------- header

    private fun buildHeaderView(): View {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(2), dp(20), dp(2))
        }

        val art = FrameLayout(this).apply {
            background = gradientRect(
                intArrayOf(0xFFFFB74D.toInt(), 0xFFF4712B.toInt(), 0xFFE8447A.toInt()), dp(26)
            )
        }
        art.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_download)
                ImageViewCompat.setImageTintList(this, tintList(0x59000000))
            },
            FrameLayout.LayoutParams(dp(96), dp(96)).apply { gravity = Gravity.CENTER }
        )
        column.addView(
            art,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(196))
        )

        val titleCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = solidRect(0xFF1A1A1A.toInt(), dp(20))
            setPadding(dp(20), dp(20), dp(20), dp(20))
        }
        titleCard.addView(TextView(this).apply {
            text = "Downloads"
            setTextColor(Color.WHITE)
            textSize = 26f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        tvMeta = TextView(this).apply {
            setTextColor(getColor(R.color.text_secondary))
            textSize = 14f
            setPadding(0, dp(6), 0, 0)
        }
        titleCard.addView(tvMeta)
        column.addView(
            titleCard,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        )

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnShuffle = actionButton("Shuffle", R.drawable.ic_shuffle, filled = false) {
            playSaved(0, shuffle = true)
        }
        btnPlayAll = actionButton("Play all", R.drawable.ic_play, filled = true) {
            playSaved(0, shuffle = false)
        }
        buttons.addView(
            btnShuffle, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(10) }
        )
        buttons.addView(btnPlayAll, LinearLayout.LayoutParams(0, dp(48), 1f))
        column.addView(
            buttons,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        )
        return column
    }

    private fun actionButton(label: String, iconRes: Int, filled: Boolean, onClick: () -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            background = if (filled) {
                solidRect(getColor(R.color.accent_pulse), dp(14))
            } else {
                outlinedRect(getColor(R.color.surface_elevated), dp(14))
            }
            addView(
                ImageView(context).apply {
                    setImageResource(iconRes)
                    ImageViewCompat.setImageTintList(
                        this,
                        tintList(if (filled) getColor(R.color.accent_on_pill) else Color.WHITE)
                    )
                },
                LinearLayout.LayoutParams(dp(19), dp(19))
            )
            addView(
                TextView(context).apply {
                    text = label
                    textSize = 15f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(if (filled) getColor(R.color.accent_on_pill) else Color.WHITE)
                    setPadding(dp(9), 0, 0, 0)
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            setOnClickListener { onClick() }
        }

    // ---------------------------------------------------------------- sort bar

    private fun buildSortBar(): View {
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(6))
        }
        val chip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = solidRect(getColor(R.color.surface_pill), dp(20))
            setPadding(dp(16), dp(9), dp(12), dp(9))
            isClickable = true
            isFocusable = true
            setOnClickListener { showSortDialog() }
        }
        tvSortLabel = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
        }
        chip.addView(tvSortLabel)
        chip.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_chevron_down)
                ImageViewCompat.setImageTintList(this, tintList(Color.WHITE))
            },
            LinearLayout.LayoutParams(dp(17), dp(17)).apply { marginStart = dp(6) }
        )
        row.addView(chip)
        row.addView(
            View(this),
            LinearLayout.LayoutParams(0, 1, 1f)
        )
        row.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_search)
                ImageViewCompat.setImageTintList(this, tintList(Color.WHITE))
                setPadding(dp(11), dp(11), dp(11), dp(11))
                isClickable = true
                background = themeDrawable(android.R.attr.selectableItemBackgroundBorderless)
                setOnClickListener { toggleSearch() }
            }
        )
        wrap.addView(row)

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = solidRect(getColor(R.color.surface_elevated), dp(14))
            setPadding(dp(14), dp(4), dp(14), dp(4))
            visibility = View.GONE
        }
        searchBox = box
        box.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_search)
                ImageViewCompat.setImageTintList(
                    this, tintList(getColor(R.color.text_muted))
                )
            },
            LinearLayout.LayoutParams(dp(18), dp(18))
        )
        val editor = EditText(this).apply {
            hint = "Filter downloaded songs"
            setTextColor(Color.WHITE)
            textSize = 15f
            background = null
            isSingleLine = true
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString().orEmpty().trim()
                    render(DownloadEngine.tasks.value)
                }
            })
        }
        etSearch = editor
        box.addView(
            editor,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
            }
        )
        wrap.addView(
            searchBox,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(20); marginEnd = dp(20); bottomMargin = dp(6)
            }
        )
        return wrap
    }

    private fun toggleSearch() {
        val box = searchBox ?: return
        val editor = etSearch ?: return
        if (box.visibility == View.VISIBLE) {
            editor.setText("")
            query = ""
            box.visibility = View.GONE
        } else {
            box.visibility = View.VISIBLE
            editor.requestFocus()
        }
        render(DownloadEngine.tasks.value)
    }

    private fun showSortDialog() {
        AppDialogs.showChoice(
            activity = this,
            title = "Sort downloads",
            subtitle = "Applies to saved downloads",
            headerIconRes = R.drawable.ic_sort_arrow,
            choices = listOf(
                AppDialogs.Choice("date", "Date added", null, R.drawable.ic_history),
                AppDialogs.Choice("title", "Title", null, R.drawable.ic_music_note),
                AppDialogs.Choice("artist", "Artist", null, R.drawable.ic_account),
                AppDialogs.Choice("size", "Size", null, R.drawable.ic_cached),
                AppDialogs.Choice("duration", "Duration", null, R.drawable.ic_timer)
            ),
            selectedId = sortKey.name.lowercase(),
            orderDesc = sortDescending,
            orderLabels = "A → Z" to "Z → A",
            onSelected = { choice ->
                sortKey = runCatching { SortKey.valueOf(choice.id.uppercase()) }.getOrDefault(SortKey.DATE)
                render(DownloadEngine.tasks.value)
            },
            onOrderSelected = { descending ->
                sortDescending = descending
                render(DownloadEngine.tasks.value)
            }
        )
    }

    // ---------------------------------------------------------------- shapes

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun solidRect(color: Int, radius: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = radius.toFloat()
    }

    /**
     * Built through the gradient constructor rather than setColor(IntArray): that setter is one of three
     * overloads and Kotlin will not always choose the array one, while the constructor is unambiguous.
     */
    private fun gradientRect(colors: IntArray, radius: Int): GradientDrawable =
        GradientDrawable(GradientDrawable.Orientation.TL_BR, colors).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius.toFloat()
        }

    private fun outlinedRect(color: Int, radius: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = radius.toFloat()
        setStroke(1, 0x33FFFFFF)
    }

    // ---------------------------------------------------------------- rows

    /**
     * One row: either a section label or one download.
     *
     * The skeleton is fixed rather than state-dependent — art, identity, numbers, bar, percentage, action —
     * because a row that grows and shrinks as a task moves between queued, running and saved makes the list
     * jump under the thumb exactly when the user is watching it most. `bindNumbers` exists so a progress
     * tick can repaint only the parts that actually changed.
     */
    private inner class RowHolder(private val shell: LinearLayout) : RecyclerView.ViewHolder(shell) {

        private val art = shell.findViewWithTag<ImageView>("art")
        private val tick = shell.findViewWithTag<ImageView>("tick")
        private val title = shell.findViewWithTag<TextView>("title")
        private val sub = shell.findViewWithTag<TextView>("sub")
        private val numbers = shell.findViewWithTag<TextView>("numbers")
        private val percent = shell.findViewWithTag<TextView>("percent")
        private val fill = shell.findViewWithTag<View>("fill")
        private val track = shell.findViewWithTag<LinearLayout>("track")
        private val tail = shell.findViewWithTag<LinearLayout>("tail")
        private var artLoaded: String? = null
        private var boundId: String? = null

        fun bindLabel(text: String) {
            art.visibility = View.GONE
            tick.visibility = View.GONE
            tail.visibility = View.GONE
            percent.visibility = View.GONE
            numbers.visibility = View.GONE
            track.visibility = View.GONE
            sub.visibility = View.GONE
            shell.isClickable = false
            shell.setOnClickListener(null)
            shell.background = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            shell.setPadding(dp(24), dp(20), dp(24), dp(4))
            (shell.layoutParams as? ViewGroup.MarginLayoutParams)?.let { params ->
                params.marginStart = 0; params.marginEnd = 0
                shell.layoutParams = params
            }
            title.visibility = View.VISIBLE
            title.text = text
            title.setTextColor(getColor(R.color.text_muted))
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            title.setTypeface(title.typeface, android.graphics.Typeface.BOLD)
            title.letterSpacing = 0.10f
        }

        fun bindSaved(task: DownloadTask, selectable: Boolean, checked: Boolean) {
            showContent()
            identity(task)
            numbers.visibility = View.GONE
            track.visibility = View.GONE
            val length = if (task.durationSec > 0L) "  ·  ${DownloadFormat.clock(task.durationSec)}" else ""
            sub.text = (task.artist.ifBlank { "Unknown artist" }) + length
            sub.startMarqueeOnOverflow()
            percent.visibility = View.GONE
            tick.visibility = if (selectable) View.VISIBLE else View.GONE
            val chosen = checked
            tick.setImageResource(if (chosen) R.drawable.ic_check_circle else R.drawable.ic_circle)
            ImageViewCompat.setImageTintList(
                tick, tintList(if (chosen) getColor(R.color.accent_pulse) else 0x80FFFFFF.toInt())
            )
            tail.removeAllViews()
            tail.visibility = if (selectable) View.GONE else View.VISIBLE
            if (!selectable) {
                tail.addView(
                    ImageView(this@DownloadsActivity).apply {
                        setImageResource(R.drawable.ic_more)
                        contentDescription = "More"
                        ImageViewCompat.setImageTintList(
                            this, tintList(getColor(R.color.text_secondary))
                        )
                        setPadding(dp(9), dp(9), dp(9), dp(9))
                        isClickable = true
                        background = themeDrawable(android.R.attr.selectableItemBackgroundBorderless)
                        setOnClickListener { anchor -> showRowMenu(anchor, task) }
                    },
                    LinearLayout.LayoutParams(dp(36), dp(36))
                )
            }
            shell.isClickable = true
            shell.setOnClickListener {
                if (!selectMode) {
                    playAt(savedTasks.indexOfFirst { it.videoId == task.videoId })
                    return@setOnClickListener
                }
                if (!selected.add(task.videoId)) selected.remove(task.videoId)
                render(DownloadEngine.tasks.value)
            }
        }

        fun bindActive(task: DownloadTask) {
            showContent()
            identity(task)
            numbers.visibility = View.VISIBLE
            track.visibility = View.VISIBLE
            percent.visibility = View.VISIBLE
            tick.visibility = View.GONE
            tail.visibility = View.VISIBLE
            tail.removeAllViews()
            tail.addView(
                TextView(this@DownloadsActivity).apply {
                    text = when (task.state) {
                        DownloadState.RUNNING -> "Pause"
                        // A queued row pauses rather than cancels. Tapping this pill has never meant
                        // "throw the download away" anywhere else in the app, and the row already carries a
                        // cross for exactly that.
                        DownloadState.QUEUED -> "Pause"
                        DownloadState.PAUSED -> "Resume"
                        DownloadState.FAILED -> "Retry"
                        DownloadState.DONE -> "Saved"
                    }
                    textSize = 12f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(getColor(R.color.text_primary))
                    gravity = Gravity.CENTER
                    background = solidRect(getColor(R.color.surface_pill), dp(16))
                    setPadding(dp(13), dp(7), dp(13), dp(7))
                    isClickable = true
                    setOnClickListener {
                        when (task.state) {
                            DownloadState.RUNNING, DownloadState.QUEUED -> DownloadEngine.pause(task.videoId)
                            DownloadState.PAUSED -> DownloadEngine.resume(task.videoId)
                            DownloadState.FAILED -> DownloadEngine.retry(task.videoId)
                            DownloadState.DONE -> Unit
                        }
                    }
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            // A separate remove control, because "stop it for now" and "delete it" are different intentions
            // and one button cannot serve both without the user guessing which one a tap means.
            tail.addView(
                ImageView(this@DownloadsActivity).apply {
                    setImageResource(R.drawable.ic_close)
                    contentDescription = "Cancel download"
                    ImageViewCompat.setImageTintList(this, tintList(getColor(R.color.text_secondary)))
                    setPadding(dp(9), dp(9), dp(9), dp(9))
                    isClickable = true
                    background = themeDrawable(android.R.attr.selectableItemBackgroundBorderless)
                    setOnClickListener { confirmRemoveActive(task) }
                },
                LinearLayout.LayoutParams(dp(34), dp(34))
            )
            shell.isClickable = false
            shell.setOnClickListener(null)
            bindNumbers(task)
        }

        /** Numbers only: the path a progress tick takes, so artwork and buttons stay untouched. */
        fun bindNumbers(task: DownloadTask) {
            percent.text = when {
                task.state == DownloadState.FAILED -> "failed"
                task.isFinished -> "saved"
                task.totalBytes > 0L -> "${task.percent}%"
                task.state == DownloadState.RUNNING -> "…"
                else -> "—"
            }
            numbers.text = DownloadFormat.detailLine(task)
            (fill.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
                params.weight = if (task.isFinished) 1f else task.fraction
                fill.layoutParams = params
            }
            val accent = when (task.state) {
                DownloadState.FAILED -> 0xFFFF6B6B.toInt()
                DownloadState.PAUSED -> getColor(R.color.text_muted)
                DownloadState.DONE -> 0xFF7BE0A0.toInt()
                else -> Color.WHITE
            }
            fill.background = solidRect(accent, dp(3))
            track.alpha = if (task.state == DownloadState.RUNNING) 1f else 0.6f
        }

        private fun showContent() {
            (shell.layoutParams as? ViewGroup.MarginLayoutParams)?.let { params ->
                params.marginStart = dp(20); params.marginEnd = dp(20)
                params.topMargin = dp(5); params.bottomMargin = dp(5)
                shell.layoutParams = params
            }
            shell.background = rowCard()
            shell.setPadding(dp(12), dp(9), dp(10), dp(9))
            art.visibility = View.VISIBLE
            title.visibility = View.VISIBLE
            sub.visibility = View.VISIBLE
            title.setTextColor(Color.WHITE)
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            title.setTypeface(title.typeface, android.graphics.Typeface.BOLD)
            title.letterSpacing = 0f
        }

        private fun identity(task: DownloadTask) {
            title.text = task.title.ifBlank { task.videoId }
            title.startMarqueeOnOverflow()
            sub.text = task.artist.ifBlank { "Unknown artist" }
            sub.startMarqueeOnOverflow()
            val source = task.artUrl ?: "https://i.ytimg.com/vi/${task.videoId}/hqdefault.jpg"
            if (boundId != task.videoId || artLoaded != source) {
                boundId = task.videoId
                artLoaded = source
                art.load(source) {
                    placeholder(R.drawable.bg_player_tile)
                    error(R.drawable.bg_player_tile)
                    crossfade(false)
                    size(120)
                    transformations(RoundedCornersTransformation(dp(12).toFloat()))
                }
            }
        }
    }

    private fun rowCard(): GradientDrawable = solidRect(0xFF171717.toInt(), dp(18))

    private fun buildRow(parent: ViewGroup): LinearLayout {
        val context = parent.context
        val shell = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(9), dp(10), dp(9))
            background = rowCard()
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).also { params ->
                params.marginStart = dp(20); params.marginEnd = dp(20)
                params.topMargin = dp(5); params.bottomMargin = dp(5)
            }
        }
        shell.addView(
            ImageView(context).apply {
                tag = "art"
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = solidRect(0x14FFFFFF, dp(12))
            },
            LinearLayout.LayoutParams(dp(50), dp(50))
        )
        shell.addView(
            ImageView(context).apply {
                tag = "tick"
                setImageResource(R.drawable.ic_circle)
                visibility = View.GONE
                setPadding(dp(5), dp(5), dp(5), dp(5))
            },
            LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginStart = dp(8) }
        )
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(12); marginEnd = dp(8)
            }
        }
        column.addView(TextView(context).apply {
            tag = "title"
            setTextColor(Color.WHITE)
            textSize = 15.5f
            isSingleLine = true
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        column.addView(TextView(context).apply {
            tag = "sub"
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            textSize = 13f
            isSingleLine = true
            setPadding(0, dp(2), 0, 0)
        })
        column.addView(TextView(context).apply {
            tag = "numbers"
            setTextColor(ContextCompat.getColor(context, R.color.text_muted))
            textSize = 12f
            isSingleLine = true
            setPadding(0, dp(5), 0, 0)
            visibility = View.GONE
        })
        val track = LinearLayout(context).apply {
            tag = "track"
            orientation = LinearLayout.HORIZONTAL
            weightSum = 1f
            background = solidRect(0x1FFFFFFF, dp(3))
            visibility = View.GONE
        }
        track.addView(
            View(context).apply {
                tag = "fill"
                background = solidRect(Color.WHITE, dp(3))
            },
            LinearLayout.LayoutParams(0, dp(5), 0f)
        )
        track.addView(
            View(context),
            LinearLayout.LayoutParams(0, dp(5), 1f)
        )
        column.addView(
            track,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(5)).apply {
                topMargin = dp(8)
            }
        )
        shell.addView(column)
        shell.addView(
            TextView(context).apply {
                tag = "percent"
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                textSize = 12f
                gravity = Gravity.END
                visibility = View.GONE
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(4) }
        )
        shell.addView(
            LinearLayout(context).apply {
                tag = "tail"
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.END
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        return shell
    }

    // ---------------------------------------------------------------- list

    private sealed class Entry {
        object Header : Entry()
        object SortBar : Entry()
        data class Label(val text: String) : Entry()
        data class Active(val task: DownloadTask) : Entry()
        // checked/selectable are part of the content so a selection change is a real diff, not a row that
        // DiffUtil decides is unchanged and therefore never redraws.
        data class Saved(val task: DownloadTask, val selectable: Boolean, val checked: Boolean) : Entry()
    }

    private inner class DownloadsAdapter : ListAdapter<Entry, RecyclerView.ViewHolder>(ROWS) {

        override fun getItemViewType(position: Int): Int = when (getItem(position)) {
            is Entry.Header -> TYPE_HEADER
            is Entry.SortBar -> TYPE_SORT
            is Entry.Label -> TYPE_LABEL
            is Entry.Active -> TYPE_ACTIVE
            is Entry.Saved -> TYPE_SAVED
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            when (viewType) {
                TYPE_HEADER -> FixedHolder(buildHeaderView())
                TYPE_SORT -> FixedHolder(buildSortBar())
                else -> RowHolder(buildRow(parent))
            }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            bind(holder, position, emptyList())
        }

        override fun onBindViewHolder(
            holder: RecyclerView.ViewHolder,
            position: Int,
            payloads: MutableList<Any>
        ) = bind(holder, position, payloads)

        private fun bind(holder: RecyclerView.ViewHolder, position: Int, payloads: List<Any>) {
            when (val entry = getItem(position)) {
                is Entry.Active -> {
                    val row = holder as RowHolder
                    if (payloads.contains(PAYLOAD_PROGRESS)) row.bindNumbers(entry.task)
                    else row.bindActive(entry.task)
                }
                is Entry.Saved -> (holder as RowHolder).bindSaved(entry.task, entry.selectable, entry.checked)
                is Entry.Label -> (holder as RowHolder).bindLabel(entry.text)
                else -> Unit
            }
        }
    }

    /** The header and the sort bar are single instances owned by the activity, so they never recycle. */
    private class FixedHolder(view: View) : RecyclerView.ViewHolder(view)

    private companion object {
        /**
         * Row identity. Lives in the companion because the DiffUtil callback is a static object and cannot
         * reach an instance-scoped extension.
         */
        fun keyOf(entry: Entry): String = when (entry) {
            is Entry.Header -> "header"
            is Entry.SortBar -> "sortbar"
            is Entry.Label -> "label:${entry.text}"
            is Entry.Active -> "active:${entry.task.videoId}"
            is Entry.Saved -> "saved:${entry.task.videoId}"
        }

        const val TYPE_HEADER = 0
        const val TYPE_SORT = 1
        const val TYPE_LABEL = 2
        const val TYPE_ACTIVE = 3
        const val TYPE_SAVED = 4
        const val PAYLOAD_PROGRESS = "progress"

        val ROWS = object : DiffUtil.ItemCallback<Entry>() {
            override fun areItemsTheSame(oldItem: Entry, newItem: Entry) = keyOf(oldItem) == keyOf(newItem)

            // Data-class equality, so entering select mode or ticking a checkbox rebinds the row instead of
            // leaving a stale circle on screen.
            override fun areContentsTheSame(oldItem: Entry, newItem: Entry) = oldItem == newItem

            override fun getChangePayload(oldItem: Entry, newItem: Entry): Any? {
                val a = oldItem as? Entry.Active ?: return null
                val b = newItem as? Entry.Active ?: return null
                val identityChanged = a.task.title != b.task.title || a.task.artist != b.task.artist ||
                    a.task.artUrl != b.task.artUrl || a.task.state != b.task.state
                return if (identityChanged) null else PAYLOAD_PROGRESS
            }
        }
    }
}
