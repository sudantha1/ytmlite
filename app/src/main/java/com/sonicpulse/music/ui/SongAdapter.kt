package com.sonicpulse.music.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.load
import coil.transform.RoundedCornersTransformation
import com.sonicpulse.music.R
import com.sonicpulse.music.data.SongItem

data class SongRowUi(
    val song: SongItem,
    val isFavorite: Boolean
)

class SongAdapter(
    private val onClick: (List<SongItem>, Int) -> Unit,
    private val onFavoriteClick: (SongItem) -> Unit
) : ListAdapter<SongRowUi, SongAdapter.SongViewHolder>(DIFF) {

    fun submitSongs(newItems: List<SongItem>, favUrls: Set<String>) {
        submitList(newItems.map { SongRowUi(it, favUrls.contains(it.url)) })
    }

    fun updateFavorites(favUrls: Set<String>) {
        val updated = currentList.map { row ->
            val fav = favUrls.contains(row.song.url)
            if (row.isFavorite == fav) row else row.copy(isFavorite = fav)
        }
        submitList(updated)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SongViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_song, parent, false)
        return SongViewHolder(
            itemView = view,
            onPositionClick = { pos ->
                val songs = currentList.map { it.song }
                if (pos in songs.indices) onClick(songs, pos)
            },
            onFavPositionClick = { pos ->
                currentList.getOrNull(pos)?.let { onFavoriteClick(it.song) }
            }
        )
    }

    override fun onBindViewHolder(holder: SongViewHolder, position: Int) {
        val row = getItem(position)
        holder.bind(row.song, row.isFavorite)
    }

    class SongViewHolder(
        itemView: View,
        private val onPositionClick: (Int) -> Unit,
        private val onFavPositionClick: (Int) -> Unit
    ) : RecyclerView.ViewHolder(itemView) {

        private val ivThumb: ImageView = itemView.findViewById(R.id.ivThumb)
        private val tvTitle: TextView = itemView.findViewById(R.id.tvTitle)
        private val tvSubtitle: TextView = itemView.findViewById(R.id.tvSubtitle)
        private val btnFav: ImageButton = itemView.findViewById(R.id.btnFav)

        init {
            itemView.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onPositionClick(pos)
            }
            btnFav.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    it.animate().scaleX(1.22f).scaleY(1.22f).setDuration(90).withEndAction {
                        it.animate().scaleX(1f).scaleY(1f).setDuration(110).start()
                    }.start()
                    onFavPositionClick(pos)
                }
            }
        }

        fun bind(song: SongItem, isFav: Boolean) {
            tvTitle.text = song.title
            val durationText = formatDuration(song.durationSec)
            tvSubtitle.text = if (durationText.isNotEmpty()) {
                "${song.artist} • $durationText"
            } else {
                song.artist
            }

            btnFav.setImageResource(
                if (isFav) R.drawable.ic_heart_filled else R.drawable.ic_heart_outline
            )

            ivThumb.load(song.thumbnailUrl) {
                size(144, 144)
                crossfade(false)
                transformations(RoundedCornersTransformation(14f))
                placeholder(R.drawable.bg_rounded)
                error(R.drawable.bg_rounded)
            }
        }

        private fun formatDuration(seconds: Long): String {
            if (seconds <= 0) return ""
            val hrs = seconds / 3600
            val mins = (seconds % 3600) / 60
            val secs = seconds % 60
            return if (hrs > 0) {
                "%d:%02d:%02d".format(hrs, mins, secs)
            } else {
                "%d:%02d".format(mins, secs)
            }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<SongRowUi>() {
            override fun areItemsTheSame(oldItem: SongRowUi, newItem: SongRowUi): Boolean =
                oldItem.song.videoId == newItem.song.videoId

            override fun areContentsTheSame(oldItem: SongRowUi, newItem: SongRowUi): Boolean =
                oldItem == newItem
        }
    }
}
