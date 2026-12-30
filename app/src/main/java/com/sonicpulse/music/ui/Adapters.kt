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
import com.sonicpulse.music.data.HomeSection
import com.sonicpulse.music.data.SearchResultItem
import com.sonicpulse.music.data.SongItem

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
    private val metro: Boolean = false,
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
        val bg = if (metro) {
            if (item.selected) AppTint.scheme.strong else MetroSearchAdapter.CHIP
        } else if (item.selected) {
            ContextCompat.getColor(ctx, R.color.accent_pulse)
        } else {
            ContextCompat.getColor(ctx, R.color.surface_elevated)
        }
        val fg = if (metro) {
            if (item.selected) MetroSearchAdapter.ON_CORAL else MetroSearchAdapter.TEXT
        } else if (item.selected) {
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
            tvText.setTextColor(AppTint.scheme.text)
            val muted = ColorStateList.valueOf(AppTint.scheme.muted)
            ivIcon.imageTintList = muted
            btnRemove.imageTintList = muted
            btnInsert.imageTintList = muted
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

// ---- 5. Metrolist-Style Library Adapter (Grid + List + Smart Gradient Cards + DiffUtil) ----

enum class SmartLibraryId { LIKED, DOWNLOADED, CACHED, TOP_100, HISTORY }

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
