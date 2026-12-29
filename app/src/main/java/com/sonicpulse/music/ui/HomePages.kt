package com.sonicpulse.music.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.sonicpulse.music.R
import com.sonicpulse.music.data.BrowseCardItem
import com.sonicpulse.music.data.HomeChip
import com.sonicpulse.music.data.HomeSection
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.data.SonicPulseEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * Full screens for "see all" and mood pages, stacked inside the home tab so the players stay in place:
 * a back arrow, a large title, then a song list, a two-column grid, or further shelves.
 */
class HomePages(
    private val container: LinearLayout,
    private val scope: CoroutineScope,
    private val actions: HomeActions
) {
    private class Page(val view: View) {
        var job: Job? = null
    }

    private val stack = ArrayList<Page>()
    private val hiddenHome = ArrayList<Pair<View, Int>>()
    private val context: Context get() = container.context

    val isOpen: Boolean get() = stack.isNotEmpty()

    fun open(section: HomeSection) {
        if (stack.isEmpty()) {
            hiddenHome.clear()
            for (i in 0 until container.childCount) {
                val child = container.getChildAt(i)
                hiddenHome += child to child.visibility
                child.visibility = View.GONE
            }
        } else {
            stack.last().view.visibility = View.GONE
        }

        val body = FrameLayout(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply {
                text = "←"
                textSize = 26f
                gravity = Gravity.CENTER
                setTextColor(color(R.color.text_primary))
                contentDescription = "Back"
                setOnClickListener { back() }
            }, LinearLayout.LayoutParams(dp(56), dp(56)))
            addView(text(section.title, 30f, R.color.text_primary, 2).apply {
                setPadding(dp(20), dp(4), dp(20), dp(14))
            })
            addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        val page = Page(root)
        stack += page
        container.addView(root, LinearLayout.LayoutParams(-1, 0, 1f))
        load(page, body, section)
    }

    fun back() {
        val page = stack.removeLastOrNull() ?: return
        page.job?.cancel()
        container.removeView(page.view)
        val below = stack.lastOrNull()
        if (below != null) {
            below.view.visibility = View.VISIBLE
        } else {
            hiddenHome.forEach { (view, visibility) -> view.visibility = visibility }
        }
    }

    fun closeAll() {
        while (isOpen) back()
    }

    fun refreshNowPlaying() {
        stack.forEach { HomeNowPlaying.paint(it.view) }
    }

    private fun load(page: Page, body: FrameLayout, section: HomeSection) {
        val local = section.songs.isNotEmpty() || section.cards.isNotEmpty() || section.moods.isNotEmpty()
        val browseId = section.browseId?.takeIf { it.startsWith("FEmusic_") }
        body.removeAllViews()
        if (browseId == null) {
            show(body, listOf(section))
            return
        }
        body.addView(ProgressBar(context), FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER))
        page.job = scope.launch {
            var error: String? = null
            val loaded = try {
                withTimeout(20_000L) { SonicPulseEngine.getBrowsePage(browseId, section.params) }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                error = "Timed out"
                emptyList()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.localizedMessage ?: "Network error"
                emptyList()
            }
            body.removeAllViews()
            when {
                loaded.isNotEmpty() -> show(body, loaded)
                // The shelf this was opened from is better than an empty screen.
                local -> show(body, listOf(section))
                else -> body.addView(text("${error ?: "Nothing here"}\nTap to retry", 15f, R.color.text_secondary, 4).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(24), dp(48), dp(24), dp(48))
                    setOnClickListener { load(page, body, section) }
                }, -1, -2)
            }
        }
    }

    private fun show(body: FrameLayout, sections: List<HomeSection>) {
        val list = RecyclerView(context).apply {
            clipToPadding = false
            setPadding(dp(12), 0, dp(12), dp(160))
        }
        val only = sections.singleOrNull()
        when {
            only != null && only.moods.isNotEmpty() -> grid(list, only.moods, ::moodCell)
            only != null && only.cards.isEmpty() && only.songs.isNotEmpty() -> songs(list, only.songs)
            only != null && only.cards.isNotEmpty() -> grid(list, only.songs + only.cards, ::artCell)
            else -> {
                list.setPadding(0, 0, 0, dp(160))
                list.layoutManager = LinearLayoutManager(context)
                list.adapter = HomeFeedAdapter(actions).apply { submit(emptyList(), sections) }
            }
        }
        body.addView(list, -1, -1)
    }

    private fun <T> grid(list: RecyclerView, items: List<T>, cell: (ViewGroup, T) -> Unit) {
        list.layoutManager = GridLayoutManager(context, 2)
        list.adapter = adapter(items.size, { LinearLayout(context) }) { view, index ->
            view.layoutParams = RecyclerView.LayoutParams(-1, -2)
            cell(view, items[index])
        }
    }

    private fun moodCell(view: ViewGroup, mood: HomeChip) {
        view.setPadding(dp(4), dp(4), dp(4), dp(4))
        view.addView(text(mood.title, 14f, R.color.text_primary, 1).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(14), 0)
            background = rounded(color(R.color.surface_elevated), 8)
            setOnClickListener {
                actions.seeAll(
                    HomeSection(mood.title, emptyList(), emptyList(), browseId = mood.browseId, params = mood.params)
                )
            }
        }, LinearLayout.LayoutParams(-1, dp(54)))
    }

    private fun artCell(view: ViewGroup, item: Any) {
        val song = item as? SongItem
        val card = item as? BrowseCardItem
        (view as LinearLayout).orientation = LinearLayout.VERTICAL
        view.setPadding(dp(8), dp(8), dp(8), dp(12))
        val side = context.resources.displayMetrics.widthPixels / 2 - dp(28)
        view.addView(artwork(song?.thumbnailUrl ?: card?.thumbnailUrl, if (card?.isArtist == true) side else dp(12)),
            LinearLayout.LayoutParams(side, side))
        view.addView(text(song?.title ?: card?.title.orEmpty(), 15f, R.color.text_primary, 1).apply {
            setPadding(0, dp(8), 0, 0)
            song?.let { HomeNowPlaying.tag(this, it.url) }
        })
        view.addView(text(song?.artist ?: card?.subtitle.orEmpty(), 12f, R.color.text_secondary, 1))
        view.setOnClickListener {
            if (song != null) actions.play(listOf(song), 0) else card?.let(actions::open)
        }
        view.setOnLongClickListener {
            if (song != null) actions.menu(song, it) else card?.let { c -> actions.cardMenu(c, it) }
            true
        }
    }

    private fun songs(list: RecyclerView, songs: List<SongItem>) {
        list.layoutManager = LinearLayoutManager(context)
        list.adapter = adapter(songs.size, {
            LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = RecyclerView.LayoutParams(-1, dp(68))
                setPadding(dp(8), 0, 0, 0)
            }
        }) { view, index ->
            val song = songs[index]
            view.addView(artwork(song.thumbnailUrl, dp(8)), dp(50), dp(50))
            view.addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(song.title, 15f, R.color.text_primary, 1).also { HomeNowPlaying.tag(it, song.url) })
                addView(text(song.artist, 12.5f, R.color.text_secondary, 1).apply { setPadding(0, dp(3), 0, 0) })
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(14) })
            view.addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_more)
                setColorFilter(color(R.color.text_secondary))
                setPadding(dp(10), dp(10), dp(10), dp(10))
                contentDescription = "More"
                setOnClickListener { actions.menu(song, it) }
            }, dp(42), dp(42))
            view.setOnClickListener { actions.play(songs, index) }
        }
    }

    private fun adapter(count: Int, create: () -> ViewGroup, bind: (ViewGroup, Int) -> Unit) =
        object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount() = count

            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
                object : RecyclerView.ViewHolder(create()) {}

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val view = holder.itemView as ViewGroup
                view.removeAllViews()
                bind(view, position)
            }

            override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) =
                HomeNowPlaying.paint(holder.itemView)
        }

    private fun artwork(url: String?, radius: Int) = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = GradientDrawable().apply {
            cornerRadius = radius.toFloat()
            setColor(color(R.color.surface_elevated))
        }
        clipToOutline = true
        load(url) { crossfade(false) }
    }

    private fun text(value: String, size: Float, colorId: Int, lines: Int) = TextView(context).apply {
        text = value
        textSize = size
        maxLines = lines
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(color(colorId))
        if (colorId == R.color.text_primary) typeface = Typeface.DEFAULT_BOLD
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
    }

    private fun color(id: Int) = ContextCompat.getColor(context, id)

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
}
