package com.sonicpulse.music.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.ColorUtils
import androidx.media3.common.PlaybackParameters
import androidx.media3.session.MediaController
import coil.load
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.sonicpulse.music.R
import com.sonicpulse.music.data.BlockedStore
import com.sonicpulse.music.data.SearchFilterType
import com.sonicpulse.music.data.SearchResultItem
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.data.SongLinks
import com.sonicpulse.music.data.SonicPulseEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The player's ⋮ sheet: volume, three large actions, then grouped rows, in the card style of
 * Metrolist and tinted from the current artwork.
 */
class PlayerMenu(
    private val activity: AppCompatActivity,
    private val song: SongItem,
    private val controller: MediaController,
    private val surface: Int,
    private val accent: Int,
    private val scope: CoroutineScope,
    private val downloadLabel: String,
    private val host: Host
) {
    interface Host {
        fun startRadio()
        fun addToPlaylist()
        fun share()
        fun songDetails()
        fun download()
        fun sleepTimer()
        fun soundStudio()
        fun videoQuality()
        fun upNext()
    }

    private val sheet = BottomSheetDialog(activity)
    private val card = ColorUtils.blendARGB(surface, Color.WHITE, 0.07f)
    private val tile = ColorUtils.blendARGB(surface, accent, 0.24f)
    private val muted = 0xB3FFFFFF.toInt()
    private var links = SongLinks(artistName = song.artist.substringBefore(" • "))
    private lateinit var artistSubtitle: TextView
    private lateinit var albumRow: View
    private lateinit var albumSubtitle: TextView

    fun show() {
        val list = column().apply { setPadding(dp(16), dp(10), dp(16), dp(28)) }
        list.addView(View(activity).apply { background = rounded(0x55FFFFFF, 3f) },
            LinearLayout.LayoutParams(dp(40), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        header(list)
        volume(list)
        actions(list)

        group(list) {
            artistSubtitle = row(it, R.drawable.ic_account, "View artist", links.artistName) { openArtist() }.second
            val album = row(it, R.drawable.ic_library, "View album", " ") {
                links.albumId?.let { id -> open(id, links.albumName) }
            }
            albumRow = album.first
            albumSubtitle = album.second
            albumRow.visibility = View.GONE
            row(it, R.drawable.ic_lyrics, "Song details", null) { host.songDetails() }
        }
        group(list) {
            row(it, R.drawable.ic_download, downloadLabel, null) { host.download() }
            val disliked = BlockedStore.isDisliked(song.videoId)
            row(it, R.drawable.ic_close, if (disliked) "Remove dislike" else "Dislike song", null) { dislike(!disliked) }
            val blocked = BlockedStore.isArtistBlocked(song.artist)
            row(it, R.drawable.ic_delete, if (blocked) "Unblock artist" else "Block artist", links.artistName) {
                block(!blocked)
            }
        }
        group(list) {
            row(it, R.drawable.ic_tune, "Equalizer & effects", null) { host.soundStudio() }
            row(it, R.drawable.ic_trending, "Tempo and pitch", null) { tempoAndPitch() }
            row(it, R.drawable.ic_timer, "Sleep timer", null) { host.sleepTimer() }
            row(it, R.drawable.ic_music_video, "Video quality", null) { host.videoQuality() }
            row(it, R.drawable.ic_queue, "Up next", null) { host.upNext() }
        }
        present(sheet, list)

        // Artist and album ids arrive a moment after the sheet opens.
        scope.launch {
            val found = runCatching { SonicPulseEngine.getSongLinks(song.videoId) }.getOrNull() ?: return@launch
            links = found.copy(artistName = found.artistName.ifBlank { links.artistName })
            artistSubtitle.text = links.artistName
            if (links.albumId != null) {
                albumSubtitle.text = links.albumName
                albumRow.visibility = View.VISIBLE
            }
        }
    }

    // ---- Actions ----

    private fun openArtist() {
        links.artistId?.let { return open(it, links.artistName) }
        scope.launch {
            val match = runCatching {
                SonicPulseEngine.search(links.artistName, SearchFilterType.ARTISTS)
                    .filterIsInstance<SearchResultItem.Collection>().firstOrNull { it.card.isArtist }?.card
            }.getOrNull()
            if (match != null) open(match.browseId, match.title) else toast("Artist page not found")
        }
    }

    private fun open(browseId: String, title: String) {
        activity.startActivity(ArtistActivity.intent(activity, browseId, title))
    }

    private fun dislike(disliked: Boolean) {
        BlockedStore.setDisliked(song.videoId, disliked)
        scope.launch { SonicPulseEngine.syncDislikeToYouTube(song.videoId, disliked) }
        toast(if (disliked) "Disliked" else "Dislike removed")
        if (disliked && controller.hasNextMediaItem()) controller.seekToNextMediaItem()
    }

    private fun block(blocked: Boolean) {
        BlockedStore.setArtistBlocked(song.artist, blocked)
        toast(if (blocked) "${links.artistName} blocked" else "${links.artistName} unblocked")
        if (blocked && controller.hasNextMediaItem()) controller.seekToNextMediaItem()
    }

    private fun tempoAndPitch() {
        val dialog = BottomSheetDialog(activity)
        val list = column().apply { setPadding(dp(20), dp(20), dp(20), dp(32)) }
        var speed = controller.playbackParameters.speed
        var semitones = (12 * kotlin.math.log2(controller.playbackParameters.pitch)).roundToInt()
        fun apply() {
            controller.playbackParameters = PlaybackParameters(speed, 2f.pow(semitones / 12f))
        }
        val speedLabel = text("", 16f, Color.WHITE, true)
        val pitchLabel = text("", 16f, Color.WHITE, true)
        fun render() {
            speedLabel.text = "Tempo  %.2f×".format(speed)
            pitchLabel.text = "Pitch  %+d semitones".format(semitones)
        }
        val speedBar = slider(30, ((speed - 0.5f) / 0.05f).roundToInt()) {
            speed = 0.5f + it * 0.05f
            render()
            apply()
        }
        val pitchBar = slider(24, semitones + 12) {
            semitones = it - 12
            render()
            apply()
        }
        render()
        list.addView(speedLabel)
        list.addView(speedBar, spaced(8))
        list.addView(pitchLabel, spaced(18))
        list.addView(pitchBar, spaced(8))
        list.addView(text("Reset", 15f, accent, true).apply {
            gravity = Gravity.CENTER
            background = rounded(card, 24f)
            setOnClickListener {
                speedBar.progress = 10
                pitchBar.progress = 12
                speed = 1f
                semitones = 0
                render()
                apply()
            }
        }, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(20) })
        present(dialog, list)
    }

    // ---- Layout ----

    private fun header(list: LinearLayout) {
        list.addView(LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(activity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = rounded(card, 12f)
                clipToOutline = true
                load(song.thumbnailUrl)
            }, dp(58), dp(58))
            addView(column().apply {
                addView(text(song.title, 17f, Color.WHITE, true))
                addView(text(song.artist, 13f, muted, false))
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(14) })
        }, spaced(16))
    }

    private fun volume(list: LinearLayout) {
        val audio = activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val percent = text("", 15f, muted, true)
        fun label(value: Int) {
            percent.text = "${value * 100 / max.coerceAtLeast(1)}%"
        }
        val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        label(current)
        list.addView(column().apply {
            background = rounded(card, 26f)
            setPadding(dp(18), dp(16), dp(18), dp(16))
            addView(text("Volume", 16f, Color.WHITE, true))
            addView(LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(slider(max, current) {
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, it, 0)
                    label(it)
                }, LinearLayout.LayoutParams(0, dp(40), 1f))
                addView(percent, LinearLayout.LayoutParams(dp(52), -2))
            }, spaced(8))
        }, spaced(16))
    }

    private fun actions(list: LinearLayout) {
        val row = LinearLayout(activity)
        fun action(icon: Int, label: String, left: Float, right: Float, run: () -> Unit) {
            row.addView(column().apply {
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(tile)
                    val l = dp(left.toInt()).toFloat()
                    val r = dp(right.toInt()).toFloat()
                    cornerRadii = floatArrayOf(l, l, r, r, r, r, l, l)
                }
                addView(icon(icon), dp(26), dp(26))
                addView(text(label, 13f, Color.WHITE, true).apply { gravity = Gravity.CENTER }, spaced(8))
                setOnClickListener {
                    sheet.dismiss()
                    run()
                }
            }, LinearLayout.LayoutParams(0, dp(86), 1f).apply { marginEnd = dp(2) })
        }
        action(R.drawable.ic_trending, "Start radio", 28f, 6f) { host.startRadio() }
        action(R.drawable.ic_add, "Add to playlist", 6f, 6f) { host.addToPlaylist() }
        action(R.drawable.ic_share, "Share", 6f, 28f) { host.share() }
        list.addView(row, spaced(12))
    }

    private fun group(list: LinearLayout, build: (LinearLayout) -> Unit) {
        val group = column().apply {
            background = rounded(card, 26f)
            clipToOutline = true
        }
        build(group)
        list.addView(group, spaced(12))
    }

    private fun row(group: LinearLayout, icon: Int, title: String, subtitle: String?, run: () -> Unit): Pair<View, TextView> {
        val detail = text(subtitle.orEmpty(), 13f, muted, false)
        val row = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(58)
            setPadding(dp(20), dp(8), dp(16), dp(8))
            addView(icon(icon), dp(23), dp(23))
            addView(column().apply {
                addView(text(title, 15.5f, Color.WHITE, true))
                if (subtitle != null) addView(detail)
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(18) })
            setOnClickListener {
                sheet.dismiss()
                run()
            }
        }
        if (group.childCount > 0) {
            group.addView(View(activity).apply { setBackgroundColor(surface) }, -1, dp(2))
        }
        group.addView(row, -1, -2)
        return row to detail
    }

    private fun present(dialog: BottomSheetDialog, content: View) {
        val frame = ScrollView(activity).apply {
            background = GradientDrawable().apply {
                val r = dp(30).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setColor(surface)
            }
            addView(content)
        }
        dialog.setContentView(frame)
        (frame.parent as? View)?.setBackgroundColor(Color.TRANSPARENT)
        dialog.behavior.skipCollapsed = true
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.show()
    }

    private fun slider(maximum: Int, value: Int, changed: (Int) -> Unit) = SeekBar(activity).apply {
        max = maximum
        progress = value
        progressTintList = ColorStateList.valueOf(accent)
        thumbTintList = ColorStateList.valueOf(accent)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) changed(progress)
            }
            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            override fun onStopTrackingTouch(bar: SeekBar) = Unit
        })
    }

    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

    private fun icon(res: Int) = ImageView(activity).apply {
        setImageResource(res)
        setColorFilter(Color.WHITE)
    }

    private fun text(value: String, size: Float, color: Int, bold: Boolean) = TextView(activity).apply {
        text = value
        textSize = size
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun rounded(color: Int, radius: Float) = GradientDrawable().apply {
        cornerRadius = radius * activity.resources.displayMetrics.density
        setColor(color)
    }

    private fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()

    private fun spaced(top: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
}
