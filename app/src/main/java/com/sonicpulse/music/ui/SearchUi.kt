package com.sonicpulse.music.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.sonicpulse.music.R
import com.sonicpulse.music.data.SearchResultItem
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.data.TopResult

/** One line of the search tab, both before and after a query. */
sealed class SearchRow {
    data class Header(val title: String, val onClear: (() -> Unit)? = null) : SearchRow()
    data class Carousel(val items: List<SearchResultItem>) : SearchRow()
    data class History(val query: String, val token: String?) : SearchRow()
    data class Top(val top: TopResult, val liked: Boolean) : SearchRow()
    data class Item(val item: SearchResultItem) : SearchRow()
}

interface SearchActions {
    fun open(item: SearchResultItem)
    fun menu(item: SearchResultItem, anchor: View)
    fun save(song: SongItem)
    fun runQuery(query: String)
    fun insertQuery(query: String)
    fun removeQuery(query: String, token: String?)
    fun removeRecent(item: SearchResultItem)
}

/** The search tab after Metrolist: maroon surfaces, coral headings, a large top result. */
class MetroSearchAdapter(private val actions: SearchActions) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var rows: List<SearchRow> = emptyList()

    fun submit(newRows: List<SearchRow>) {
        rows = newRows
        notifyDataSetChanged()
    }

    fun updateFavorites(favUrls: Set<String>) {
        rows = rows.map { row ->
            val song = (row as? SearchRow.Top)?.top?.item as? SearchResultItem.Song
            if (row is SearchRow.Top && song != null) row.copy(liked = song.song.url in favUrls) else row
        }
        notifyDataSetChanged()
    }

    override fun getItemCount() = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val frame = FrameLayout(parent.context)
        frame.layoutParams = RecyclerView.LayoutParams(-1, -2)
        return object : RecyclerView.ViewHolder(frame) {}
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val frame = holder.itemView as FrameLayout
        val context = frame.context
        frame.removeAllViews()
        val view = when (val row = rows[position]) {
            is SearchRow.Header -> header(context, row)
            is SearchRow.Carousel -> carousel(context, row.items)
            is SearchRow.History -> history(context, row)
            is SearchRow.Top -> top(context, row)
            is SearchRow.Item -> itemRow(context, row.item)
        }
        frame.addView(view, FrameLayout.LayoutParams(-1, -2))
    }

    private fun header(context: Context, row: SearchRow.Header) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(16), context.dp(20), context.dp(8), context.dp(10))
        addView(context.text(row.title, 23f, CORAL, true, 1), LinearLayout.LayoutParams(0, -2, 1f))
        row.onClear?.let { clear ->
            addView(context.glyph(R.drawable.ic_close, MUTED, 12).apply {
                contentDescription = "Clear ${row.title}"
                setOnClickListener { clear() }
            }, context.dp(46), context.dp(46))
        }
    }

    private fun carousel(context: Context, items: List<SearchResultItem>) = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        val strip = LinearLayout(context).apply { setPadding(context.dp(11), 0, context.dp(11), 0) }
        items.forEach { item ->
            val side = context.dp(122)
            strip.addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(context.dp(5), 0, context.dp(5), 0)
                addView(context.art(item, 12), side, side)
                addView(context.text(titleOf(item), 14f, TEXT, true, 1).apply {
                    setPadding(0, context.dp(8), 0, 0)
                }, LinearLayout.LayoutParams(side, -2))
                addView(context.text(subtitleOf(item), 12f, MUTED, false, 1), LinearLayout.LayoutParams(side, -2))
                setOnClickListener { actions.open(item) }
                setOnLongClickListener {
                    actions.removeRecent(item)
                    true
                }
            })
        }
        addView(strip)
    }

    private fun history(context: Context, row: SearchRow.History) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(60)
        setPadding(context.dp(32), 0, context.dp(16), 0)
        addView(context.glyph(R.drawable.ic_history, MUTED, 0), context.dp(22), context.dp(22))
        addView(context.text(row.query, 16f, TEXT, true, 1).apply {
            setPadding(context.dp(18), 0, context.dp(8), 0)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(context.glyph(R.drawable.ic_arrow_insert, MUTED, 11).apply {
            contentDescription = "Use search text"
            setOnClickListener { actions.insertQuery(row.query) }
        }, context.dp(44), context.dp(44))
        setOnClickListener { actions.runQuery(row.query) }
        setOnLongClickListener {
            actions.removeQuery(row.query, row.token)
            true
        }
    }

    private fun top(context: Context, row: SearchRow.Top): View {
        val item = row.top.item
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(context, CARD, 12)
            setPadding(context.dp(16), context.dp(20), context.dp(16), context.dp(16))
            setOnClickListener { actions.open(item) }
        }
        card.addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(context.art(item, 10), context.dp(80), context.dp(80))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(context.text(titleOf(item), 21f, TEXT, true, 1))
                addView(context.text(row.top.subtitle.ifBlank { subtitleOf(item) }, 14f, MUTED, false, 1))
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(16) })
            addView(context.glyph(R.drawable.ic_more, TEXT, 10).apply {
                setOnClickListener { actions.menu(item, it) }
            }, context.dp(42), context.dp(42))
        })
        val song = (item as? SearchResultItem.Song)?.song
        card.addView(LinearLayout(context).apply {
            val primary = context.button(if (song != null) "Play" else "Open", R.drawable.ic_play, CORAL, ON_CORAL)
            primary.setOnClickListener { actions.open(item) }
            addView(primary, LinearLayout.LayoutParams(0, context.dp(44), 1f))
            if (song != null) {
                val save = context.button(
                    if (row.liked) "Saved" else "Save",
                    if (row.liked) R.drawable.ic_heart_filled else R.drawable.ic_add,
                    CHIP, TEXT
                )
                save.setOnClickListener { actions.save(song) }
                addView(save, LinearLayout.LayoutParams(0, context.dp(44), 1f).apply { marginStart = context.dp(12) })
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(18) })
        return FrameLayout(context).apply {
            setPadding(context.dp(8), 0, context.dp(8), 0)
            addView(card, -1, -2)
        }
    }

    private fun itemRow(context: Context, item: SearchResultItem) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(64)
        setPadding(context.dp(16), 0, context.dp(6), 0)
        val round = (item as? SearchResultItem.Collection)?.card?.isArtist == true
        addView(context.art(item, if (round) 24 else 8), context.dp(48), context.dp(48))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(context.text(titleOf(item), 15.5f, TEXT, true, 1))
            addView(context.text(subtitleOf(item), 12.5f, MUTED, false, 1))
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(12) })
        addView(context.glyph(R.drawable.ic_more, TEXT, 11).apply {
            contentDescription = "More"
            setOnClickListener { actions.menu(item, it) }
        }, context.dp(44), context.dp(44))
        setOnClickListener { actions.open(item) }
    }

    private fun titleOf(item: SearchResultItem) = when (item) {
        is SearchResultItem.Song -> item.song.title
        is SearchResultItem.Collection -> item.card.title
    }

    private fun subtitleOf(item: SearchResultItem) = when (item) {
        is SearchResultItem.Song -> {
            val s = item.song.durationSec
            if (s > 0) "${item.song.artist} • ${s / 60}:${"%02d".format(s % 60)}" else item.song.artist
        }
        is SearchResultItem.Collection -> item.card.subtitle.ifBlank {
            when {
                item.card.isArtist -> "Artist"
                item.card.isAlbum -> "Album"
                else -> "Playlist"
            }
        }
    }

    private fun Context.dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun rounded(context: Context, color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = context.dp(radius).toFloat()
    }

    private fun Context.text(value: String, size: Float, color: Int, bold: Boolean, lines: Int) =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            maxLines = lines
            ellipsize = TextUtils.TruncateAt.END
        }

    private fun Context.glyph(icon: Int, color: Int, padding: Int) = ImageView(this).apply {
        setImageResource(icon)
        setColorFilter(color)
        setPadding(dp(padding), dp(padding), dp(padding), dp(padding))
    }

    private fun Context.art(item: SearchResultItem, radius: Int) = ImageView(this).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = rounded(this@art, CHIP, radius)
        clipToOutline = true
        load(
            when (item) {
                is SearchResultItem.Song -> item.song.thumbnailUrl
                is SearchResultItem.Collection -> item.card.thumbnailUrl
            }
        )
    }

    private fun Context.button(label: String, icon: Int, fill: Int, content: Int) = LinearLayout(this).apply {
        gravity = Gravity.CENTER
        background = rounded(this@button, fill, 22)
        addView(glyph(icon, content, 0), dp(18), dp(18))
        addView(text(label, 14.5f, content, true, 1).apply { setPadding(dp(8), 0, 0, 0) })
    }

    companion object {
        val CARD get() = AppTint.scheme.card
        val CHIP get() = AppTint.scheme.chip
        val CORAL get() = AppTint.scheme.accent
        val ON_CORAL get() = AppTint.scheme.onAccent
        val TEXT get() = AppTint.scheme.text
        val MUTED get() = AppTint.scheme.muted
    }
}
