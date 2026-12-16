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
    private val onClick: (SongItem) -> Unit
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
        return SongViewHolder(view)
    }

    override fun onBindViewHolder(holder: SongViewHolder, position: Int) {
        holder.bind(items[position], onClick)
    }

    override fun getItemCount(): Int = items.size

    class SongViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivThumb: ImageView = itemView.findViewById(R.id.ivThumb)
        private val tvTitle: TextView = itemView.findViewById(R.id.tvTitle)
        private val tvSubtitle: TextView = itemView.findViewById(R.id.tvSubtitle)

        fun bind(song: SongItem, onClick: (SongItem) -> Unit) {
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

            itemView.setOnClickListener { onClick(song) }
        }

        private fun formatDuration(seconds: Long): String {
            if (seconds <= 0) return ""
            val mins = seconds / 60
            val secs = seconds % 60
            return "%d:%02d".format(mins, secs)
        }
    }
}
