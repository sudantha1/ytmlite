package com.sonicpulse.music.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.os.Build
import android.os.Environment
import com.sonicpulse.music.player.DirectAudioCache
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Where a download is in its life. Stored as text so the table stays readable by hand. */
enum class DownloadState {
    QUEUED,
    RUNNING,
    PAUSED,
    DONE,
    FAILED;

    companion object {
        fun of(value: String?): DownloadState =
            runCatching { valueOf((value ?: "").uppercase()) }.getOrDefault(QUEUED)
    }
}

/**
 * One download, as stored and as shown in the UI.
 *
 * [totalBytes] is the size the server reports for the whole track. When the stream cannot be resolved
 * ahead of the transfer, or the server withholds Content-Length, it falls back to bitrate x duration and
 * [sizeIsEstimated] flips true — the UI then says "~48 MB" rather than lying about it, because a wrong
 * percentage is worse than an approximate one.
 */
data class DownloadTask(
    val videoId: String,
    val title: String,
    val artist: String,
    val album: String,
    val artUrl: String?,
    val durationSec: Long,
    val state: DownloadState,
    val totalBytes: Long,
    val doneBytes: Long,
    val sizeIsEstimated: Boolean,
    /** Live transfer rate in bytes/sec. Only meaningful while RUNNING, and only for the last few seconds. */
    val speedBps: Long,
    /** Seconds left at the current rate; -1 when it cannot be known yet. */
    val etaSec: Long,
    val mimeType: String?,
    val contentUri: String?,
    val fileName: String?,
    val error: String?,
    val createdAt: Long,
    val updatedAt: Long
) {
    val fraction: Float
        get() = if (totalBytes > 0L) (doneBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f

    val percent: Int get() = (fraction * 100f).toInt()

    /** Bytes still to come, or -1 when the total is unknown. */
    val remainingBytes: Long
        get() = if (totalBytes > 0L) (totalBytes - doneBytes).coerceAtLeast(0L) else -1L

    val isInFlight: Boolean
        get() = state == DownloadState.QUEUED || state == DownloadState.RUNNING

    val isFinished: Boolean get() = state == DownloadState.DONE
}

/**
 * The download index.
 *
 * Deliberately its own database rather than another table in [LibraryDatabase]: the library is user
 * metadata that syncs to and from the account, while this is transfer state — half-written lengths,
 * retry counts, a temp path — that churns several times a second while a song is coming down. Keeping
 * it separate means the churn never touches library reads, and clearing the library cannot orphan
 * downloaded files.
 *
 * Rows survive process death on purpose: a paused or interrupted download must be resumable after a
 * reboot, which is the whole point of keeping [DownloadTask.doneBytes] here instead of in memory.
 */
class DownloadStore private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    private val appContext = context.applicationContext
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE downloads (
                video_id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                artist TEXT NOT NULL,
                album TEXT,
                art_url TEXT,
                duration_sec INTEGER NOT NULL DEFAULT 0,
                state TEXT NOT NULL,
                total_bytes INTEGER NOT NULL DEFAULT 0,
                done_bytes INTEGER NOT NULL DEFAULT 0,
                size_estimated INTEGER NOT NULL DEFAULT 0,
                mime_type TEXT,
                content_uri TEXT,
                file_name TEXT,
                error TEXT,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_downloads_state ON downloads(state)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Single version so far; future columns go here with an ALTER TABLE wrapped in runCatching.
    }

    // ---------------------------------------------------------------- queries

    fun all(): List<DownloadTask> = query("SELECT * FROM downloads ORDER BY updated_at DESC")

    fun find(videoId: String): DownloadTask? =
        query("SELECT * FROM downloads WHERE video_id = ?", arrayOf(videoId)).firstOrNull()

    fun activeCount(): Int =
        query("SELECT * FROM downloads WHERE state IN ('QUEUED','RUNNING','PAUSED')").size

    fun finished(): List<DownloadTask> = query("SELECT * FROM downloads WHERE state = 'DONE' ORDER BY updated_at DESC")

    /** Total size of completed downloads, as reported by the files themselves when present. */
    fun finishedBytes(): Long = finished().sumOf { task ->
        val file = resolveFile(task)
        if (file != null && file.isFile) file.length() else if (task.totalBytes > 0L) task.totalBytes else 0L
    }

    /** Video ids that are fully downloaded — used to offer "remove" instead of "download". */
    fun finishedVideoIds(): Set<String> = finished().map { it.videoId }.toSet()

    fun isDownloaded(videoId: String): Boolean = find(videoId)?.isFinished == true

    /**
     * The readable local copy of a finished download, or null.
     *
     * Playback needs random access, and Android's RandomAccessFile has no FileDescriptor constructor, so
     * a content:// uri cannot be seeked the way a path can. Every read therefore goes through a real
     * path: the staging file when it is still there, the plain file uri below API 29, and for a MediaStore
     * row the _data column, which still names the file for rows this app created on the primary volume.
     */
    fun localFileFor(videoId: String): File? = resolveFile(find(videoId))

    private fun resolveFile(task: DownloadTask?): File? {
        if (task == null || task.state != DownloadState.DONE) return null
        task.fileName?.let { name ->
            val staged = File(stagingDir(), name)
            if (staged.isFile) return staged
        }
        val raw = task.contentUri ?: return null
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return null
        if (raw.startsWith("file://")) {
            return uri.path?.let { File(it) }?.takeIf { it.isFile }
        }
        val path = runCatching {
            appContext.contentResolver.query(
                uri,
                arrayOf(android.provider.MediaStore.MediaColumns.DATA),
                null,
                null,
                null
            )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        }.getOrNull()
        return path?.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.isFile }
    }

    /** Where the published copy lives, for the "Saved to …" line in the UI. */
    fun publicLocation(): String =
        if (Build.VERSION.SDK_INT >= 29) "Music/${PUBLISHED_FOLDER}"
        else Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
            ?.let { "$it/${PUBLISHED_FOLDER}" }
            .orEmpty()

    /**
     * Private staging area. Partial files live here so an interrupted transfer can be resumed with a
     * Range request, and so a failed publish never leaves a truncated file in the user's Music folder.
     */
    fun stagingDir(): File {
        val base = appContext.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: appContext.filesDir
        val dir = File(base, "downloads")
        if (!dir.isDirectory) dir.mkdirs()
        return dir
    }

    // ---------------------------------------------------------------- mutations

    /**
     * Registers a download request. Returns false when the track is already finished — the caller then
     * offers "remove" rather than starting a second copy.
     */
    fun enqueue(song: SongItem, album: String = "", totalBytes: Long = 0L): Boolean {
        val existing = find(song.videoId)
        if (existing?.state == DownloadState.DONE) return false
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("video_id", song.videoId)
            put("title", song.title)
            put("artist", song.artist)
            put("album", album)
            put("art_url", song.thumbnailUrl)
            put("duration_sec", song.durationSec)
            put("state", DownloadState.QUEUED.name)
            put("total_bytes", totalBytes)
            put("done_bytes", existing?.doneBytes ?: 0L)
            put("created_at", existing?.createdAt ?: now)
            put("updated_at", now)
            put("error", null as String?)
        }
        writableDatabase.insertWithOnConflict("downloads", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        notifyChanged()
        return true
    }

    fun setState(videoId: String, state: DownloadState, error: String? = null) {
        val values = ContentValues().apply {
            put("state", state.name)
            put("updated_at", System.currentTimeMillis())
            if (error != null) put("error", error)
            if (error == null) put("error", null as String?)
        }
        writableDatabase.update("downloads", values, "video_id = ?", arrayOf(videoId))
        notifyChanged()
    }

    /** Progress writes happen a few times a second, so this stays a single narrow UPDATE. */
    fun saveProgress(videoId: String, doneBytes: Long, totalBytes: Long, estimated: Boolean) {
        val values = ContentValues().apply {
            put("done_bytes", doneBytes)
            if (totalBytes > 0L) put("total_bytes", totalBytes)
            put("size_estimated", if (estimated) 1 else 0)
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.update("downloads", values, "video_id = ?", arrayOf(videoId))
    }

    fun saveStreamInfo(videoId: String, mimeType: String?, totalBytes: Long, estimated: Boolean) {
        val values = ContentValues().apply {
            put("mime_type", mimeType)
            if (totalBytes > 0L) put("total_bytes", totalBytes)
            put("size_estimated", if (estimated) 1 else 0)
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.update("downloads", values, "video_id = ?", arrayOf(videoId))
        notifyChanged()
    }

    /**
     * [note] is not an error: it carries the one honest caveat a finished row can have — that the system
     * Music app would not index the container, so the file lives inside SonicPulse's own storage instead.
     * It rides in the same column the UI already uses for explanatory text.
     */
    fun markDone(videoId: String, contentUri: String?, fileName: String?, bytes: Long, note: String? = null) {
        val values = ContentValues().apply {
            put("state", DownloadState.DONE.name)
            put("content_uri", contentUri)
            put("file_name", fileName)
            if (bytes > 0L) {
                put("total_bytes", bytes)
                put("done_bytes", bytes)
            }
            put("error", note)
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.update("downloads", values, "video_id = ?", arrayOf(videoId))
        notifyChanged()
    }

    fun remove(videoId: String) {
        writableDatabase.delete("downloads", "video_id = ?", arrayOf(videoId))
        notifyChanged()
    }

    /** Drops the row and every byte on disk: the staging file and the published MediaStore entry. */
    fun deleteEverywhere(task: DownloadTask) {
        // Every staging name a task can leave behind is swept by id prefix rather than by the one recorded
        // name: a transfer interrupted mid-export can leave the raw stream, the remuxed `.opus`/`.m4a`
        // temp file, or both, and the row only ever remembers one of them.
        runCatching {
            stagingDir().listFiles()?.filter { it.name.startsWith(task.videoId) }?.forEach { it.delete() }
        }
        runCatching {
            File(stagingDir(), task.fileName ?: "${task.videoId}.audio").delete()
        }
        task.contentUri?.let { raw ->
            val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return@let
            if (raw.startsWith("content://")) {
                runCatching { appContext.contentResolver.delete(uri, null, null) }
            } else {
                runCatching { uri.path?.let { File(it).takeIf { f -> f.isFile }?.delete() } }
            }
        }
        runCatching { DirectAudioCache.evict(task.videoId) }
        remove(task.videoId)
    }

    // ---------------------------------------------------------------- observation

    fun addListener(onChange: () -> Unit) {
        listeners.add(onChange)
    }

    fun removeListener(onChange: () -> Unit) {
        listeners.remove(onChange)
    }

    private fun notifyChanged() {
        listeners.forEach { runCatching { it() } }
    }

    private fun query(selection: String, args: Array<String>? = null): List<DownloadTask> {
        val out = ArrayList<DownloadTask>()
        runCatching {
            readableDatabase.rawQuery(selection, args).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        DownloadTask(
                            videoId = c.getString(c.getColumnIndexOrThrow("video_id")),
                            title = c.getString(c.getColumnIndexOrThrow("title")) ?: "",
                            artist = c.getString(c.getColumnIndexOrThrow("artist")) ?: "",
                            album = c.getString(c.getColumnIndexOrThrow("album")).orEmpty(),
                            artUrl = c.getString(c.getColumnIndexOrThrow("art_url")),
                            durationSec = c.getLong(c.getColumnIndexOrThrow("duration_sec")),
                            state = DownloadState.of(c.getString(c.getColumnIndexOrThrow("state"))),
                            totalBytes = c.getLong(c.getColumnIndexOrThrow("total_bytes")),
                            doneBytes = c.getLong(c.getColumnIndexOrThrow("done_bytes")),
                            sizeIsEstimated = c.getInt(c.getColumnIndexOrThrow("size_estimated")) != 0,
                            speedBps = 0L,
                            etaSec = -1L,
                            mimeType = c.getString(c.getColumnIndexOrThrow("mime_type")),
                            contentUri = c.getString(c.getColumnIndexOrThrow("content_uri")),
                            fileName = c.getString(c.getColumnIndexOrThrow("file_name")),
                            error = c.getString(c.getColumnIndexOrThrow("error")),
                            createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
                            updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at"))
                        )
                    )
                }
            }
        }
        return out
    }

    companion object {
        private const val DB_NAME = "sonicpulse_downloads.db"
        private const val DB_VERSION = 1
        const val PUBLISHED_FOLDER = "SonicPulse"

        @Volatile
        private var instance: DownloadStore? = null

        fun get(context: Context): DownloadStore =
            instance ?: synchronized(this) {
                instance ?: DownloadStore(context.applicationContext).also { instance = it }
            }
    }
}
