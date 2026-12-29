package com.sonicpulse.music.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSnapHelper
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.sonicpulse.music.R
import com.sonicpulse.music.data.BrowseCardItem
import com.sonicpulse.music.data.HomeChip
import com.sonicpulse.music.data.HomePrefs
import com.sonicpulse.music.data.HomeSection
import com.sonicpulse.music.data.SongItem

/** What a touch on the home feed asks the screen to do. */
interface HomeActions {
    fun play(songs: List<SongItem>, index: Int)
    fun open(card: BrowseCardItem)
    fun seeAll(section: HomeSection)
    fun menu(song: SongItem, anchor: View)
    fun cardMenu(card: BrowseCardItem, anchor: View)
}

/** Which song is playing, so its title is tinted wherever it is on the home screen. */
object HomeNowPlaying {
    var url: String? = null

    private class Tag(val url: String, val normalColor: Int)

    fun tag(view: TextView, songUrl: String) {
        view.tag = Tag(songUrl, view.currentTextColor)
        paint(view)
    }

    fun paint(view: View) {
        val tag = view.tag
        if (view is TextView && tag is Tag) {
            view.setTextColor(if (tag.url == url) view.context.color(R.color.accent_pulse) else tag.normalColor)
        }
        if (view is ViewGroup) for (i in 0 until view.childCount) paint(view.getChildAt(i))
    }
}

sealed class HomeFeedRow {
    data class SpeedDial(val items: List<Any>, val pinned: Set<String>) : HomeFeedRow()
    data class Shelf(val section: HomeSection) : HomeFeedRow()
    data object Loading : HomeFeedRow()
}

/** Metrolist's home layout: speed dial, then titled shelves (song grids, carousels, moods). */
class HomeFeedAdapter(private val actions: HomeActions) :
    ListAdapter<HomeFeedRow, RecyclerView.ViewHolder>(DIFF) {

    var pinnedIds: Set<String> = emptySet()

    fun submit(speedDial: List<Any>, sections: List<HomeSection>, showLoadingFooter: Boolean = false) {
        val rows = ArrayList<HomeFeedRow>(sections.size + 2)
        if (speedDial.isNotEmpty()) rows += HomeFeedRow.SpeedDial(speedDial, pinnedIds)
        sections.forEach { rows += HomeFeedRow.Shelf(it) }
        if (showLoadingFooter) rows += HomeFeedRow.Loading
        submitList(rows)
    }

    override fun getItemViewType(position: Int) = when (getItem(position)) {
        is HomeFeedRow.SpeedDial -> 0
        is HomeFeedRow.Shelf -> 1
        HomeFeedRow.Loading -> 2
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val context = parent.context
        return when (viewType) {
            0 -> SpeedDialHolder(context, actions)
            1 -> ShelfHolder(context, actions)
            else -> Plain(FrameLayout(context).apply {
                layoutParams = RecyclerView.LayoutParams(-1, context.dp(72))
                addView(ProgressBar(context), FrameLayout.LayoutParams(context.dp(32), context.dp(32), Gravity.CENTER))
            })
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is HomeFeedRow.SpeedDial -> (holder as SpeedDialHolder).bind(row)
            is HomeFeedRow.Shelf -> (holder as ShelfHolder).bind(row.section)
            HomeFeedRow.Loading -> Unit
        }
    }

    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) = HomeNowPlaying.paint(holder.itemView)

    private class Plain(view: View) : RecyclerView.ViewHolder(view)

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<HomeFeedRow>() {
            override fun areItemsTheSame(a: HomeFeedRow, b: HomeFeedRow) = when {
                a is HomeFeedRow.Shelf && b is HomeFeedRow.Shelf ->
                    a.section.title == b.section.title && a.section.label == b.section.label
                else -> a.javaClass == b.javaClass
            }

            override fun areContentsTheSame(a: HomeFeedRow, b: HomeFeedRow) = a == b
        }
    }
}

// ---- Shared view pieces ----

private fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

private fun Context.color(id: Int) = ContextCompat.getColor(this, id)

private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
    cornerRadius = radius.toFloat()
    setColor(color)
}

private fun View.clipRounded(radius: Int) {
    outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radius.toFloat())
        }
    }
    clipToOutline = true
}

private fun Context.artwork(url: String?, radius: Int) = ImageView(this).apply {
    scaleType = ImageView.ScaleType.CENTER_CROP
    setBackgroundColor(context.color(R.color.surface_elevated))
    clipRounded(radius)
    load(url) { crossfade(false) }
}

private fun Context.line(value: String, sizeSp: Float, colorId: Int, bold: Boolean = false, lines: Int = 1) =
    TextView(this).apply {
        text = value
        textSize = sizeSp
        maxLines = lines
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
        setTextColor(context.color(colorId))
        if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

private fun Context.icon(res: Int, tint: Int, padding: Int) = ImageView(this).apply {
    setImageResource(res)
    setColorFilter(tint)
    setPadding(padding, padding, padding, padding)
}

private fun Context.horizontalList(): RecyclerView = RecyclerView(this).apply {
    layoutParams = LinearLayout.LayoutParams(-1, -2)
    clipToPadding = false
    setPadding(context.dp(12), 0, context.dp(12), 0)
    itemAnimator = null
}

private class ViewAdapter<T>(
    private val items: List<T>,
    private val create: (Context) -> ViewGroup,
    private val bind: (ViewGroup, T, Int) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    override fun getItemCount() = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
        object : RecyclerView.ViewHolder(create(parent.context)) {}

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val view = holder.itemView as ViewGroup
        view.removeAllViews()
        bind(view, items[position], position)
    }

    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) = HomeNowPlaying.paint(holder.itemView)
}

// ---- Speed dial ----

private class SpeedDialHolder(context: Context, private val actions: HomeActions) :
    RecyclerView.ViewHolder(LinearLayout(context)) {
    private val pager = context.horizontalList()
    private val dots = LinearLayout(context).apply { gravity = Gravity.CENTER }
    private val snap = PagerSnapHelper()

    init {
        val root = itemView as LinearLayout
        root.orientation = LinearLayout.VERTICAL
        root.layoutParams = RecyclerView.LayoutParams(-1, -2)
        root.setPadding(0, context.dp(8), 0, context.dp(8))
        root.addView(context.line("Speed dial", 24f, R.color.accent_pulse, bold = true).apply {
            setPadding(context.dp(16), 0, context.dp(16), context.dp(12))
        })
        pager.setPadding(0, 0, 0, 0)
        pager.layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
        snap.attachToRecyclerView(pager)
        root.addView(pager)
        root.addView(dots, LinearLayout.LayoutParams(-1, context.dp(20)))
        pager.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(view: RecyclerView, state: Int) {
                if (state != RecyclerView.SCROLL_STATE_IDLE) return
                markDot((view.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition())
            }
        })
    }

    private fun markDot(active: Int) {
        for (i in 0 until dots.childCount) {
            val color = if (i == active) R.color.accent_pulse else R.color.surface_pill
            dots.getChildAt(i).background = rounded(itemView.context.color(color), itemView.context.dp(4))
        }
    }

    fun bind(row: HomeFeedRow.SpeedDial) {
        val context = itemView.context
        val gap = context.dp(6)
        val side = context.dp(16)
        val width = minOf(context.resources.displayMetrics.widthPixels, context.dp(480))
        val tile = (width - side * 2 - gap * 2) / 3
        // The dice takes the last slot of the first page; null stands for it.
        val cells: MutableList<Any?> = row.items.toMutableList<Any?>()
        cells.add(minOf(8, cells.size), null)
        val pages = cells.chunked(9)

        pager.layoutParams = pager.layoutParams.apply {
            height = tile * minOf(3, (cells.size + 2) / 3) + gap * 2
        }
        pager.adapter = ViewAdapter(
            pages,
            { c ->
                LinearLayout(c).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = RecyclerView.LayoutParams(c.resources.displayMetrics.widthPixels, -1)
                    setPadding(side, 0, side, 0)
                }
            }
        ) { page, items, _ ->
            items.chunked(3).forEach { triple ->
                val line = LinearLayout(context)
                triple.forEach { item ->
                    val cell = if (item == null) {
                        dice(row.items.filterIsInstance<SongItem>())
                    } else {
                        tile(item, HomePrefs.idOf(item) in row.pinned)
                    }
                    line.addView(cell, LinearLayout.LayoutParams(tile, tile).apply { marginEnd = gap })
                }
                page.addView(line, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = gap })
            }
        }

        dots.removeAllViews()
        if (pages.size > 1) pages.indices.forEach { _ ->
            dots.addView(View(context), LinearLayout.LayoutParams(context.dp(8), context.dp(8)).apply {
                marginStart = context.dp(3)
                marginEnd = context.dp(3)
            })
        }
        markDot(0)
    }

    private fun tile(item: Any, pinned: Boolean): View {
        val context = itemView.context
        val song = item as? SongItem
        val card = item as? BrowseCardItem
        return FrameLayout(context).apply {
            clipRounded(context.dp(12))
            addView(context.artwork(song?.thumbnailUrl ?: card?.thumbnailUrl, 0), -1, -1)
            addView(View(context).apply { setBackgroundResource(R.drawable.bg_speed_dial_scrim) },
                FrameLayout.LayoutParams(-1, context.dp(48), Gravity.BOTTOM))
            addView(context.line(song?.title ?: card?.title.orEmpty(), 12f, R.color.text_primary, bold = true).apply {
                setTextColor(Color.WHITE)
                setPadding(context.dp(8), 0, context.dp(8), context.dp(8))
                song?.let { HomeNowPlaying.tag(this, it.url) }
            }, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            if (pinned) addView(View(context).apply {
                background = rounded(context.color(R.color.accent_pulse), context.dp(5))
            }, FrameLayout.LayoutParams(context.dp(10), context.dp(10), Gravity.TOP or Gravity.END).apply {
                setMargins(0, context.dp(8), context.dp(8), 0)
            })
            setOnClickListener {
                if (song != null) actions.play(listOf(song), 0) else card?.let(actions::open)
            }
            setOnLongClickListener {
                if (song != null) actions.menu(song, it) else card?.let { c -> actions.cardMenu(c, it) }
                true
            }
        }
    }

    private fun dice(songs: List<SongItem>): View {
        val context = itemView.context
        return TextView(context).apply {
            text = "🎲"
            textSize = 40f
            gravity = Gravity.CENTER
            background = rounded(context.color(R.color.surface_elevated), context.dp(12))
            contentDescription = "Surprise me"
            setOnClickListener {
                isEnabled = false
                animate().rotationBy(360f).setDuration(450).withEndAction {
                    isEnabled = true
                    songs.randomOrNull()?.let { actions.play(listOf(it), 0) }
                }.start()
            }
        }
    }
}

// ---- Titled shelves ----

private class ShelfHolder(context: Context, private val actions: HomeActions) :
    RecyclerView.ViewHolder(LinearLayout(context)) {
    private val header = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(56)
        setPadding(context.dp(16), 0, context.dp(10), context.dp(4))
    }
    private val list = context.horizontalList()
    private val snap = LinearSnapHelper()
    private var bound: HomeSection? = null

    init {
        val root = itemView as LinearLayout
        root.orientation = LinearLayout.VERTICAL
        root.layoutParams = RecyclerView.LayoutParams(-1, -2)
        root.setPadding(0, context.dp(8), 0, context.dp(4))
        root.addView(header)
        root.addView(list)
    }

    fun bind(section: HomeSection) {
        if (bound == section) return
        bound = section
        bindHeader(section)
        list.onFlingListener = null
        when {
            section.moods.isNotEmpty() -> moods(section.moods)
            section.isGrid && section.songs.isNotEmpty() -> songGrid(section.songs)
            else -> carousel(section)
        }
    }

    private fun bindHeader(section: HomeSection) {
        val context = itemView.context
        header.removeAllViews()
        header.setOnClickListener(null)
        header.isClickable = false
        section.headerThumbnail?.let {
            val round = if (section.headerIsArtist) context.dp(24) else context.dp(4)
            header.addView(context.artwork(it, round), LinearLayout.LayoutParams(context.dp(48), context.dp(48)).apply {
                marginEnd = context.dp(10)
            })
        }
        header.addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            section.label?.let {
                addView(context.line(it, 13f, R.color.text_secondary).apply { setPadding(0, 0, 0, context.dp(3)) })
            }
            addView(context.line(section.title, 24f, R.color.accent_pulse, bold = true, lines = 2))
        }, LinearLayout.LayoutParams(0, -2, 1f))

        val action: () -> Unit
        val glyph: Int
        header.setOnClickListener { actions.seeAll(section) }
        when {
            section.kind == "forgotten" -> {
                glyph = R.drawable.ic_shuffle
                action = { actions.play(section.songs.shuffled(), 0) }
            }
            section.isGrid && section.songs.isNotEmpty() -> {
                glyph = R.drawable.ic_play
                action = { actions.play(section.songs, 0) }
            }
            else -> {
                glyph = R.drawable.ic_chevron_down
                action = { actions.seeAll(section) }
            }
        }
        header.addView(context.icon(glyph, context.color(R.color.accent_on_pill), context.dp(6)).apply {
            background = rounded(context.color(R.color.accent_pulse), context.dp(16))
            // The only chevron in the app points down; turned, it reads as "see all".
            if (glyph == R.drawable.ic_chevron_down) rotation = -90f
            setOnClickListener { action() }
        }, LinearLayout.LayoutParams(
            context.dp(if (glyph == R.drawable.ic_chevron_down) 32 else 40), context.dp(32)
        ))
    }

    private fun songGrid(songs: List<SongItem>) {
        val context = itemView.context
        val screen = context.resources.displayMetrics.widthPixels
        val column = minOf((screen * 0.9f).toInt(), context.dp(420))
        val rows = minOf(4, songs.size)
        list.layoutManager = GridLayoutManager(context, rows, RecyclerView.HORIZONTAL, false)
        list.layoutParams = list.layoutParams.apply { height = context.dp(64) * rows }
        list.adapter = ViewAdapter(
            songs,
            { c ->
                LinearLayout(c).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = RecyclerView.LayoutParams(column, c.dp(64))
                    setPadding(c.dp(4), 0, 0, 0)
                }
            }
        ) { view, song, index ->
            view.addView(context.artwork(song.thumbnailUrl, context.dp(6)), context.dp(48), context.dp(48))
            view.addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(context.line(song.title, 14.5f, R.color.text_primary, bold = true).also {
                    HomeNowPlaying.tag(it, song.url)
                })
                addView(context.line(song.artist, 12.5f, R.color.text_secondary).apply {
                    setPadding(0, context.dp(5), 0, 0)
                })
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(12) })
            view.addView(context.icon(R.drawable.ic_more, context.color(R.color.text_secondary), context.dp(10)).apply {
                contentDescription = "More"
                setOnClickListener { actions.menu(song, it) }
            }, context.dp(40), context.dp(40))
            view.setOnClickListener { actions.play(songs, index) }
            view.setOnLongClickListener {
                actions.menu(song, it)
                true
            }
        }
        snap.attachToRecyclerView(list)
    }

    private fun carousel(section: HomeSection) {
        val context = itemView.context
        val size = context.dp(132)
        list.layoutManager = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false)
        list.layoutParams = list.layoutParams.apply { height = -2 }
        val entries: List<Any> = section.songs + section.cards
        list.adapter = ViewAdapter(
            entries,
            { c ->
                LinearLayout(c).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = RecyclerView.LayoutParams(size + c.dp(8), -2)
                    setPadding(c.dp(4), 0, c.dp(4), c.dp(4))
                }
            }
        ) { view, entry, _ ->
            val song = entry as? SongItem
            val card = entry as? BrowseCardItem
            val artist = card?.isArtist == true
            view.addView(
                context.artwork(song?.thumbnailUrl ?: card?.thumbnailUrl, if (artist) size / 2 else context.dp(12)),
                size, size
            )
            val title = context.line(song?.title ?: card?.title.orEmpty(), 13.5f, R.color.text_primary, bold = true)
            val subtitle = context.line(song?.artist ?: card?.subtitle.orEmpty(), 12f, R.color.text_secondary)
            song?.let { HomeNowPlaying.tag(title, it.url) }
            listOf(title, subtitle).forEachIndexed { i, text ->
                if (artist) text.gravity = Gravity.CENTER_HORIZONTAL
                view.addView(text, LinearLayout.LayoutParams(size, -2).apply {
                    topMargin = context.dp(if (i == 0) 8 else 4)
                })
            }
            view.setOnClickListener {
                if (song != null) actions.play(listOf(song), 0) else card?.let(actions::open)
            }
            view.setOnLongClickListener {
                if (song != null) actions.menu(song, it) else card?.let { c -> actions.cardMenu(c, it) }
                true
            }
        }
    }

    private fun moods(moods: List<HomeChip>) {
        val context = itemView.context
        val rows = minOf(4, moods.size)
        list.layoutManager = GridLayoutManager(context, rows, RecyclerView.HORIZONTAL, false)
        list.layoutParams = list.layoutParams.apply { height = context.dp(58) * rows }
        list.adapter = ViewAdapter(
            moods,
            { c ->
                FrameLayout(c).apply {
                    layoutParams = RecyclerView.LayoutParams(c.dp(180), c.dp(58))
                    setPadding(c.dp(3), c.dp(3), c.dp(3), c.dp(3))
                }
            }
        ) { view, mood, _ ->
            view.addView(context.line(mood.title, 14f, R.color.text_primary, bold = true).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(context.dp(14), 0, context.dp(14), 0)
                background = rounded(context.color(R.color.surface_elevated), context.dp(8))
                setOnClickListener { actions.seeAll(mood.asSection()) }
            }, -1, -1)
        }
    }
}

private fun HomeChip.asSection() =
    HomeSection(title, emptyList(), emptyList(), browseId = browseId, params = params)
