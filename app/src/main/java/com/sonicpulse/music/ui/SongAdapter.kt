package com.sonicpulse.music.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.sonicpulse.music.R
import com.sonicpulse.music.data.SongItem

class SongAdapter(
    private val onClick: (List<SongItem>, Int) -> Unit
) : RecyclerView.Adapter<SongAdapter.SongViewHolder>() {

    private val items = mutableListOf<SongItem>()

    fun submitList(newItems: List<SongItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SongViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_song, parent, false)
        return SongViewHolder(view) { pos ->
            onClick(items.toList(), pos)
        }
    }

    override fun onBindViewHolder(holder: SongViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    class SongViewHolder(
        itemView: View,
        private val onPositionClick: (Int) -> Unit
    ) : RecyclerView.ViewHolder(itemView) {

        private val ivThumb: ImageView = itemView.findViewById(R.id.ivThumb)
        private val tvTitle: TextView = itemView.findViewById(R.id.tvTitle)
        private val tvSubtitle: TextView = itemView.findViewById(R.id.tvSubtitle)

        init {
            itemView.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onPositionClick(pos)
                }
            }
        }

        fun bind(song: SongItem) {
            tvTitle.text = song.title
            val durationText = formatDuration(song.durationSec)
            tvSubtitle.text = if (durationText.isNotEmpty()) {
                "${song.artist} • $durationText"
            } else {
                song.artist
            }

            ivThumb.load(song.thumbnailUrl) {
                size(144, 144)
                crossfade(false)
                placeholder(R.color.surface_dark)
                error(R.color.surface_dark)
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
}
