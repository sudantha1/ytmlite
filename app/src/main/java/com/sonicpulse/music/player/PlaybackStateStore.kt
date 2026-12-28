package com.sonicpulse.music.player

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import com.sonicpulse.music.data.NetworkClient
import com.sonicpulse.music.data.SongItem
import kotlinx.serialization.Serializable
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Everything needed to rebuild the Up Next queue after the process died (swipe-away, force
 * stop, LMK, crash, OTA reboot): the tracks, which one was playing, and the exact millisecond.
 */
@Serializable
data class PlaybackSnapshot(
    val items: List<SongItem>,
    val index: Int,
    val positionMs: Long,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    val shuffleEnabled: Boolean = false,
    val savedAtMs: Long = 0L
) {
    val ageMs: Long get() = (System.currentTimeMillis() - savedAtMs).coerceAtLeast(0L)

    fun songAt(index: Int = this.index): SongItem? = items.getOrNull(index)
}

/**
 * In-memory mirror of the live queue plus a small JSON file in filesDir.
 *
 * Why not Media3's `PlayerPersistence`? It needs the `media3-database`/session state bundles
 * and would not survive `force-stop` on the API level we target without a saved URI per item.
 * This store only writes a few KB and is throttled so the playback ticker never hits the disk
 * more than ~once every 2 s.
 */
object PlaybackStateStore {

    private const val TAG = "PlaybackStateStore"
    private const val FILE_NAME = "playback_queue.json"
    private const val MAX_PERSISTED_ITEMS = 120
    private const val LEAD_ITEMS = 10
    private const val MIN_DISK_WRITE_MS = 2_000L

    /** Snapshots older than this are stale enough to forget (keeps the resume card honest). */
    const val SNAPSHOT_TTL_MS = 14L * 24L * 60L * 60L * 1000L

    @Volatile
    private var cached: PlaybackSnapshot? = null

    @Volatile
    private var loadedFromDisk = false

    private val lastDiskWriteMs = AtomicLong(0L)

    /** Latest known state without touching the disk (same process as PlaybackService). */
    val current: PlaybackSnapshot? get() = cached

    private fun storeFile(context: Context): File =
        File(context.applicationContext.filesDir, FILE_NAME)

    /**
     * Blocking read of the persisted queue. Memoised: the UI and the service share one process,
     * so whoever gets there first fills the in-memory copy for everyone.
     */
    fun load(context: Context): PlaybackSnapshot? {
        if (loadedFromDisk) return cached
        synchronized(this) {
            if (loadedFromDisk) return cached
            val fromDisk = runCatching {
                val file = storeFile(context)
                if (!file.isFile) return@runCatching null
                NetworkClient.sharedJson.decodeFromString(PlaybackSnapshot.serializer(), file.readText())
            }.getOrNull()?.takeIf { it.items.isNotEmpty() && it.ageMs < SNAPSHOT_TTL_MS }

            // A live capture always wins over a cold read (the player is the source of truth).
            if (fromDisk != null && cached == null) cached = fromDisk
            loadedFromDisk = true
        }
        return cached
    }

    /** Mirror the live player into memory. Cheap — safe to call from a ticker on the main thread. */
    fun capture(
        items: List<SongItem>,
        index: Int,
        positionMs: Long,
        repeatMode: Int,
        shuffleEnabled: Boolean
    ): PlaybackSnapshot? {
        if (items.isEmpty()) return null
        val safeIndex = index.coerceIn(0, items.size - 1)
        val kept: List<SongItem>
        val keptIndex: Int
        if (items.size > MAX_PERSISTED_ITEMS) {
            // Keep a little history before the current track so "Previous" still works, then a
            // long enough tail that the restored queue never runs dry immediately.
            val provisionalStart = (safeIndex - LEAD_ITEMS).coerceAtLeast(0)
            val end = (provisionalStart + MAX_PERSISTED_ITEMS).coerceAtMost(items.size)
            val start = (end - MAX_PERSISTED_ITEMS).coerceAtLeast(0)
            kept = items.subList(start, end).toList()
            keptIndex = (safeIndex - start).coerceIn(0, kept.size - 1)
        } else {
            kept = items
            keptIndex = safeIndex
        }
        val snapshot = PlaybackSnapshot(
            items = kept,
            index = keptIndex,
            positionMs = positionMs.coerceAtLeast(0L),
            repeatMode = repeatMode,
            shuffleEnabled = shuffleEnabled,
            savedAtMs = System.currentTimeMillis()
        )
        cached = snapshot
        return snapshot
    }

    fun capture(player: Player): PlaybackSnapshot? {
        val count = player.mediaItemCount
        if (count == 0) return null
        val items = ArrayList<SongItem>(count)
        for (i in 0 until count) items.add(player.getMediaItemAt(i).toSongItem())
        return capture(
            items = items,
            index = player.currentMediaItemIndex,
            positionMs = player.currentPosition,
            repeatMode = player.repeatMode,
            shuffleEnabled = player.shuffleModeEnabled
        )
    }

    /** Only the position moved; reuse the captured item list without rebuilding it. */
    fun updateProgress(index: Int, positionMs: Long): PlaybackSnapshot? {
        val existing = cached ?: return null
        val safeIndex = index.coerceIn(0, existing.items.size - 1)
        val updated = existing.copy(
            index = safeIndex,
            positionMs = positionMs.coerceAtLeast(0L),
            savedAtMs = System.currentTimeMillis()
        )
        cached = updated
        return updated
    }

    /** True when a write is worth doing right now (throttles the playback ticker). */
    fun dueForDiskWrite(): Boolean =
        System.currentTimeMillis() - lastDiskWriteMs.get() >= MIN_DISK_WRITE_MS

    /** Blocking write. Always call from a worker thread. */
    fun writeSnapshot(context: Context, snapshot: PlaybackSnapshot) {
        lastDiskWriteMs.set(System.currentTimeMillis())
        loadedFromDisk = true
        runCatching {
            val text = NetworkClient.sharedJson.encodeToString(PlaybackSnapshot.serializer(), snapshot)
            val file = storeFile(context)
            val tmp = File(file.parentFile, "$FILE_NAME.tmp")
            tmp.writeText(text)
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) {
                file.writeText(text)
                tmp.delete()
            }
        }.onFailure { Log.w(TAG, "Could not persist queue: ${it.localizedMessage}") }
    }

    fun clear(context: Context) {
        cached = null
        loadedFromDisk = true
        runCatching { storeFile(context).delete() }
    }

    /**
     * Resume position to hand the player on cold start. Clamps out-of-range values so a stale
     * snapshot can never seek past the end of the track it points at.
     */
    fun resumePositionMs(snapshot: PlaybackSnapshot): Long {
        val song = snapshot.songAt() ?: return 0L
        val position = snapshot.positionMs.coerceAtLeast(0L)
        val durationMs = song.durationSec * 1000L
        if (durationMs <= 0L) return position
        // Restoring within the last second just ends the track instantly — park near the tail.
        return minOf(position, (durationMs - 1_000L).coerceAtLeast(0L))
    }
}

/** Rebuild the metadata-carrying [MediaItem] the UI/player needs from a persisted [SongItem]. */
fun SongItem.toPersistedMediaItem(): MediaItem {
    val extras = android.os.Bundle().apply { putLong("durationSec", durationSec) }
    val metadata = MediaMetadata.Builder()
        .setTitle(title)
        .setArtist(artist)
        .setExtras(extras)
        .apply { thumbnailUrl?.let { setArtworkUri(Uri.parse(it)) } }
        .build()
    return MediaItem.Builder()
        .setMediaId(url)
        .setUri(url)
        .setMediaMetadata(metadata)
        .build()
}

fun MediaItem.toSongItem(): SongItem {
    val md = mediaMetadata
    val durSec = md.extras?.getLong("originDurationSec", 0L)?.takeIf { it > 0L }
        ?: md.extras?.getLong("durationSec", 0L)
        ?: 0L
    return SongItem(
        videoId = SongItem.extractVideoId(mediaId),
        title = md.title?.toString().orEmpty(),
        artist = md.artist?.toString().orEmpty().ifBlank { "YouTube Music" },
        url = SongItem.normalizeUrl(mediaId),
        thumbnailUrl = md.artworkUri?.toString(),
        durationSec = durSec
    )
}
