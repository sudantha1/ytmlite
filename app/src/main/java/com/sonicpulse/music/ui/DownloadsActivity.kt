package com.sonicpulse.music.ui

import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.load
import coil.transform.RoundedCornersTransformation
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.sonicpulse.music.R
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.download.DownloadFormatters
import com.sonicpulse.music.download.DownloadStatus
import com.sonicpulse.music.download.DownloadTaskUi
import com.sonicpulse.music.download.SongDownloadManager
import com.sonicpulse.music.player.PlaybackService
import kotlinx.coroutines.launch

class DownloadsActivity : AppCompatActivity() {

    private enum class SortOption(val label: String) {
        DATE_ADDED("Date added"),
        TITLE("Title"),
        ARTIST("Artist"),
        SIZE("File size"),
    }

    private lateinit var tvSummary: TextView
    private lateinit var llPlayControls: View
    private lateinit var btnShuffle: View
    private lateinit var btnPlayAll: View
    private lateinit var llActiveSection: View
    private lateinit var tvActiveHeader: TextView
    private lateinit var btnActivePauseResumeAll: TextView
    private lateinit var rvActive: RecyclerView
    private lateinit var llCompletedToolbar: View
    private lateinit var btnSort: View
    private lateinit var tvSortLabel: TextView
    private lateinit var ivSortDir: ImageView
    private lateinit var btnSearchToggle: ImageButton
    private lateinit var llSearchBar: View
    private lateinit var etSearch: EditText
    private lateinit var btnSearchClose: ImageButton
    private lateinit var rvCompleted: RecyclerView
    private lateinit var llEmpty: View
    private lateinit var tvEmptyTitle: TextView
    private lateinit var tvEmptyHint: TextView

    private lateinit var activeAdapter: ActiveDownloadAdapter
    private lateinit var completedAdapter: CompletedDownloadAdapter

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null

    private var latestTasks: List<DownloadTaskUi> = emptyList()
    private var currentCompleted: List<DownloadTaskUi> = emptyList()
    private var sortOption = SortOption.DATE_ADDED
    private var sortDescending = true
    private var searchQuery = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        com.sonicpulse.music.ui.motion.Motion.applyMode(this)
        super.onCreate(savedInstanceState)
        SongDownloadManager.init(applicationContext)
        setContentView(R.layout.activity_downloads)

        val root = findViewById<View>(R.id.downloadsRoot)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(sys.left, sys.top, sys.right, maxOf(sys.bottom, ime.bottom))
            insets
        }

        bindViews()
        setupAdapters()
        setupListeners()
        observeDownloads()
    }

    override fun onStart() {
        super.onStart()
        connectController()
    }

    override fun onStop() {
        disconnectController()
        super.onStop()
    }

    private fun bindViews() {
        tvSummary = findViewById(R.id.tvDownloadsSummary)
        llPlayControls = findViewById(R.id.llDownloadPlayControls)
        btnShuffle = findViewById(R.id.btnDownloadsShuffle)
        btnPlayAll = findViewById(R.id.btnDownloadsPlayAll)
        llActiveSection = findViewById(R.id.llActiveSection)
        tvActiveHeader = findViewById(R.id.tvActiveHeader)
        btnActivePauseResumeAll = findViewById(R.id.btnActivePauseResumeAll)
        rvActive = findViewById(R.id.rvActiveDownloads)
        llCompletedToolbar = findViewById(R.id.llCompletedToolbar)
        btnSort = findViewById(R.id.btnDownloadsSort)
        tvSortLabel = findViewById(R.id.tvDownloadsSortLabel)
        ivSortDir = findViewById(R.id.ivDownloadsSortDir)
        btnSearchToggle = findViewById(R.id.btnDownloadsSearchToggle)
        llSearchBar = findViewById(R.id.llDownloadsSearchBar)
        etSearch = findViewById(R.id.etDownloadsSearch)
        btnSearchClose = findViewById(R.id.btnDownloadsSearchClose)
        rvCompleted = findViewById(R.id.rvCompletedDownloads)
        llEmpty = findViewById(R.id.llDownloadsEmpty)
        tvEmptyTitle = findViewById(R.id.tvDownloadsEmptyTitle)
        tvEmptyHint = findViewById(R.id.tvDownloadsEmptyHint)
    }

    private fun setupAdapters() {
        activeAdapter = ActiveDownloadAdapter(
            onToggleClick = { task ->
                when (task.status) {
                    DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED ->
                        SongDownloadManager.pause(task.videoId)
                    DownloadStatus.PAUSED ->
                        SongDownloadManager.resume(task.videoId)
                    DownloadStatus.FAILED ->
                        SongDownloadManager.retry(task.videoId)
                    else -> Unit
                }
            },
            onCancelClick = { task ->
                SongDownloadManager.cancel(task.videoId)
            }
        )
        rvActive.layoutManager = LinearLayoutManager(this)
        rvActive.adapter = activeAdapter
        rvActive.itemAnimator = null

        completedAdapter = CompletedDownloadAdapter(
            onSongClick = { tasks, index ->
                val songs = tasks.map { it.record.toSongItem() }
                playDownloadedQueue(songs, index)
            },
            onMoreClick = { anchor, task ->
                showCompletedRowMenu(anchor, task)
            }
        )
        rvCompleted.layoutManager = LinearLayoutManager(this)
        rvCompleted.adapter = completedAdapter
    }

    private fun setupListeners() {
        findViewById<View>(R.id.btnDownloadsBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnDownloadsMore).setOnClickListener { anchor ->
            showTopOverflowMenu(anchor)
        }

        btnPlayAll.setOnClickListener {
            val songs = currentCompleted.map { it.record.toSongItem() }
            if (songs.isEmpty()) {
                Toast.makeText(this, "No downloaded songs yet", Toast.LENGTH_SHORT).show()
            } else {
                playDownloadedQueue(songs, 0)
            }
        }

        btnShuffle.setOnClickListener {
            val songs = currentCompleted.map { it.record.toSongItem() }.shuffled()
            if (songs.isEmpty()) {
                Toast.makeText(this, "No downloaded songs yet", Toast.LENGTH_SHORT).show()
            } else {
                playDownloadedQueue(songs, 0)
            }
        }

        btnActivePauseResumeAll.setOnClickListener {
            val hasRunnable = latestTasks.any { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.QUEUED }
            if (hasRunnable) {
                SongDownloadManager.pauseAll()
            } else {
                SongDownloadManager.resumeAll()
            }
        }

        btnSort.setOnClickListener {
            showSortDialog()
        }

        btnSearchToggle.setOnClickListener {
            if (llSearchBar.visibility == View.VISIBLE) {
                closeSearch()
            } else {
                llSearchBar.visibility = View.VISIBLE
                findViewById<View>(R.id.llDownloadsHero)?.visibility = View.GONE
                etSearch.requestFocus()
                val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(etSearch, InputMethodManager.SHOW_IMPLICIT)
            }
        }

        btnSearchClose.setOnClickListener { closeSearch() }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString().orEmpty().trim()
                renderTasks(latestTasks)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
    }

    private fun observeDownloads() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                SongDownloadManager.tasks.collect { tasks ->
                    latestTasks = tasks
                    renderTasks(tasks)
                }
            }
        }
    }

    private fun renderTasks(allTasks: List<DownloadTaskUi>) {
        val pending = allTasks.filter { it.status.isPending }
        val completedAll = allTasks.filter { it.status == DownloadStatus.COMPLETED }

        // Hero summary
        val totalDurationSec = completedAll.sumOf { it.record.durationSec.coerceAtLeast(0L) }
        val totalSizeBytes = completedAll.sumOf {
            it.record.totalBytes.takeIf { b -> b > 0L } ?: it.record.downloadedBytes
        }
        val songCountLabel = if (completedAll.size == 1) "1 song" else "${completedAll.size} songs"
        val summaryParts = buildList {
            add(songCountLabel)
            DownloadFormatters.formatTotalDuration(totalDurationSec).takeIf { it.isNotEmpty() }?.let(::add)
            if (totalSizeBytes > 0L) add(DownloadFormatters.formatBytes(totalSizeBytes))
        }
        tvSummary.text = summaryParts.joinToString(" • ")

        // Active & pending tasks section
        if (pending.isNotEmpty()) {
            llActiveSection.visibility = View.VISIBLE
            tvActiveHeader.text = "Active & pending (${pending.size})"
            val hasRunnable = pending.any { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.QUEUED }
            btnActivePauseResumeAll.text = if (hasRunnable) "Pause all" else "Resume all"
            activeAdapter.submitList(pending)
        } else {
            llActiveSection.visibility = View.GONE
            activeAdapter.submitList(emptyList())
        }

        // Completed downloads filtering & sorting
        val q = searchQuery.lowercase()
        val filtered = completedAll.filter {
            q.isEmpty() ||
                it.record.title.lowercase().contains(q) ||
                it.record.artist.lowercase().contains(q)
        }
        val sorted = when (sortOption) {
            SortOption.DATE_ADDED -> if (sortDescending) {
                filtered.sortedByDescending { it.record.completedAt }
            } else {
                filtered.sortedBy { it.record.completedAt }
            }
            SortOption.TITLE -> if (sortDescending) {
                filtered.sortedByDescending { it.record.title.lowercase() }
            } else {
                filtered.sortedBy { it.record.title.lowercase() }
            }
            SortOption.ARTIST -> if (sortDescending) {
                filtered.sortedByDescending { it.record.artist.lowercase() }
            } else {
                filtered.sortedBy { it.record.artist.lowercase() }
            }
            SortOption.SIZE -> if (sortDescending) {
                filtered.sortedByDescending { it.record.totalBytes }
            } else {
                filtered.sortedBy { it.record.totalBytes }
            }
        }
        currentCompleted = sorted
        completedAdapter.submitList(sorted)

        tvSortLabel.text = sortOption.label
        ivSortDir.rotation = if (sortDescending) 0f else 180f

        llPlayControls.alpha = if (completedAll.isEmpty()) 0.45f else 1f
        llCompletedToolbar.visibility = if (completedAll.isEmpty()) View.GONE else View.VISIBLE

        if (sorted.isEmpty() && pending.isEmpty()) {
            llEmpty.visibility = View.VISIBLE
            tvEmptyTitle.text = if (searchQuery.isNotEmpty()) "No matching downloads" else "No downloaded songs yet"
            tvEmptyHint.text = if (searchQuery.isNotEmpty()) {
                "Try a different song or artist name."
            } else {
                "Tap the 3-dot menu on the player and select Download to save songs offline with cover art."
            }
        } else {
            llEmpty.visibility = View.GONE
        }
    }

    private fun showTopOverflowMenu(anchor: View) {
        val actions = mutableListOf<RowAction>()
        val primaryTint = ContextCompat.getColor(this, R.color.text_primary)
        val amberTint = Color.parseColor("#FFB74D")
        val dangerTint = ContextCompat.getColor(this, R.color.sound_accent)

        if (latestTasks.any { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.QUEUED }) {
            actions.add(RowAction("Pause all", R.drawable.ic_pause, amberTint) {
                SongDownloadManager.pauseAll()
            })
        }
        if (latestTasks.any { it.status == DownloadStatus.PAUSED || it.status == DownloadStatus.FAILED }) {
            actions.add(RowAction("Resume all", R.drawable.ic_play, amberTint) {
                SongDownloadManager.resumeAll()
            })
        }
        if (latestTasks.any { it.status.isPending }) {
            actions.add(RowAction("Cancel pending", R.drawable.ic_close, dangerTint) {
                SongDownloadManager.cancelAllActive()
            })
        }
        if (latestTasks.any { it.status == DownloadStatus.COMPLETED }) {
            actions.add(RowAction("Delete all downloads", R.drawable.ic_delete, dangerTint) {
                MaterialAlertDialogBuilder(this)
                    .setTitle("Delete all downloads?")
                    .setMessage("This removes all downloaded songs from this device.")
                    .setPositiveButton("Delete all") { _, _ ->
                        SongDownloadManager.deleteAllDownloads()
                        Toast.makeText(this, "Deleted all downloads", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            })
        }
        if (actions.isEmpty()) {
            actions.add(RowAction("Sort order", R.drawable.ic_sort_arrow, primaryTint) {
                showSortDialog()
            })
        }
        RowMenu.show(this, anchor, actions)
    }

    private fun showCompletedRowMenu(anchor: View, task: DownloadTaskUi) {
        val primaryTint = ContextCompat.getColor(this, R.color.text_primary)
        val dangerTint = ContextCompat.getColor(this, R.color.sound_accent)
        RowMenu.show(
            this,
            anchor,
            listOf(
                RowAction("Play now", R.drawable.ic_play, primaryTint) {
                    val idx = currentCompleted.indexOfFirst { it.videoId == task.videoId }.coerceAtLeast(0)
                    playDownloadedQueue(currentCompleted.map { it.record.toSongItem() }, idx)
                },
                RowAction("Play next", R.drawable.ic_queue, primaryTint) {
                    enqueueNextInPlayer(task.record.toSongItem())
                },
                RowAction("Delete download", R.drawable.ic_delete, dangerTint) {
                    MaterialAlertDialogBuilder(this)
                        .setTitle("Remove download?")
                        .setMessage("Delete \"${task.record.title}\" from device storage?")
                        .setPositiveButton("Delete") { _, _ ->
                            SongDownloadManager.deleteDownloaded(task.videoId)
                            Toast.makeText(this, "Removed \"${task.record.title}\"", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            )
        )
    }

    private fun showSortDialog() {
        val choices = SortOption.entries.map { opt ->
            AppDialogs.Choice(
                id = opt.name,
                label = opt.label,
                desc = when (opt) {
                    SortOption.DATE_ADDED -> "Most recently downloaded songs"
                    SortOption.TITLE -> "Alphabetical by song title"
                    SortOption.ARTIST -> "Grouped by artist name"
                    SortOption.SIZE -> "Largest or smallest audio files"
                },
                iconRes = R.drawable.ic_sort_arrow,
            )
        }
        val orderLabels = when (sortOption) {
            SortOption.TITLE, SortOption.ARTIST -> "Z → A" to "A → Z"
            SortOption.DATE_ADDED -> "Newest first" to "Oldest first"
            SortOption.SIZE -> "Largest first" to "Smallest first"
        }
        AppDialogs.showChoice(
            activity = this,
            title = "Sort downloads",
            subtitle = "Order your offline songs",
            headerIconRes = R.drawable.ic_sort_arrow,
            choices = choices,
            selectedId = sortOption.name,
            orderDesc = sortDescending,
            orderLabels = orderLabels,
            onSelected = { choice ->
                sortOption = SortOption.entries.firstOrNull { it.name == choice.id } ?: SortOption.DATE_ADDED
                renderTasks(latestTasks)
            },
            onOrderSelected = { desc ->
                sortDescending = desc
                renderTasks(latestTasks)
            }
        )
    }

    private fun closeSearch() {
        llSearchBar.visibility = View.GONE
        findViewById<View>(R.id.llDownloadsHero)?.visibility = View.VISIBLE
        etSearch.setText("")
        searchQuery = ""
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(etSearch.windowToken, 0)
        renderTasks(latestTasks)
    }

    // ---- MediaController & Offline Playback ----

    private fun connectController() {
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        controllerFuture = future
        future.addListener({
            mediaController = runCatching { future.get() }.getOrNull()
        }, MoreExecutors.directExecutor())
    }

    private fun disconnectController() {
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        mediaController = null
    }

    @OptIn(UnstableApi::class)
    private fun playDownloadedQueue(songs: List<SongItem>, startIndex: Int) {
        val controller = mediaController ?: run {
            Toast.makeText(this, "Player starting, tap again…", Toast.LENGTH_SHORT).show()
            connectController()
            return
        }
        if (songs.isEmpty()) return
        val index = startIndex.coerceIn(songs.indices)
        val mediaItems = songs.map(::toMediaItem)
        controller.sendCustomCommand(PlaybackService.CMD_RESET_RADIO_STATE, Bundle.EMPTY)
        controller.setMediaItems(mediaItems, index, 0L)
        controller.prepare()
        controller.play()
        startActivity(Intent(this, NowPlayingActivity::class.java))
    }

    private fun enqueueNextInPlayer(song: SongItem) {
        val controller = mediaController ?: run {
            Toast.makeText(this, "Player starting…", Toast.LENGTH_SHORT).show()
            return
        }
        val item = toMediaItem(song)
        if (controller.mediaItemCount == 0) {
            controller.setMediaItem(item)
            controller.prepare()
            controller.play()
        } else {
            val nextIdx = (controller.currentMediaItemIndex + 1).coerceAtMost(controller.mediaItemCount)
            controller.addMediaItem(nextIdx, item)
        }
        Toast.makeText(this, "Added \"${song.title}\" to play next", Toast.LENGTH_SHORT).show()
    }

    private fun toMediaItem(song: SongItem): MediaItem {
        val extras = Bundle().apply {
            putLong("durationSec", song.durationSec)
        }
        val metadata = MediaMetadata.Builder()
            .setTitle(song.title)
            .setArtist(song.artist)
            .setExtras(extras)
            .apply {
                song.thumbnailUrl?.let { setArtworkUri(Uri.parse(it)) }
            }
            .build()
        return MediaItem.Builder()
            .setMediaId(song.url)
            .setUri(song.url)
            .setMediaMetadata(metadata)
            .build()
    }

    // ---- RecyclerView Adapters ----

    private class ActiveDownloadAdapter(
        private val onToggleClick: (DownloadTaskUi) -> Unit,
        private val onCancelClick: (DownloadTaskUi) -> Unit,
    ) : ListAdapter<DownloadTaskUi, ActiveDownloadAdapter.VH>(TASK_DIFF) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_download_active, parent, false)
            return VH(v, onToggleClick, onCancelClick)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            holder.bind(getItem(position))
        }

        class VH(
            itemView: View,
            private val onToggleClick: (DownloadTaskUi) -> Unit,
            private val onCancelClick: (DownloadTaskUi) -> Unit,
        ) : RecyclerView.ViewHolder(itemView) {
            private val ivArt: ImageView = itemView.findViewById(R.id.ivTaskArt)
            private val tvTitle: TextView = itemView.findViewById(R.id.tvTaskTitle)
            private val tvBadge: TextView = itemView.findViewById(R.id.tvTaskBadge)
            private val tvArtist: TextView = itemView.findViewById(R.id.tvTaskArtist)
            private val btnToggle: ImageButton = itemView.findViewById(R.id.btnTaskToggle)
            private val btnCancel: ImageButton = itemView.findViewById(R.id.btnTaskCancel)
            private val pbProgress: ProgressBar = itemView.findViewById(R.id.pbTaskProgress)
            private val tvTelemetry: TextView = itemView.findViewById(R.id.tvTaskTelemetry)

            private var boundTask: DownloadTaskUi? = null

            init {
                btnToggle.setOnClickListener { boundTask?.let(onToggleClick) }
                btnCancel.setOnClickListener { boundTask?.let(onCancelClick) }
            }

            fun bind(task: DownloadTaskUi) {
                boundTask = task
                val rec = task.record
                tvTitle.text = rec.title
                tvArtist.text = rec.artist
                tvTelemetry.text = task.formatTelemetryLine()

                ivArt.load(rec.bestArtworkModel()) {
                    size(128, 128)
                    crossfade(false)
                    transformations(RoundedCornersTransformation(12f))
                    placeholder(R.drawable.bg_rounded)
                    error(R.drawable.bg_rounded)
                }

                when (task.status) {
                    DownloadStatus.DOWNLOADING -> {
                        tvBadge.text = if (task.progressPercent >= 0) "${task.progressPercent}%" else "Downloading"
                        tvBadge.setTextColor(Color.parseColor("#FFB74D"))
                        tvTelemetry.setTextColor(ContextCompat.getColor(itemView.context, R.color.text_secondary))
                        btnToggle.visibility = View.VISIBLE
                        btnToggle.setImageResource(R.drawable.ic_pause)
                        pbProgress.visibility = View.VISIBLE
                        pbProgress.isIndeterminate = task.progressPercent < 0
                        if (task.progressPercent >= 0) pbProgress.progress = task.progressPercent
                    }

                    DownloadStatus.TAGGING -> {
                        tvBadge.text = "Saving"
                        tvBadge.setTextColor(Color.parseColor("#81C784"))
                        tvTelemetry.setTextColor(ContextCompat.getColor(itemView.context, R.color.text_secondary))
                        btnToggle.visibility = View.INVISIBLE
                        pbProgress.visibility = View.VISIBLE
                        pbProgress.isIndeterminate = true
                    }

                    DownloadStatus.QUEUED -> {
                        tvBadge.text = "Queued"
                        tvBadge.setTextColor(ContextCompat.getColor(itemView.context, R.color.text_secondary))
                        tvTelemetry.setTextColor(ContextCompat.getColor(itemView.context, R.color.text_secondary))
                        btnToggle.visibility = View.VISIBLE
                        btnToggle.setImageResource(R.drawable.ic_pause)
                        pbProgress.visibility = View.VISIBLE
                        pbProgress.isIndeterminate = task.progressPercent <= 0
                        if (task.progressPercent > 0) pbProgress.progress = task.progressPercent
                    }

                    DownloadStatus.PAUSED -> {
                        tvBadge.text = "Paused"
                        tvBadge.setTextColor(Color.parseColor("#FFD54F"))
                        tvTelemetry.setTextColor(ContextCompat.getColor(itemView.context, R.color.text_secondary))
                        btnToggle.visibility = View.VISIBLE
                        btnToggle.setImageResource(R.drawable.ic_play)
                        pbProgress.visibility = View.VISIBLE
                        pbProgress.isIndeterminate = false
                        pbProgress.progress = task.progressPercent.coerceIn(0, 100)
                    }

                    DownloadStatus.FAILED -> {
                        tvBadge.text = "Failed"
                        tvBadge.setTextColor(ContextCompat.getColor(itemView.context, R.color.sound_accent))
                        tvTelemetry.setTextColor(ContextCompat.getColor(itemView.context, R.color.sound_accent))
                        btnToggle.visibility = View.VISIBLE
                        btnToggle.setImageResource(R.drawable.ic_cached)
                        pbProgress.visibility = View.GONE
                    }

                    DownloadStatus.COMPLETED -> Unit
                }
            }
        }
    }

    private class CompletedDownloadAdapter(
        private val onSongClick: (List<DownloadTaskUi>, Int) -> Unit,
        private val onMoreClick: (View, DownloadTaskUi) -> Unit,
    ) : ListAdapter<DownloadTaskUi, CompletedDownloadAdapter.VH>(TASK_DIFF) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_download_completed, parent, false)
            return VH(
                itemView = v,
                onRowClick = { pos ->
                    val list = currentList
                    if (pos in list.indices) onSongClick(list, pos)
                },
                onMore = { anchor, pos ->
                    currentList.getOrNull(pos)?.let { onMoreClick(anchor, it) }
                }
            )
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            holder.bind(getItem(position))
        }

        class VH(
            itemView: View,
            onRowClick: (Int) -> Unit,
            onMore: (View, Int) -> Unit,
        ) : RecyclerView.ViewHolder(itemView) {
            private val ivArt: ImageView = itemView.findViewById(R.id.ivDownArt)
            private val tvTitle: TextView = itemView.findViewById(R.id.tvDownTitle)
            private val tvSubtitle: TextView = itemView.findViewById(R.id.tvDownSubtitle)
            private val btnMore: ImageButton = itemView.findViewById(R.id.btnDownMore)

            init {
                itemView.setOnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) onRowClick(pos)
                }
                btnMore.setOnClickListener { anchor ->
                    val pos = bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) onMore(anchor, pos)
                }
            }

            fun bind(task: DownloadTaskUi) {
                val rec = task.record
                tvTitle.text = rec.title
                val meta = task.formatTelemetryLine()
                tvSubtitle.text = if (meta.isNotEmpty()) "${rec.artist} • $meta" else rec.artist

                ivArt.load(rec.bestArtworkModel()) {
                    size(144, 144)
                    crossfade(false)
                    transformations(RoundedCornersTransformation(14f))
                    placeholder(R.drawable.bg_rounded)
                    error(R.drawable.bg_rounded)
                }
            }
        }
    }

    companion object {
        private val TASK_DIFF = object : DiffUtil.ItemCallback<DownloadTaskUi>() {
            override fun areItemsTheSame(oldItem: DownloadTaskUi, newItem: DownloadTaskUi): Boolean =
                oldItem.videoId == newItem.videoId

            override fun areContentsTheSame(oldItem: DownloadTaskUi, newItem: DownloadTaskUi): Boolean =
                oldItem == newItem
        }
    }
}
