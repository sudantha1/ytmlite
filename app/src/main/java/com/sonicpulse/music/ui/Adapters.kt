package com.sonicpulse.music.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import coil.load
import coil.transform.RoundedCornersTransformation
import com.sonicpulse.music.R
import com.sonicpulse.music.data.BrowseCardItem
import com.sonicpulse.music.data.HomeSection
import com.sonicpulse.music.data.SearchResultItem
import com.sonicpulse.music.data.SongItem

class ChipAdapter(
    private val onChipClick: (Int) -> Unit
) : RecyclerView.Adapter<ChipAdapter.ChipVH>() {

    private val labels = mutableListOf<String>()
    private var selectedIndex = -1

    fun submit(newLabels: List<String>, selected: Int) {
        labels.clear()
        labels.addAll(newLabels)
        selectedIndex = selected
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChipVH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_chip, parent, false) as TextView
        return ChipVH(view) { pos -> onChipClick(pos) }
    }

    override fun onBindViewHolder(holder: ChipVH, position: Int) {
        val isSelected = position == selectedIndex
        val ctx = holder.textView.context
        holder.textView.text = labels[position]
        val bg = if (isSelected) {
            ContextCompat.getColor(ctx, R.color.accent_pulse)
        } else {
            ContextCompat.getColor(ctx, R.color.surface_elevated)
        }
        val fg = if (isSelected) Color.WHITE else ContextCompat.getColor(ctx, R.color.text_primary)
        ViewCompat.setBackgroundTintList(holder.textView, ColorStateList.valueOf(bg))
        holder.textView.setTextColor(fg)
    }

    override fun getItemCount(): Int = labels.size

    class ChipVH(val textView: TextView, onPosClick: (Int) -> Unit) : RecyclerView.ViewHolder(textView) {
        init {
            textView.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onPosClick(pos)
            }
        }
    }
}

class RecentSearchAdapter(
    private val onQueryClick: (String) -> Unit,
    private val onInsertClick: (String) -> Unit
) : RecyclerView.Adapter<RecentSearchAdapter.VH>() {

    private val queries = mutableListOf<String>()

    fun submit(newQueries: List<String>) {
        queries.clear()
        queries.addAll(newQueries)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_recent_search, parent, false)
        return VH(
            view,
            onRowClick = { pos -> onQueryClick(queries[pos]) },
            onArrowClick = { pos -> onInsertClick(queries[pos]) }
        )
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.tvQuery.text = queries[position]
    }

    override fun getItemCount(): Int = queries.size

    class VH(itemView: View, onRowClick: (Int) -> Unit, onArrowClick: (Int) -> Unit) :
        RecyclerView.ViewHolder(itemView) {
        val tvQuery: TextView = itemView.findViewById(R.id.tvRecentQuery)
        private val btnInsert: ImageButton = itemView.findViewById(R.id.btnInsertQuery)

        init {
            itemView.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onRowClick(pos)
            }
            btnInsert.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onArrowClick(pos)
            }
        }
    }
}

class SearchResultAdapter(
    private val onSongClick: (List<SongItem>, Int) -> Unit,
    private val onFavoriteClick: (SongItem) -> Unit,
    private val onCollectionClick: (BrowseCardItem) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val items = mutableListOf<SearchResultItem>()
    private var favoriteUrls: Set<String> = emptySet()

    fun submit(newItems: List<SearchResultItem>, favUrls: Set<String>) {
        items.clear()
        items.addAll(newItems)
        favoriteUrls = favUrls
        notifyDataSetChanged()
    }

    fun updateFavorites(favUrls: Set<String>) {
        favoriteUrls = favUrls
        notifyDataSetChanged()
    }

    override fun getItemViewType(position: Int): Int = when (items[position]) {
        is SearchResultItem.Song -> TYPE_SONG
        is SearchResultItem.Collection -> TYPE_COLLECTION
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_SONG) {
            val view = inflater.inflate(R.layout.item_song, parent, false)
            SongAdapter.SongViewHolder(
                itemView = view,
                onPositionClick = { pos ->
                    val songsOnly = items.filterIsInstance<SearchResultItem.Song>().map { it.song }
                    val clickedSong = (items.getOrNull(pos) as? SearchResultItem.Song)?.song ?: return@SongViewHolder
                    val idx = songsOnly.indexOfFirst { it.videoId == clickedSong.videoId }.coerceAtLeast(0)
                    onSongClick(songsOnly, idx)
                },
                onFavPositionClick = { pos ->
                    val song = (items.getOrNull(pos) as? SearchResultItem.Song)?.song ?: return@SongViewHolder
                    onFavoriteClick(song)
                }
            )
        } else {
            val view = inflater.inflate(R.layout.item_collection_row, parent, false)
            CollectionVH(view) { pos ->
                val card = (items.getOrNull(pos) as? SearchResultItem.Collection)?.card ?: return@CollectionVH
                onCollectionClick(card)
            }
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = items[position]) {
            is SearchResultItem.Song -> {
                (holder as SongAdapter.SongViewHolder).bind(
                    item.song,
                    favoriteUrls.contains(item.song.url)
                )
            }
            is SearchResultItem.Collection -> {
                (holder as CollectionVH).bind(item.card)
            }
        }
    }

    override fun getItemCount(): Int = items.size

    class CollectionVH(itemView: View, onClick: (Int) -> Unit) : RecyclerView.ViewHolder(itemView) {
        private val ivThumb: ImageView = itemView.findViewById(R.id.ivColThumb)
        private val tvTitle: TextView = itemView.findViewById(R.id.tvColTitle)
        private val tvSubtitle: TextView = itemView.findViewById(R.id.tvColSubtitle)

        init {
            itemView.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onClick(pos)
            }
        }

        fun bind(card: BrowseCardItem) {
            tvTitle.text = card.title
            tvSubtitle.text = card.subtitle.ifBlank { if (card.isAlbum) "Album" else "Playlist" }
            ivThumb.load(card.thumbnailUrl) {
                size(160, 160)
                crossfade(false)
                transformations(RoundedCornersTransformation(14f))
                placeholder(R.drawable.bg_rounded)
                error(R.drawable.bg_rounded)
            }
        }
    }

    companion object {
        private const val TYPE_SONG = 0
        private const val TYPE_COLLECTION = 1
    }
}

class HomeFeedAdapter(
    private val onSongClick: (List<SongItem>, Int) -> Unit,
    private val onCollectionClick: (BrowseCardItem) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private sealed class FeedRow {
        data class SpeedDial(val songs: List<SongItem>) : FeedRow()
        data class Section(val section: HomeSection) : FeedRow()
    }

    private val rows = mutableListOf<FeedRow>()
    private val sharedPool = RecyclerView.RecycledViewPool()

    fun submit(speedDialSongs: List<SongItem>, sections: List<HomeSection>) {
        rows.clear()
        if (speedDialSongs.isNotEmpty()) {
            rows.add(FeedRow.SpeedDial(speedDialSongs))
        }
        sections.forEach { rows.add(FeedRow.Section(it)) }
        notifyDataSetChanged()
    }

    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is FeedRow.SpeedDial -> TYPE_SPEED_DIAL
        is FeedRow.Section -> TYPE_SECTION
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_SPEED_DIAL) {
            SpeedDialVH(inflater.inflate(R.layout.item_home_speed_dial, parent, false), onSongClick)
        } else {
            SectionVH(
                inflater.inflate(R.layout.item_home_section, parent, false),
                sharedPool,
                onSongClick,
                onCollectionClick
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is FeedRow.SpeedDial -> (holder as SpeedDialVH).bind(row.songs)
            is FeedRow.Section -> (holder as SectionVH).bind(row.section)
        }
    }

    override fun getItemCount(): Int = rows.size

    private class SpeedDialVH(
        itemView: View,
        private val onSongClick: (List<SongItem>, Int) -> Unit
    ) : RecyclerView.ViewHolder(itemView) {

        private val viewPager: ViewPager2 = itemView.findViewById(R.id.vpSpeedDial)
        private val dotsContainer: LinearLayout = itemView.findViewById(R.id.speedDialDots)
        private var pageCallback: ViewPager2.OnPageChangeCallback? = null

        fun bind(songs: List<SongItem>) {
            val pages = songs.chunked(9)
            viewPager.adapter = SpeedDialPagerAdapter(pages, songs, onSongClick)
            pageCallback?.let { viewPager.unregisterOnPageChangeCallback(it) }

            renderDots(pages.size, 0)
            if (pages.size > 1) {
                val cb = object : ViewPager2.OnPageChangeCallback() {
                    override fun onPageSelected(position: Int) {
                        renderDots(pages.size, position)
                    }
                }
                pageCallback = cb
                viewPager.registerOnPageChangeCallback(cb)
            }
        }

        private fun renderDots(count: Int, active: Int) {
            dotsContainer.removeAllViews()
            if (count <= 1) {
                dotsContainer.visibility = View.GONE
                return
            }
            dotsContainer.visibility = View.VISIBLE
            val ctx = dotsContainer.context
            val density = ctx.resources.displayMetrics.density
            val activeColor = ContextCompat.getColor(ctx, R.color.accent_pulse)
            val inactiveColor = ContextCompat.getColor(ctx, R.color.surface_pill)
            for (i in 0 until count) {
                val dot = View(ctx).apply {
                    val size = (if (i == active) 8 else 6) * density
                    val lp = LinearLayout.LayoutParams(size.toInt(), size.toInt()).apply {
                        marginStart = (4 * density).toInt()
                        marginEnd = (4 * density).toInt()
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    layoutParams = lp
                    background = ContextCompat.getDrawable(ctx, R.drawable.bg_circle_btn)
                    ViewCompat.setBackgroundTintList(
                        this,
                        ColorStateList.valueOf(if (i == active) activeColor else inactiveColor)
                    )
                }
                dotsContainer.addView(dot)
            }
        }
    }

    private class SpeedDialPagerAdapter(
        private val pages: List<List<SongItem>>,
        private val allSongs: List<SongItem>,
        private val onSongClick: (List<SongItem>, Int) -> Unit
    ) : RecyclerView.Adapter<SpeedDialPagerAdapter.PageVH>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageVH {
            val container = LinearLayout(parent.context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                orientation = LinearLayout.VERTICAL
                setPadding(12, 0, 12, 0)
            }
            return PageVH(container)
        }

        override fun onBindViewHolder(holder: PageVH, position: Int) {
            val pageSongs = pages[position]
            val container = holder.container
            container.removeAllViews()
            val inflater = LayoutInflater.from(container.context)

            for (rowIdx in 0 until 3) {
                val row = LinearLayout(container.context).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    orientation = LinearLayout.HORIZONTAL
                }
                for (colIdx in 0 until 3) {
                    val itemIdx = rowIdx * 3 + colIdx
                    val tile = inflater.inflate(R.layout.item_speed_dial_tile, row, false)
                    val song = pageSongs.getOrNull(itemIdx)
                    if (song != null) {
                        val ivThumb: ImageView = tile.findViewById(R.id.ivTileThumb)
                        val tvTitle: TextView = tile.findViewById(R.id.tvTileTitle)
                        tvTitle.text = song.title
                        ivThumb.load(song.thumbnailUrl) {
                            size(220, 220)
                            crossfade(false)
                            transformations(RoundedCornersTransformation(16f))
                            placeholder(R.drawable.bg_rounded)
                            error(R.drawable.bg_rounded)
                        }
                        tile.setOnClickListener {
                            val globalIdx = allSongs.indexOfFirst { it.videoId == song.videoId }.coerceAtLeast(0)
                            onSongClick(allSongs, globalIdx)
                        }
                    } else {
                        tile.visibility = View.INVISIBLE
                    }
                    row.addView(tile)
                }
                container.addView(row)
            }
        }

        override fun getItemCount(): Int = pages.size

        class PageVH(val container: LinearLayout) : RecyclerView.ViewHolder(container)
    }

    private class SectionVH(
        itemView: View,
        pool: RecyclerView.RecycledViewPool,
        private val onSongClick: (List<SongItem>, Int) -> Unit,
        private val onCollectionClick: (BrowseCardItem) -> Unit
    ) : RecyclerView.ViewHolder(itemView) {

        private val tvTitle: TextView = itemView.findViewById(R.id.tvSectionTitle)
        private val rvItems: RecyclerView = itemView.findViewById(R.id.rvSectionItems)

        init {
            rvItems.layoutManager = LinearLayoutManager(itemView.context, LinearLayoutManager.HORIZONTAL, false)
            rvItems.setRecycledViewPool(pool)
        }

        fun bind(section: HomeSection) {
            tvTitle.text = section.title
            rvItems.adapter = CarouselAdapter(section.songs, section.cards, onSongClick, onCollectionClick)
        }
    }

    private class CarouselAdapter(
        private val songs: List<SongItem>,
        private val cards: List<BrowseCardItem>,
        private val onSongClick: (List<SongItem>, Int) -> Unit,
        private val onCollectionClick: (BrowseCardItem) -> Unit
    ) : RecyclerView.Adapter<CarouselAdapter.CardVH>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CardVH {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_carousel_card, parent, false)
            return CardVH(view)
        }

        override fun onBindViewHolder(holder: CardVH, position: Int) {
            if (position < songs.size) {
                val song = songs[position]
                holder.tvTitle.text = song.title
                holder.tvSubtitle.text = song.artist
                holder.ivThumb.load(song.thumbnailUrl) {
                    size(240, 240)
                    crossfade(false)
                    transformations(RoundedCornersTransformation(18f))
                    placeholder(R.drawable.bg_rounded)
                    error(R.drawable.bg_rounded)
                }
                holder.itemView.setOnClickListener { onSongClick(songs, position) }
            } else {
                val card = cards[position - songs.size]
                holder.tvTitle.text = card.title
                holder.tvSubtitle.text = card.subtitle.ifBlank { if (card.isAlbum) "Album" else "Playlist" }
                holder.ivThumb.load(card.thumbnailUrl) {
                    size(240, 240)
                    crossfade(false)
                    transformations(RoundedCornersTransformation(18f))
                    placeholder(R.drawable.bg_rounded)
                    error(R.drawable.bg_rounded)
                }
                holder.itemView.setOnClickListener { onCollectionClick(card) }
            }
        }

        override fun getItemCount(): Int = songs.size + cards.size

        class CardVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val ivThumb: ImageView = itemView.findViewById(R.id.ivCardThumb)
            val tvTitle: TextView = itemView.findViewById(R.id.tvCardTitle)
            val tvSubtitle: TextView = itemView.findViewById(R.id.tvCardSubtitle)
        }
    }

    companion object {
        private const val TYPE_SPEED_DIAL = 0
        private const val TYPE_SECTION = 1
    }
}
