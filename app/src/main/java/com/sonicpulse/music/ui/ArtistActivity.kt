package com.sonicpulse.music.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import coil.load
import com.google.common.util.concurrent.ListenableFuture
import com.sonicpulse.music.R
import com.sonicpulse.music.data.ArtistPage
import com.sonicpulse.music.data.BrowseCardItem
import com.sonicpulse.music.data.HomeSection
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.data.SonicPulseEngine
import com.sonicpulse.music.player.PlaybackService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * An artist page after Metrolist's: large photo, name and audience, subscribe / radio / shuffle /
 * play, then the artist's shelves. Albums and playlists opened from it use the same screen.
 */
class ArtistActivity : AppCompatActivity() {

    companion object {
        private const val ID = "browseId"
        private const val TITLE = "title"

        fun intent(context: Context, browseId: String, title: String): Intent =
            Intent(context, ArtistActivity::class.java).putExtra(ID, browseId).putExtra(TITLE, title)
    }

    private val pageColor = 0xFF121212.toInt()
    private lateinit var content: LinearLayout
    private lateinit var miniBar: LinearLayout
    private lateinit var miniArt: ImageView
    private lateinit var miniTitle: TextView
    private lateinit var miniArtist: TextView
    private lateinit var miniPlay: ImageView
    private var future: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = renderMiniBar()
    }

    private val browseId get() = intent.getStringExtra(ID).orEmpty()
    private val pageTitle get() = intent.getStringExtra(TITLE).orEmpty()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = FrameLayout(this).apply { setBackgroundColor(pageColor) }
        content = column().apply { setPadding(0, 0, 0, dp(140)) }
        root.addView(ScrollView(this).apply { addView(content) }, -1, -1)
        val back = backButton(this) { finish() }
        back.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0x88000000.toInt())
        }
        root.addView(back, FrameLayout.LayoutParams(dp(46), dp(46)).apply { setMargins(dp(12), dp(12), 0, 0) })
        miniBar = buildMiniBar()
        val miniParams = FrameLayout.LayoutParams(-1, dp(66), Gravity.BOTTOM).apply {
            setMargins(dp(14), 0, dp(14), dp(14))
        }
        root.addView(miniBar, miniParams)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            (back.layoutParams as FrameLayout.LayoutParams).topMargin = bars.top + dp(8)
            back.requestLayout()
            miniParams.bottomMargin = bars.bottom + dp(10)
            miniBar.requestLayout()
            insets
        }
        setContentView(root)
        load()
    }

    override fun onStart() {
        super.onStart()
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        future = MediaController.Builder(this, token).buildAsync().also { pending ->
            pending.addListener({
                controller = runCatching { pending.get() }.getOrNull()
                controller?.addListener(listener)
                renderMiniBar()
            }, mainExecutor)
        }
    }

    override fun onStop() {
        controller?.removeListener(listener)
        controller = null
        future?.let { MediaController.releaseFuture(it) }
        super.onStop()
    }

    // ---- Loading ----

    private fun load() {
        content.removeAllViews()
        content.addView(ProgressBar(this), LinearLayout.LayoutParams(dp(44), dp(44)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(220)
        })
        lifecycleScope.launch {
            try {
                if (browseId.startsWith("UC")) {
                    showArtist(SonicPulseEngine.getArtist(browseId))
                } else if (browseId.startsWith("FEmusic_")) {
                    showSections(SonicPulseEngine.getBrowsePage(browseId))
                } else {
                    showCollection(SonicPulseEngine.getCollectionSongs(browseId))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                content.removeAllViews()
                content.addView(label("${e.localizedMessage ?: "Could not load"}\nTap to retry", 15f, 0xB3FFFFFF.toInt(), false, 3).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(24), dp(220), dp(24), dp(40))
                    setOnClickListener { load() }
                })
            }
        }
    }

    private fun hero(image: String?, title: String, lines: List<String>) {
        content.removeAllViews()
        val height = resources.displayMetrics.widthPixels
        content.addView(FrameLayout(this).apply {
            addView(ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                load(image)
            }, -1, -1)
            addView(View(context).apply {
                this.background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(Color.TRANSPARENT, pageColor)
                )
            }, FrameLayout.LayoutParams(-1, height / 3, Gravity.BOTTOM))
        }, -1, height)
        content.addView(label(title, 30f, Color.WHITE, true, 2).apply { setPadding(dp(22), 0, dp(22), 0) })
        lines.filter { it.isNotBlank() }.forEach {
            content.addView(label(it, 14f, 0xB3FFFFFF.toInt(), false, 1).apply { setPadding(dp(22), dp(4), dp(22), 0) })
        }
    }

    private fun showArtist(page: ArtistPage) {
        val listeners = page.monthlyListeners
        hero(
            page.imageUrl?.replace(Regex("=w\\d+-h\\d+.*$"), "=w1080-h1080"),
            page.name.ifBlank { pageTitle },
            listOf(page.subscribers, listeners)
        )
        val buttons = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        var subscribed = page.subscribed
        val subscribe = pill(if (subscribed) "Subscribed" else "Subscribe", tint(0.16f), Color.WHITE)
        subscribe.setOnClickListener {
            lifecycleScope.launch {
                if (SonicPulseEngine.setSubscribed(page.channelId, !subscribed)) {
                    subscribed = !subscribed
                    subscribe.text = if (subscribed) "Subscribed" else "Subscribe"
                } else {
                    toast("Sign in to subscribe")
                }
            }
        }
        buttons.addView(subscribe, LinearLayout.LayoutParams(-2, dp(48)))
        buttons.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val songs = page.sections.firstOrNull { it.songs.isNotEmpty() }?.songs.orEmpty()
        buttons.addView(round(R.drawable.ic_trending, tint(0.16f), Color.WHITE, "Radio") {
            playRemote(page.radioPlaylistId, songs)
        }, LinearLayout.LayoutParams(dp(50), dp(50)))
        buttons.addView(round(R.drawable.ic_shuffle, tint(0.16f), Color.WHITE, "Shuffle") {
            playRemote(page.playPlaylistId, songs.shuffled())
        }, LinearLayout.LayoutParams(dp(50), dp(50)).apply { marginStart = dp(6) })
        buttons.addView(round(R.drawable.ic_play, color(R.color.accent_pulse), color(R.color.accent_on_pill), "Play") {
            play(songs, 0)
        }, LinearLayout.LayoutParams(dp(86), dp(50)).apply { marginStart = dp(6) })
        content.addView(buttons, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(22), dp(16), dp(22), dp(8)) })

        page.sections.forEach(::section)
        if (page.about.isNotBlank()) {
            heading("About", null)
            val about = label(page.about, 14f, 0xCCFFFFFF.toInt(), false, 5).apply {
                background = rounded(tint(0.08f), 22)
                setPadding(dp(18), dp(16), dp(18), dp(16))
                setOnClickListener { maxLines = if (maxLines == 5) Int.MAX_VALUE else 5 }
            }
            content.addView(about, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(16), 0, dp(16), 0) })
        }
    }

    private var downloadWatcher: kotlinx.coroutines.Job? = null

    private fun showCollection(songs: List<SongItem>) {
        hero(songs.firstOrNull()?.thumbnailUrl, pageTitle, listOf("${songs.size} songs"))
        val buttons = LinearLayout(this).apply { gravity = Gravity.CENTER }
        buttons.addView(round(R.drawable.ic_shuffle, tint(0.16f), Color.WHITE, "Shuffle") {
            play(songs.shuffled(), 0)
        }, LinearLayout.LayoutParams(dp(60), dp(50)))
        buttons.addView(round(R.drawable.ic_play, color(R.color.accent_pulse), color(R.color.accent_on_pill), "Play") {
            play(songs, 0)
        }, LinearLayout.LayoutParams(dp(110), dp(50)).apply { marginStart = dp(8) })
        content.addView(buttons, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(16), 0, dp(10)) })
        if (songs.isNotEmpty()) {
            val download = pill("Download", tint(0.16f), Color.WHITE)
            download.compoundDrawablePadding = dp(8)
            content.addView(download, LinearLayout.LayoutParams(-2, dp(48)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            })
            downloadWatcher?.cancel()
            downloadWatcher = CollectionDownload.attach(this, lifecycleScope, download, songs) {
                SonicPulseEngine.getAllCollectionSongs(browseId)
            }
        }
        val rows = column()
        var all = songs
        var loadedAll = false
        val field = android.widget.EditText(this).apply {
            hint = "Search in playlist"
            setTextColor(Color.WHITE)
            setHintTextColor(0x80FFFFFF.toInt())
            textSize = 14f
            maxLines = 1
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            this.background = rounded(tint(0.1f), 22)
            setPadding(dp(18), dp(11), dp(18), dp(11))
        }
        fun show() {
            val query = field.text.toString().trim()
            val found = all.filter { it.title.contains(query, true) || it.artist.contains(query, true) }
            rows.removeAllViews()
            found.indices.forEach { rows.addView(songRow(found, it)) }
        }
        field.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                show()
                if (loadedAll || s.isNullOrBlank()) return
                loadedAll = true
                lifecycleScope.launch {
                    val more = runCatching { SonicPulseEngine.getAllCollectionSongs(browseId) }.getOrNull()
                    if (more != null && more.size > all.size) {
                        all = more
                        show()
                    }
                }
            }
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        content.addView(field, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(16), 0, dp(16), dp(8)) })
        content.addView(rows, -1, -2)
        show()
    }

    private fun showSections(sections: List<HomeSection>) {
        content.removeAllViews()
        content.addView(label(pageTitle, 30f, Color.WHITE, true, 2).apply { setPadding(dp(22), dp(100), dp(22), dp(12)) })
        val only = sections.singleOrNull()
        if (only != null && only.cards.isEmpty()) {
            only.songs.indices.forEach { content.addView(songRow(only.songs, it)) }
        } else {
            sections.forEach(::section)
        }
    }

    private fun heading(title: String, more: (() -> Unit)?) {
        content.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(22), dp(20), dp(10))
            addView(label(title, 23f, color(R.color.accent_pulse), true, 2), LinearLayout.LayoutParams(0, -2, 1f))
            if (more != null) {
                addView(label("See all", 14f, color(R.color.accent_pulse), true, 1))
                setOnClickListener { more() }
            }
        })
    }

    private fun section(section: HomeSection) {
        val more = section.browseId?.let { id -> { startActivity(intent(this, id, section.title)) } }
        heading(section.title, more)
        if (section.cards.isEmpty() && section.isSongList) {
            val top = section.songs.take(5)
            top.indices.forEach { content.addView(songRow(section.songs, it)) }
            return
        }
        val strip = LinearLayout(this).apply { setPadding(dp(14), 0, dp(14), 0) }
        section.songs.forEach { song ->
            strip.addView(artCard(song.thumbnailUrl, song.title, song.artist, false) { play(listOf(song), 0) })
        }
        section.cards.forEach { card ->
            strip.addView(artCard(card.thumbnailUrl, card.title, card.subtitle, card.isArtist) { open(card) })
        }
        content.addView(android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(strip)
        })
    }

    private fun open(card: BrowseCardItem) {
        startActivity(intent(this, card.browseId, card.title))
    }

    private fun artCard(image: String?, title: String, subtitle: String, circle: Boolean, run: () -> Unit) =
        column().apply {
            val side = dp(136)
            setPadding(dp(6), 0, dp(6), 0)
            addView(ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                this.background = rounded(tint(0.1f), if (circle) 68 else 12)
                clipToOutline = true
                load(image)
            }, side, side)
            addView(label(title, 14f, Color.WHITE, true, 1).apply { setPadding(0, dp(8), 0, 0) },
                LinearLayout.LayoutParams(side, -2))
            addView(label(subtitle, 12f, 0xB3FFFFFF.toInt(), false, 1), LinearLayout.LayoutParams(side, -2))
            setOnClickListener { run() }
        }

    private fun songRow(songs: List<SongItem>, index: Int) = LinearLayout(this).apply {
        val song = songs[index]
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(66)
        setPadding(dp(20), 0, dp(12), 0)
        addView(ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            this.background = rounded(tint(0.1f), 8)
            clipToOutline = true
            load(song.thumbnailUrl)
        }, dp(50), dp(50))
        addView(column().apply {
            addView(label(song.title, 15f, Color.WHITE, true, 1))
            addView(label(song.artist, 12.5f, 0xB3FFFFFF.toInt(), false, 1))
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(14) })
        setOnClickListener { play(songs, index) }
    }

    // ---- Playback ----

    private fun playRemote(playlistId: String?, fallback: List<SongItem>) {
        if (playlistId == null) return play(fallback, 0)
        lifecycleScope.launch {
            val queue = runCatching { SonicPulseEngine.getRadioQueue(playlistId = playlistId).songs }.getOrNull()
            play(queue?.takeIf { it.isNotEmpty() } ?: fallback, 0)
        }
    }

    private fun play(songs: List<SongItem>, index: Int) {
        val player = controller ?: return toast("Player starting…")
        if (songs.isEmpty()) return toast("Nothing to play")
        val items = songs.map { song ->
            val metadata = MediaMetadata.Builder()
                .setTitle(song.title)
                .setArtist(song.artist)
                .setExtras(Bundle().apply { putLong("durationSec", song.durationSec) })
                .apply { song.thumbnailUrl?.let { setArtworkUri(Uri.parse(it)) } }
                .build()
            MediaItem.Builder().setMediaId(song.url).setUri(song.url).setMediaMetadata(metadata).build()
        }
        player.sendCustomCommand(PlaybackService.CMD_RESET_RADIO_STATE, Bundle.EMPTY)
        player.setMediaItems(items, index.coerceIn(0, items.lastIndex), 0L)
        player.prepare()
        player.play()
    }

    // ---- Mini player ----

    private fun buildMiniBar() = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        this.background = rounded(0xF2262626.toInt(), 33)
        elevation = dp(8).toFloat()
        setPadding(dp(10), 0, dp(10), 0)
        visibility = View.GONE
        miniArt = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            this.background = rounded(tint(0.1f), 23)
            clipToOutline = true
        }
        addView(miniArt, dp(46), dp(46))
        miniTitle = label("", 14f, Color.WHITE, true, 1)
        miniArtist = label("", 12f, 0xB3FFFFFF.toInt(), false, 1)
        addView(column().apply {
            addView(miniTitle)
            addView(miniArtist)
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
        miniPlay = round(R.drawable.ic_play, color(R.color.accent_pulse), color(R.color.accent_on_pill), "Play or pause") {
            controller?.let { if (it.isPlaying) it.pause() else it.play() }
        }
        addView(miniPlay, dp(44), dp(44))
        addView(round(R.drawable.ic_next, tint(0.16f), Color.WHITE, "Next") { controller?.seekToNext() },
            LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(6) })
        setOnClickListener { startActivity(Intent(this@ArtistActivity, NowPlayingActivity::class.java)) }
    }

    private fun renderMiniBar() {
        val player = controller ?: return
        val item = player.currentMediaItem
        miniBar.visibility = if (item == null) View.GONE else View.VISIBLE
        if (item == null) return
        miniTitle.text = item.mediaMetadata.title
        miniArtist.text = item.mediaMetadata.artist
        miniArt.load(item.mediaMetadata.artworkUri)
        miniPlay.setImageResource(if (player.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
    }

    // ---- Pieces ----

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun label(value: String, size: Float, color: Int, bold: Boolean, lines: Int) = TextView(this).apply {
        text = value
        textSize = size
        maxLines = lines
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun pill(value: String, fill: Int, textColor: Int) = label(value, 14f, textColor, true, 1).apply {
        gravity = Gravity.CENTER
        setPadding(dp(22), 0, dp(22), 0)
        background = rounded(fill, 24)
    }

    private fun round(icon: Int, fill: Int, tint: Int, description: String, run: () -> Unit) = ImageView(this).apply {
        setImageResource(icon)
        setColorFilter(tint)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(12), dp(12), dp(12), dp(12))
        background = rounded(fill, 25)
        contentDescription = description
        setOnClickListener { run() }
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
    }

    private fun tint(alpha: Float) = Color.argb((alpha * 255).toInt(), 255, 255, 255)

    private fun color(id: Int) = getColor(id)

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
