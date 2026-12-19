package com.sonicpulse.music.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import coil.load
import coil.transform.CircleCropTransformation
import coil.transform.RoundedCornersTransformation
import com.sonicpulse.music.R
import com.sonicpulse.music.data.BrowseCardItem
import com.sonicpulse.music.data.ExploreCard
import com.sonicpulse.music.data.ExploreKind
import com.sonicpulse.music.data.ExploreShelf
import com.sonicpulse.music.data.HomeSection
import com.sonicpulse.music.data.SearchResultItem
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.data.toSongItem

// ---- 1. Material 3 Expressive Chip Adapter (DiffUtil) ----

/**
 * Height of one Speed Dial row in dp: the 108dp tile plus its 4dp top/bottom margins
 * (see item_speed_dial_tile.xml). Used to size the pager to the tiles that exist.
 */
private const val SPEED_DIAL_ROW_DP = 116f

data class ChipUi(
    val label: String,
    val selected: Boolean
)

class ChipAdapter(
    private val onChipClick: (Int) -> Unit
) : ListAdapter<ChipUi, ChipAdapter.ChipVH>(DIFF) {

    fun submit(newLabels: List<String>, selectedIndex: Int) {
        submitList(newLabels.mapIndexed { idx, label -> ChipUi(label, idx == selectedIndex) })
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChipVH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_chip, parent, false) as TextView
        return ChipVH(view, onChipClick)
    }

    override fun onBindViewHolder(holder: ChipVH, position: Int) {
        val item = getItem(position)
        val ctx = holder.textView.context
        holder.textView.text = item.label
        val bg = if (item.selected) {
            ContextCompat.getColor(ctx, R.color.accent_pulse)
        } else {
            ContextCompat.getColor(ctx, R.color.surface_elevated)
        }
        val fg = if (item.selected) {
            ContextCompat.getColor(ctx, R.color.accent_on_pill)
        } else {
            ContextCompat.getColor(ctx, R.color.text_primary)
        }
        ViewCompat.setBackgroundTintList(holder.textView, ColorStateList.valueOf(bg))
        holder.textView.setTextColor(fg)
    }

    class ChipVH(val textView: TextView, onPosClick: (Int) -> Unit) : RecyclerView.ViewHolder(textView) {
        init {
            textView.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onPosClick(pos)
            }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<ChipUi>() {
            override fun areItemsTheSame(oldItem: ChipUi, newItem: ChipUi): Boolean =
                oldItem.label == newItem.label

            override fun areContentsTheSame(oldItem: ChipUi, newItem: ChipUi): Boolean =
                oldItem == newItem
        }
    }
}

// ---- 2. Unified Search History + Live Suggestions Adapter (DiffUtil) ----

sealed class SearchSuggestionRow {
    data class History(val query: String, val feedbackToken: String?) : SearchSuggestionRow()
    data class Suggestion(val query: String) : SearchSuggestionRow()
    data class SongMatch(val song: SongItem, val isFavorite: Boolean) : SearchSuggestionRow()
    data class CollectionMatch(val card: BrowseCardItem) : SearchSuggestionRow()
}

class SearchSuggestionAdapter(
    private val onQueryClick: (String) -> Unit,
    private val onInsertClick: (String) -> Unit,
    private val onRemoveHistoryClick: (query: String, feedbackToken: String?) -> Unit,
    private val onSongClick: (SongItem) -> Unit,
    private val onFavoriteClick: (SongItem) -> Unit,
    private val onCollectionClick: (BrowseCardItem) -> Unit
) : ListAdapter<SearchSuggestionRow, RecyclerView.ViewHolder>(DIFF) {

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is SearchSuggestionRow.History, is SearchSuggestionRow.Suggestion -> TYPE_TEXT
        is SearchSuggestionRow.SongMatch -> TYPE_SONG
        is SearchSuggestionRow.CollectionMatch -> TYPE_COLLECTION
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_TEXT -> TextSuggestionVH(
                inflater.inflate(R.layout.item_search_suggestion, parent, false),
                onRowClick = { pos ->
                    when (val row = currentList.getOrNull(pos)) {
                        is SearchSuggestionRow.History -> onQueryClick(row.query)
                        is SearchSuggestionRow.Suggestion -> onQueryClick(row.query)
                        else -> Unit
                    }
                },
                onInsertClick = { pos ->
                    when (val row = currentList.getOrNull(pos)) {
                        is SearchSuggestionRow.History -> onInsertClick(row.query)
                        is SearchSuggestionRow.Suggestion -> onInsertClick(row.query)
                        else -> Unit
                    }
                },
                onRemoveClick = { pos ->
                    val row = currentList.getOrNull(pos) as? SearchSuggestionRow.History ?: return@TextSuggestionVH
                    onRemoveHistoryClick(row.query, row.feedbackToken)
                }
            )
            TYPE_SONG -> SongAdapter.SongViewHolder(
                itemView = inflater.inflate(R.layout.item_song, parent, false),
                onPositionClick = { pos ->
                    val row = currentList.getOrNull(pos) as? SearchSuggestionRow.SongMatch ?: return@SongViewHolder
                    onSongClick(row.song)
                },
                onFavPositionClick = { pos ->
                    val row = currentList.getOrNull(pos) as? SearchSuggestionRow.SongMatch ?: return@SongViewHolder
                    onFavoriteClick(row.song)
                }
            )
            else -> SearchResultAdapter.CollectionVH(
                inflater.inflate(R.layout.item_collection_row, parent, false)
            ) { pos ->
                val row = currentList.getOrNull(pos) as? SearchSuggestionRow.CollectionMatch ?: return@CollectionVH
                onCollectionClick(row.card)
            }
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is SearchSuggestionRow.History -> (holder as TextSuggestionVH).bind(row.query, isHistory = true)
            is SearchSuggestionRow.Suggestion -> (holder as TextSuggestionVH).bind(row.query, isHistory = false)
            is SearchSuggestionRow.SongMatch -> (holder as SongAdapter.SongViewHolder).bind(row.song, row.isFavorite)
            is SearchSuggestionRow.CollectionMatch -> (holder as SearchResultAdapter.CollectionVH).bind(row.card)
        }
    }

    private class TextSuggestionVH(
        itemView: View,
        onRowClick: (Int) -> Unit,
        onInsertClick: (Int) -> Unit,
        onRemoveClick: (Int) -> Unit
    ) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.ivSuggestionIcon)
        private val tvText: TextView = itemView.findViewById(R.id.tvSuggestionText)
        private val btnRemove: ImageButton = itemView.findViewById(R.id.btnRemoveSuggestion)
        private val btnInsert: ImageButton = itemView.findViewById(R.id.btnInsertSuggestion)

        init {
            itemView.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onRowClick(pos)
            }
            btnInsert.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onInsertClick(pos)
            }
            btnRemove.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onRemoveClick(pos)
            }
        }

        fun bind(query: String, isHistory: Boolean) {
            tvText.text = query
            ivIcon.setImageResource(if (isHistory) R.drawable.ic_history else R.drawable.ic_search)
            btnRemove.visibility = if (isHistory) View.VISIBLE else View.GONE
        }
    }

    companion object {
        private const val TYPE_TEXT = 0
        private const val TYPE_SONG = 1
        private const val TYPE_COLLECTION = 2

        private val DIFF = object : DiffUtil.ItemCallback<SearchSuggestionRow>() {
            override fun areItemsTheSame(oldItem: SearchSuggestionRow, newItem: SearchSuggestionRow): Boolean =
                when {
                    oldItem is SearchSuggestionRow.History && newItem is SearchSuggestionRow.History ->
                        oldItem.query.equals(newItem.query, ignoreCase = true)
                    oldItem is SearchSuggestionRow.Suggestion && newItem is SearchSuggestionRow.Suggestion ->
                        oldItem.query.equals(newItem.query, ignoreCase = true)
                    oldItem is SearchSuggestionRow.SongMatch && newItem is SearchSuggestionRow.SongMatch ->
                        oldItem.song.videoId == newItem.song.videoId
                    oldItem is SearchSuggestionRow.CollectionMatch && newItem is SearchSuggestionRow.CollectionMatch ->
                        oldItem.card.browseId == newItem.card.browseId
                    else -> false
                }

            override fun areContentsTheSame(oldItem: SearchSuggestionRow, newItem: SearchSuggestionRow): Boolean =
                oldItem == newItem
        }
    }
}

// ---- 3. Search Results Adapter (DiffUtil) ----

sealed class SearchResultUi {
    data class Song(val song: SongItem, val isFavorite: Boolean) : SearchResultUi()
    data class Collection(val card: BrowseCardItem) : SearchResultUi()
}

class SearchResultAdapter(
    private val onSongClick: (List<SongItem>, Int) -> Unit,
    private val onFavoriteClick: (SongItem) -> Unit,
    private val onCollectionClick: (BrowseCardItem) -> Unit
) : ListAdapter<SearchResultUi, RecyclerView.ViewHolder>(DIFF) {

    fun submit(newItems: List<SearchResultItem>, favUrls: Set<String>) {
        submitList(
            newItems.map { item ->
                when (item) {
                    is SearchResultItem.Song -> SearchResultUi.Song(item.song, favUrls.contains(item.song.url))
                    is SearchResultItem.Collection -> SearchResultUi.Collection(item.card)
                }
            }
        )
    }

    fun updateFavorites(favUrls: Set<String>) {
        val updated = currentList.map { row ->
            if (row is SearchResultUi.Song) {
                val fav = favUrls.contains(row.song.url)
                if (row.isFavorite == fav) row else row.copy(isFavorite = fav)
            } else {
                row
            }
        }
        submitList(updated)
    }

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is SearchResultUi.Song -> TYPE_SONG
        is SearchResultUi.Collection -> TYPE_COLLECTION
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_SONG) {
            val view = inflater.inflate(R.layout.item_song, parent, false)
            SongAdapter.SongViewHolder(
                itemView = view,
                onPositionClick = { pos ->
                    val songsOnly = currentList.filterIsInstance<SearchResultUi.Song>().map { it.song }
                    val clickedSong = (currentList.getOrNull(pos) as? SearchResultUi.Song)?.song ?: return@SongViewHolder
                    val idx = songsOnly.indexOfFirst { it.videoId == clickedSong.videoId }.coerceAtLeast(0)
                    onSongClick(songsOnly, idx)
                },
                onFavPositionClick = { pos ->
                    val song = (currentList.getOrNull(pos) as? SearchResultUi.Song)?.song ?: return@SongViewHolder
                    onFavoriteClick(song)
                }
            )
        } else {
            val view = inflater.inflate(R.layout.item_collection_row, parent, false)
            CollectionVH(view) { pos ->
                val card = (currentList.getOrNull(pos) as? SearchResultUi.Collection)?.card ?: return@CollectionVH
                onCollectionClick(card)
            }
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position)) {
            is SearchResultUi.Song -> (holder as SongAdapter.SongViewHolder).bind(item.song, item.isFavorite)
            is SearchResultUi.Collection -> (holder as CollectionVH).bind(item.card)
        }
    }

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
            tvSubtitle.text = card.subtitle.ifBlank {
                when {
                    card.isArtist -> "Artist"
                    card.isAlbum -> "Album"
                    else -> "Playlist"
                }
            }
            ivThumb.load(card.thumbnailUrl) {
                size(160, 160)
                crossfade(false)
                if (card.isArtist) {
                    transformations(CircleCropTransformation())
                } else {
                    transformations(RoundedCornersTransformation(14f))
                }
                placeholder(R.drawable.bg_rounded)
                error(R.drawable.bg_rounded)
            }
        }
    }

    companion object {
        private const val TYPE_SONG = 0
        private const val TYPE_COLLECTION = 1

        private val DIFF = object : DiffUtil.ItemCallback<SearchResultUi>() {
            override fun areItemsTheSame(oldItem: SearchResultUi, newItem: SearchResultUi): Boolean =
                when {
                    oldItem is SearchResultUi.Song && newItem is SearchResultUi.Song ->
                        oldItem.song.videoId == newItem.song.videoId
                    oldItem is SearchResultUi.Collection && newItem is SearchResultUi.Collection ->
                        oldItem.card.browseId == newItem.card.browseId
                    else -> false
                }

            override fun areContentsTheSame(oldItem: SearchResultUi, newItem: SearchResultUi): Boolean =
                oldItem == newItem
        }
    }
}

// ---- 4. Infinite-Scroll Home Feed Adapter (DiffUtil + Shared RecycledViewPool) ----

sealed class HomeFeedRow {
    data class SpeedDial(val songs: List<SongItem>) : HomeFeedRow()
    data class Section(val section: HomeSection) : HomeFeedRow()
    data object LoadingFooter : HomeFeedRow()
}

class HomeFeedAdapter(
    private val onSongClick: (List<SongItem>, Int) -> Unit,
    private val onCollectionClick: (BrowseCardItem) -> Unit
) : ListAdapter<HomeFeedRow, RecyclerView.ViewHolder>(DIFF) {

    private val sharedPool = RecyclerView.RecycledViewPool().apply {
        setMaxRecycledViews(0, 24)
    }

    fun submit(
        speedDialSongs: List<SongItem>,
        sections: List<HomeSection>,
        showLoadingFooter: Boolean = false
    ) {
        val rows = ArrayList<HomeFeedRow>(sections.size + 2)
        if (speedDialSongs.isNotEmpty()) {
            rows.add(HomeFeedRow.SpeedDial(speedDialSongs))
        }
        sections.forEach { rows.add(HomeFeedRow.Section(it)) }
        if (showLoadingFooter) {
            rows.add(HomeFeedRow.LoadingFooter)
        }
        submitList(rows)
    }

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is HomeFeedRow.SpeedDial -> TYPE_SPEED_DIAL
        is HomeFeedRow.Section -> TYPE_SECTION
        HomeFeedRow.LoadingFooter -> TYPE_FOOTER
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_SPEED_DIAL -> SpeedDialVH(
                inflater.inflate(R.layout.item_home_speed_dial, parent, false),
                onSongClick
            )
            TYPE_SECTION -> SectionVH(
                inflater.inflate(R.layout.item_home_section, parent, false),
                sharedPool,
                onSongClick,
                onCollectionClick
            )
            else -> FooterVH(inflater.inflate(R.layout.item_home_loading_footer, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is HomeFeedRow.SpeedDial -> (holder as SpeedDialVH).bind(row.songs)
            is HomeFeedRow.Section -> (holder as SectionVH).bind(row.section)
            HomeFeedRow.LoadingFooter -> Unit
        }
    }

    private class FooterVH(itemView: View) : RecyclerView.ViewHolder(itemView)

    private class SpeedDialVH(
        itemView: View,
        private val onSongClick: (List<SongItem>, Int) -> Unit
    ) : RecyclerView.ViewHolder(itemView) {

        private val viewPager: ViewPager2 = itemView.findViewById(R.id.vpSpeedDial)
        private val dotsContainer: LinearLayout = itemView.findViewById(R.id.speedDialDots)
        private var pageCallback: ViewPager2.OnPageChangeCallback? = null
        private var boundKey: String? = null

        fun bind(songs: List<SongItem>) {
            val key = songs.joinToString(",") { it.videoId }
            if (boundKey == key) return
            boundKey = key

            val pages = songs.chunked(9)
            // Size the pager to the tiles that actually exist. YouTube often sends a short
            // quick-picks shelf, and a full-height box with empty rows read as "speed dial
            // failed to load". Re-measured on page change so a short last page never leaves
            // a gap either.
            fun heightFor(pageIndex: Int): Int {
                val rows = ((pages.getOrNull(pageIndex)?.size ?: 0) + 2) / 3
                return (rows.coerceAtLeast(1) * SPEED_DIAL_ROW_DP *
                    itemView.resources.displayMetrics.density).toInt()
            }
            if (viewPager.currentItem != 0) viewPager.setCurrentItem(0, false)
            if (viewPager.layoutParams.height != heightFor(0)) {
                viewPager.layoutParams = viewPager.layoutParams.apply { height = heightFor(0) }
            }
            viewPager.adapter = SpeedDialPagerAdapter(pages, onSongClick)
            pageCallback?.let { viewPager.unregisterOnPageChangeCallback(it) }

            renderDots(pages.size, 0)
            if (pages.size > 1) {
                val cb = object : ViewPager2.OnPageChangeCallback() {
                    override fun onPageSelected(position: Int) {
                        renderDots(pages.size, position)
                        val wanted = heightFor(position)
                        if (viewPager.layoutParams.height != wanted) {
                            viewPager.layoutParams = viewPager.layoutParams.apply { height = wanted }
                        }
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
                    val width = (if (i == active) 18 else 6) * density
                    val height = 6 * density
                    val lp = LinearLayout.LayoutParams(width.toInt(), height.toInt()).apply {
                        marginStart = (4 * density).toInt()
                        marginEnd = (4 * density).toInt()
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    layoutParams = lp
                    background = ContextCompat.getDrawable(ctx, R.drawable.bg_pill)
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

            // Only build rows we have tiles for. Placeholder tiles are kept inside the final
            // row so each column stays the same width (tiles use layout_weight).
            val rowCount = ((pageSongs.size + 2) / 3).coerceAtLeast(1)
            for (rowIdx in 0 until rowCount) {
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
                            transformations(RoundedCornersTransformation(18f))
                            placeholder(R.drawable.bg_rounded)
                            error(R.drawable.bg_rounded)
                        }
                        tile.setOnClickListener {
                            // Pages are contiguous slices of allSongs; resolve by the tile's stable queue
                            // position rather than videoId (duplicate tracks can appear in a feed).
                            // A Home quick-pick is a single selected track, not a playlist
                            // position. Pass that exact item to playback so feed pagination,
                            // duplicate IDs, or a recycled page cannot shift the selection.
                            onSongClick(listOf(song), 0)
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

    private sealed class CarouselItem {
        data class Song(val song: SongItem, val idx: Int) : CarouselItem()
        data class Card(val card: BrowseCardItem) : CarouselItem()
    }

    private class SectionVH(
        itemView: View,
        pool: RecyclerView.RecycledViewPool,
        private val onSongClick: (List<SongItem>, Int) -> Unit,
        onCollectionClick: (BrowseCardItem) -> Unit
    ) : RecyclerView.ViewHolder(itemView) {

        private val tvTitle: TextView = itemView.findViewById(R.id.tvSectionTitle)
        private val btnPlayAll: TextView = itemView.findViewById(R.id.btnPlaySection)
        private val rvItems: RecyclerView = itemView.findViewById(R.id.rvSectionItems)
        private val carouselAdapter = CarouselAdapter(onSongClick, onCollectionClick)

        init {
            val lm = LinearLayoutManager(itemView.context, LinearLayoutManager.HORIZONTAL, false).apply {
                initialPrefetchItemCount = 4
            }
            rvItems.layoutManager = lm
            rvItems.setRecycledViewPool(pool)
            rvItems.adapter = carouselAdapter
        }

        fun bind(section: HomeSection) {
            tvTitle.text = section.title
            btnPlayAll.visibility = if (section.songs.isNotEmpty()) View.VISIBLE else View.GONE
            btnPlayAll.setOnClickListener {
                if (section.songs.isNotEmpty()) onSongClick(section.songs, 0)
            }
            val items = ArrayList<CarouselItem>(section.songs.size + section.cards.size)
            section.songs.forEachIndexed { idx, song ->
                items.add(CarouselItem.Song(song, idx))
            }
            section.cards.forEach { card ->
                items.add(CarouselItem.Card(card))
            }
            carouselAdapter.submitList(items)
        }
    }

    private class CarouselAdapter(
        private val onSongClick: (List<SongItem>, Int) -> Unit,
        private val onCollectionClick: (BrowseCardItem) -> Unit
    ) : ListAdapter<CarouselItem, CarouselAdapter.CardVH>(CAROUSEL_DIFF) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CardVH {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_carousel_card, parent, false)
            return CardVH(view)
        }

        override fun onBindViewHolder(holder: CardVH, position: Int) {
            val item = getItem(position)
            holder.itemView.setOnClickListener {
                when (item) {
                    is CarouselItem.Song -> onSongClick(listOf(item.song), 0)
                    is CarouselItem.Card -> onCollectionClick(item.card)
                }
            }
            when (item) {
                is CarouselItem.Song -> {
                    holder.tvTitle.text = item.song.title
                    holder.tvSubtitle.text = item.song.artist
                    holder.ivThumb.load(item.song.thumbnailUrl) {
                        size(240, 240)
                        crossfade(false)
                        transformations(RoundedCornersTransformation(18f))
                        placeholder(R.drawable.bg_rounded)
                        error(R.drawable.bg_rounded)
                    }
                }
                is CarouselItem.Card -> {
                    val card = item.card
                    holder.tvTitle.text = card.title
                    holder.tvSubtitle.text = card.subtitle.ifBlank {
                        when {
                            card.isArtist -> "Artist"
                            card.isAlbum -> "Album"
                            else -> "Playlist"
                        }
                    }
                    holder.ivThumb.load(card.thumbnailUrl) {
                        size(240, 240)
                        crossfade(false)
                        if (card.isArtist) {
                            transformations(CircleCropTransformation())
                        } else {
                            transformations(RoundedCornersTransformation(18f))
                        }
                        placeholder(R.drawable.bg_rounded)
                        error(R.drawable.bg_rounded)
                    }
                }
            }
        }

        class CardVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val ivThumb: ImageView = itemView.findViewById(R.id.ivCardThumb)
            val tvTitle: TextView = itemView.findViewById(R.id.tvCardTitle)
            val tvSubtitle: TextView = itemView.findViewById(R.id.tvCardSubtitle)
        }

        companion object {
            private val CAROUSEL_DIFF = object : DiffUtil.ItemCallback<CarouselItem>() {
                override fun areItemsTheSame(oldItem: CarouselItem, newItem: CarouselItem): Boolean =
                    when {
                    oldItem is CarouselItem.Song && newItem is CarouselItem.Song ->
                        oldItem.idx == newItem.idx && oldItem.song.videoId == newItem.song.videoId
                        oldItem is CarouselItem.Card && newItem is CarouselItem.Card ->
                            oldItem.card.browseId == newItem.card.browseId
                        else -> false
                    }

                override fun areContentsTheSame(oldItem: CarouselItem, newItem: CarouselItem): Boolean =
                    oldItem == newItem
            }
        }
    }

    companion object {
        private const val TYPE_SPEED_DIAL = 0
        private const val TYPE_SECTION = 1
        private const val TYPE_FOOTER = 2

        // Titles are not unique in YouTube Music (for example repeated mixes or shelves
        // from continuation pages). Include actual contents so RecyclerView never binds
        // a click from one shelf to the neighboring shelf that happens to share a title.
        private fun sectionIdentity(section: HomeSection): String = buildString {
            append(section.title)
            append('|')
            section.songs.forEach { append(it.videoId).append(',') }
            append('|')
            section.cards.forEach { append(it.browseId).append(',') }
        }

        private val DIFF = object : DiffUtil.ItemCallback<HomeFeedRow>() {
            override fun areItemsTheSame(oldItem: HomeFeedRow, newItem: HomeFeedRow): Boolean =
                when {
                    oldItem is HomeFeedRow.SpeedDial && newItem is HomeFeedRow.SpeedDial -> true
                    oldItem is HomeFeedRow.LoadingFooter && newItem is HomeFeedRow.LoadingFooter -> true
                    oldItem is HomeFeedRow.Section && newItem is HomeFeedRow.Section ->
                        sectionIdentity(oldItem.section) == sectionIdentity(newItem.section)
                    else -> false
                }

            override fun areContentsTheSame(oldItem: HomeFeedRow, newItem: HomeFeedRow): Boolean =
                oldItem == newItem
        }
    }
}

// ---- 5. Metrolist-Style Library Adapter (Grid + List + Smart Gradient Cards + DiffUtil) ----

enum class SmartLibraryId { LIKED, CACHED, TOP_100, HISTORY }

sealed class LibraryItem {
    data class SmartCard(
        val id: SmartLibraryId,
        val title: String,
        val subtitle: String,
        @DrawableRes val gradientRes: Int,
        @DrawableRes val iconRes: Int
    ) : LibraryItem()

    data class Collection(val card: BrowseCardItem) : LibraryItem()
    data class Song(val song: SongItem, val isFavorite: Boolean) : LibraryItem()
}

class LibraryAdapter(
    private val onSmartCardClick: (SmartLibraryId) -> Unit,
    private val onCollectionClick: (BrowseCardItem) -> Unit,
    private val onSongClick: (List<SongItem>, Int) -> Unit,
    private val onFavoriteClick: (SongItem) -> Unit
) : ListAdapter<LibraryItem, RecyclerView.ViewHolder>(DIFF) {

    var isGridMode: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                notifyItemRangeChanged(0, itemCount)
            }
        }

    fun isFullSpan(position: Int): Boolean =
        !isGridMode || currentList.getOrNull(position) is LibraryItem.Song

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is LibraryItem.Song -> TYPE_SONG
        is LibraryItem.SmartCard, is LibraryItem.Collection ->
            if (isGridMode) TYPE_CARD_GRID else TYPE_CARD_LIST
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_SONG -> SongAdapter.SongViewHolder(
                itemView = inflater.inflate(R.layout.item_song, parent, false),
                onPositionClick = { pos ->
                    val songsOnly = currentList.filterIsInstance<LibraryItem.Song>().map { it.song }
                    val clicked = (currentList.getOrNull(pos) as? LibraryItem.Song)?.song ?: return@SongViewHolder
                    val idx = songsOnly.indexOfFirst { it.videoId == clicked.videoId }.coerceAtLeast(0)
                    onSongClick(songsOnly, idx)
                },
                onFavPositionClick = { pos ->
                    val song = (currentList.getOrNull(pos) as? LibraryItem.Song)?.song ?: return@SongViewHolder
                    onFavoriteClick(song)
                }
            )
            TYPE_CARD_GRID -> GridCardVH(
                inflater.inflate(R.layout.item_library_grid_card, parent, false)
            ) { pos ->
                when (val item = currentList.getOrNull(pos)) {
                    is LibraryItem.SmartCard -> onSmartCardClick(item.id)
                    is LibraryItem.Collection -> onCollectionClick(item.card)
                    else -> Unit
                }
            }
            else -> ListCardVH(
                inflater.inflate(R.layout.item_library_smart_row, parent, false)
            ) { pos ->
                when (val item = currentList.getOrNull(pos)) {
                    is LibraryItem.SmartCard -> onSmartCardClick(item.id)
                    is LibraryItem.Collection -> onCollectionClick(item.card)
                    else -> Unit
                }
            }
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position)) {
            is LibraryItem.Song -> (holder as SongAdapter.SongViewHolder).bind(item.song, item.isFavorite)
            is LibraryItem.SmartCard -> {
                if (holder is GridCardVH) holder.bindSmart(item) else (holder as ListCardVH).bindSmart(item)
            }
            is LibraryItem.Collection -> {
                if (holder is GridCardVH) holder.bindCollection(item.card) else (holder as ListCardVH).bindCollection(item.card)
            }
        }
    }

    private class GridCardVH(itemView: View, onClick: (Int) -> Unit) : RecyclerView.ViewHolder(itemView) {
        private val visualContainer: FrameLayout = itemView.findViewById(R.id.cardVisualContainer)
        private val ivArt: ImageView = itemView.findViewById(R.id.ivGridArt)
        private val ivSmartIcon: ImageView = itemView.findViewById(R.id.ivGridSmartIcon)
        private val tvTitle: TextView = itemView.findViewById(R.id.tvGridTitle)
        private val tvSubtitle: TextView = itemView.findViewById(R.id.tvGridSubtitle)

        init {
            itemView.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onClick(pos)
            }
        }

        fun bindSmart(item: LibraryItem.SmartCard) {
            visualContainer.setBackgroundResource(item.gradientRes)
            ivArt.visibility = View.GONE
            ivSmartIcon.visibility = View.VISIBLE
            ivSmartIcon.setImageResource(item.iconRes)
            tvTitle.text = item.title
            tvSubtitle.text = item.subtitle
        }

        fun bindCollection(card: BrowseCardItem) {
            visualContainer.setBackgroundResource(if (card.isArtist) android.R.color.transparent else R.drawable.bg_rounded)
            ivSmartIcon.visibility = View.GONE
            ivArt.visibility = View.VISIBLE
            tvTitle.text = card.title
            tvSubtitle.text = card.subtitle.ifBlank {
                when {
                    card.isArtist -> "Artist"
                    card.isAlbum -> "Album"
                    else -> "Playlist"
                }
            }
            ivArt.load(card.thumbnailUrl) {
                size(220, 220)
                crossfade(false)
                if (card.isArtist) {
                    transformations(CircleCropTransformation())
                } else {
                    transformations(RoundedCornersTransformation(18f))
                }
                placeholder(R.drawable.bg_rounded)
                error(R.drawable.bg_rounded)
            }
        }
    }

    private class ListCardVH(itemView: View, onClick: (Int) -> Unit) : RecyclerView.ViewHolder(itemView) {
        private val visualContainer: FrameLayout = itemView.findViewById(R.id.rowVisualContainer)
        private val ivArt: ImageView = itemView.findViewById(R.id.ivRowArt)
        private val ivSmartIcon: ImageView = itemView.findViewById(R.id.ivRowSmartIcon)
        private val tvTitle: TextView = itemView.findViewById(R.id.tvRowTitle)
        private val tvSubtitle: TextView = itemView.findViewById(R.id.tvRowSubtitle)

        init {
            itemView.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onClick(pos)
            }
        }

        fun bindSmart(item: LibraryItem.SmartCard) {
            visualContainer.setBackgroundResource(item.gradientRes)
            ivArt.visibility = View.GONE
            ivSmartIcon.visibility = View.VISIBLE
            ivSmartIcon.setImageResource(item.iconRes)
            tvTitle.text = item.title
            tvSubtitle.text = item.subtitle
        }

        fun bindCollection(card: BrowseCardItem) {
            visualContainer.setBackgroundResource(if (card.isArtist) android.R.color.transparent else R.drawable.bg_rounded)
            ivSmartIcon.visibility = View.GONE
            ivArt.visibility = View.VISIBLE
            tvTitle.text = card.title
            tvSubtitle.text = card.subtitle.ifBlank {
                when {
                    card.isArtist -> "Artist"
                    card.isAlbum -> "Album"
                    else -> "Playlist"
                }
            }
            ivArt.load(card.thumbnailUrl) {
                size(144, 144)
                crossfade(false)
                if (card.isArtist) {
                    transformations(CircleCropTransformation())
                } else {
                    transformations(RoundedCornersTransformation(14f))
                }
                placeholder(R.drawable.bg_rounded)
                error(R.drawable.bg_rounded)
            }
        }
    }

    companion object {
        private const val TYPE_CARD_GRID = 0
        private const val TYPE_CARD_LIST = 1
        private const val TYPE_SONG = 2

        private val DIFF = object : DiffUtil.ItemCallback<LibraryItem>() {
            override fun areItemsTheSame(oldItem: LibraryItem, newItem: LibraryItem): Boolean =
                when {
                    oldItem is LibraryItem.SmartCard && newItem is LibraryItem.SmartCard -> oldItem.id == newItem.id
                    oldItem is LibraryItem.Collection && newItem is LibraryItem.Collection ->
                        oldItem.card.browseId == newItem.card.browseId
                    oldItem is LibraryItem.Song && newItem is LibraryItem.Song ->
                        oldItem.song.videoId == newItem.song.videoId
                    else -> false
                }

            override fun areContentsTheSame(oldItem: LibraryItem, newItem: LibraryItem): Boolean =
                oldItem == newItem
        }
    }
}

// ---- 6. Explore grid (New releases / Moods / Genres / Decades) ----

/** Flattened Explore rows so one RecyclerView can mix headers, tiles and artwork. */
sealed class ExploreRow {
    data class Header(val title: String) : ExploreRow()
    data class Hero(val card: ExploreCard) : ExploreRow()
    data class Tile(val card: ExploreCard) : ExploreRow()
    data class Art(val card: ExploreCard, val queue: List<SongItem> = emptyList()) : ExploreRow()
}

/**
 * Two-column grid that mirrors YouTube Music's Explore tab: shelf titles spanning both columns,
 * coloured mood/genre tiles and square artwork cards. Tile colours are derived from the title, so
 * "Chill" keeps the same hue across refreshes and the grid stays balanced no matter how many
 * categories YouTube publishes.
 */
class ExploreAdapter(
    /** The second argument is every playable card in the same shelf, so a tap can start a queue. */
    private val onClick: (ExploreCard, List<SongItem>) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var rows: List<ExploreRow> = emptyList()

    fun submit(shelves: List<ExploreShelf>, heroes: List<ExploreCard> = emptyList()) {
        val out = ArrayList<ExploreRow>(shelves.sumOf { it.cards.size + 1 } + heroes.size)
        if (heroes.isNotEmpty()) {
            heroes.forEach { out.add(ExploreRow.Hero(it)) }
        }
        shelves.forEach { shelf ->
            if (shelf.cards.isEmpty()) return@forEach
            out.add(ExploreRow.Header(shelf.title))
            val playable = shelf.cards.mapNotNull { it.toSongItem() }
            shelf.cards.forEach { card ->
                val asTile = card.kind == ExploreKind.CATEGORY || card.thumbnailUrl.isNullOrBlank()
                if (asTile) out.add(ExploreRow.Tile(card)) else out.add(ExploreRow.Art(card, playable))
            }
        }
        rows = out
        notifyDataSetChanged()
    }

    fun spanAt(position: Int): Int = if (rows.getOrNull(position) is ExploreRow.Header) 2 else 1

    override fun getItemCount(): Int = rows.size

    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is ExploreRow.Header -> TYPE_HEADER
        is ExploreRow.Hero -> TYPE_HERO
        is ExploreRow.Tile -> TYPE_TILE
        is ExploreRow.Art -> TYPE_ART
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_HEADER -> HeaderVH(inflater.inflate(R.layout.item_explore_header, parent, false))
            TYPE_HERO -> HeroVH(inflater.inflate(R.layout.item_explore_hero, parent, false))
            TYPE_TILE -> TileVH(inflater.inflate(R.layout.item_explore_tile, parent, false))
            else -> ArtVH(inflater.inflate(R.layout.item_explore_art, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val density = holder.itemView.resources.displayMetrics.density
        when (val row = rows[position]) {
            is ExploreRow.Header -> (holder as HeaderVH).title.text = row.title
            is ExploreRow.Hero -> {
                val h = holder as HeroVH
                h.label.text = row.card.title
                h.icon.setImageResource(heroIcon(row.card))
                h.itemView.setOnClickListener { onClick(row.card, emptyList()) }
            }
            is ExploreRow.Tile -> {
                val h = holder as TileVH
                h.title.text = row.card.title
                val hash = stableHash(row.card.title)
                h.root.background = tileBackground(hash, 20f * density)
                h.art.seed = hash
                h.root.setOnClickListener { onClick(row.card, emptyList()) }
            }
            is ExploreRow.Art -> {
                val h = holder as ArtVH
                h.title.text = row.card.title
                val card = row.card
                h.sub.text = card.subtitle.ifBlank {
                    when (card.kind) {
                        ExploreKind.ALBUM -> "Album"
                        ExploreKind.PLAYLIST -> "Playlist"
                        ExploreKind.ARTIST -> "Artist"
                        ExploreKind.VIDEO -> "Video"
                        ExploreKind.SONG -> "Song"
                        ExploreKind.CATEGORY -> ""
                    }
                }
                h.sub.visibility = if (h.sub.text.isNullOrBlank()) View.GONE else View.VISIBLE
                h.art.load(card.thumbnailUrl) {
                    size(320, 320)
                    crossfade(true)
                    transformations(RoundedCornersTransformation(16f))
                    placeholder(R.drawable.bg_rounded)
                    error(R.drawable.bg_rounded)
                }
                h.itemView.setOnClickListener { onClick(card, row.queue) }
            }
        }
    }

    private fun heroIcon(card: ExploreCard): Int = when {
        card.title.contains("chart", ignoreCase = true) -> R.drawable.ic_trending
        card.title.contains("radio", ignoreCase = true) -> R.drawable.ic_queue
        card.title.contains("video", ignoreCase = true) -> R.drawable.ic_play
        else -> R.drawable.ic_music_note
    }

    private fun stableHash(text: String): Int {
        var hash = 0
        text.lowercase().forEach { hash = (hash * 31 + it.code) and 0x7FFFFFFF }
        return hash
    }

    private fun tileBackground(hash: Int, radius: Float): GradientDrawable {
        val hue = (hash % 360).toFloat()
        val top = Color.HSVToColor(floatArrayOf(hue, 0.50f, 0.62f))
        val bottom = Color.HSVToColor(floatArrayOf((hue + 8f) % 360f, 0.58f, 0.46f))
        return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(top, bottom)
        ).apply { cornerRadius = radius }
    }

    class HeaderVH(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.tvExploreShelfTitle)
    }

    class HeroVH(view: View) : RecyclerView.ViewHolder(view) {
        val icon: ImageView = view.findViewById(R.id.ivExploreHeroIcon)
        val label: TextView = view.findViewById(R.id.tvExploreHeroLabel)
    }

    class TileVH(view: View) : RecyclerView.ViewHolder(view) {
        val root: View = view.findViewById(R.id.tileRoot)
        val title: TextView = view.findViewById(R.id.tvExploreTileTitle)
        val art: ExploreTileArt = view.findViewById(R.id.vExploreTileArt)
    }

    class ArtVH(view: View) : RecyclerView.ViewHolder(view) {
        val art: SquareImageView = view.findViewById(R.id.ivExploreArt)
        val title: TextView = view.findViewById(R.id.tvExploreArtTitle)
        val sub: TextView = view.findViewById(R.id.tvExploreArtSub)
    }

    companion object {
        private const val TYPE_HEADER = 0
        private const val TYPE_HERO = 1
        private const val TYPE_TILE = 2
        private const val TYPE_ART = 3
    }
}
