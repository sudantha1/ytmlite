package com.sonicpulse.music.player

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import com.sonicpulse.music.data.AccountPrefs
import com.sonicpulse.music.data.DownloadState
import com.sonicpulse.music.data.DownloadStore
import com.sonicpulse.music.data.DownloadTask
import com.sonicpulse.music.data.NetworkClient
import com.sonicpulse.music.data.ResolvedAudioStream
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.data.SonicPulseEngine
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Request

/**
 * Reads an already-downloaded audio file as a seekable media source.
 *
 * [DirectAudioCache] keeps its copies as plain files in the app cache dir, which is exactly why they can
 * be read with RandomAccessFile — and exactly why they are not downloads: the OS is allowed to delete
 * that directory at any time, and the LRU budget evicts it. A downloaded track instead lives in the
 * user's Music folder, reached through a MediaStore uri on API 29+, so this opens the descriptor MediaStore
 * hands back and seeks through it. MediaStore audio rows are ordinary files on the same volume, so the
 * descriptor is seekable, which is what makes a downloaded song scrubbable rather than play-once.
 *
 * Same interface as the cache's own source, so SonicPulseDataSource treats both paths identically.
 */
class DownloadedMediaSource(
    private val context: Context,
    private val uri: Uri
) : SeekableMediaSource {

    private val lock = Any()
    private var file: RandomAccessFile? = null
    private var descriptor: android.os.ParcelFileDescriptor? = null

    @Volatile
    private var closed = false

    override val streamFailure: Throwable? = null

    override val mediaSize: Long by lazy { openSize() }

    private fun openSize(): Long {
        if (uri.scheme == "file") {
            val path = uri.path ?: return 0L
            val raf = RandomAccessFile(File(path), "r")
            file = raf
            return raf.length()
        }
        val pfd = context.contentResolver.openAssetFileDescriptor(uri, "r") ?: return 0L
        descriptor = pfd
        val raf = RandomAccessFile(pfd.parcelFileDescriptor.fileDescriptor, "r")
        file = raf
        return if (pfd.length >= 0L) pfd.length else raf.length()
    }

    override fun readAtMediaPosition(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        if (closed || length == 0 || position >= mediaSize) return -1
        synchronized(lock) {
            if (closed) return -1
            val raf = file ?: return -1
            return try {
                raf.seek(position)
                raf.read(buffer, offset, minOf(length.toLong(), mediaSize - position).toInt())
            } catch (_: Throwable) {
                -1
            }
        }
    }

    override fun seekToMediaPosition(position: Long): Long =
        position.coerceIn(0L, mediaSize)

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            runCatching { file?.close() }
            runCatching { descriptor?.close() }
            file = null
            descriptor = null
        }
    }
}

/**
 * The download engine: a small queue that turns a song into a real file in the user's Music folder.
 *
 * Design notes, because the interesting parts are all in the corners:
 *
 * **Only progressive streams can be saved.** The resolver happily hands back SABR or HLS playlists,
 * which are segmented/encrypted rather than one fetchable object, so writing them would produce garbage.
 * [resolveProgressiveStream] walks the quality ladder looking for a stream that is a plain file and
 * fails the task with a readable reason when there is none.
 *
 * **Resume happens over HTTP, not over the file.** A partial download lives in the app's own external
 * files dir and is continued with `Range: bytes=<n>-`. Staging there (rather than straight into MediaStore)
 * is deliberate: a truncated file in the user's Music folder is worse than an invisible one in the app's
 * directory, and a Range request against a real file is trivial to offset. The public copy is written
 * only once, complete, at the end.
 *
 * **Size comes from the server when the server is willing.** `contentLengthBytes`, then the total from a
 * `Content-Range` header, then bitrate x duration as an estimate — and when it falls to the estimate, the
 * task is marked as such so the UI prints "~48 MB · about 12 min left" instead of presenting a guess as a
 * measurement. Percentages are then explicitly approximate rather than quietly wrong.
 *
 * **Speed is measured over a sliding window**, not since the start: averaging over the whole file hides
 * both stalls and recoveries, and a rate that disagrees with what the progress bar is doing reads as
 * broken. A four-second window tracks the actual feel of the transfer.
 *
 * **Progress is kept out of SQLite.** Rows are written on state changes and roughly every two percent;
 * the per-second churn lives in [liveProgress] and in the StateFlow the UI collects.
 */
object DownloadEngine {

    private const val MAX_CONCURRENT = 2
    private const val PROGRESS_MS = 400L
    private const val SPEED_WINDOW_MS = 4_000L
    private const val DB_SAVE_STEP = 0.02
    private const val READ_BUFFER = 64 * 1024
    private const val MAX_ATTEMPTS = 4

    private lateinit var app: Context
    private val store: DownloadStore by lazy { DownloadStore.get(app) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val lock = Any()
    private val running = HashSet<String>()
    private val waiting = ArrayDeque<String>()
    private val activeCalls = HashMap<String, Call>()
    private val pausedByUser = HashSet<String>()

    // Read by the UI thread on every refresh while the transfer thread writes it, so it is concurrent
    // rather than a plain HashMap: a resize racing a read can hang a HashMap outright.
    private val liveProgress = java.util.concurrent.ConcurrentHashMap<String, Live>()

    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())

    /** Everything the Downloads UI shows, live. */
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    private class Live(
        var done: Long = 0L,
        var total: Long = 0L,
        var speed: Long = 0L,
        var eta: Long = -1L,
        var estimated: Boolean = false,
        var windowStartMs: Long = 0L,
        var windowStartBytes: Long = 0L,
        var lastSaveFraction: Double = 0.0
    )

    fun init(context: Context) {
        app = context.applicationContext
        // A download that was running when the process died stays paused rather than silently
        // restarting: the user may be on mobile data, and resuming is one tap.
        runCatching {
            store.all().filter { it.state == DownloadState.RUNNING }.forEach {
                store.setState(it.videoId, DownloadState.PAUSED)
            }
        }
        refresh()
    }

    // ------------------------------------------------------------------ public API

    /** Queues a track. Returns false when it is already downloaded or already queued. */
    fun enqueue(song: SongItem, album: String = ""): Boolean {
        val videoId = song.videoId
        if (!::app.isInitialized) return false
        val existing = store.find(videoId)
        if (existing?.state == DownloadState.DONE) return false
        if (existing != null && existing.isInFlight) return false
        val estimated = if (song.durationSec > 0L) estimateBytes(song.durationSec) else 0L
        if (!store.enqueue(song, album, estimated)) return false
        DownloadNotifier.ensureChannel(app)
        DownloadService.start(app)
        refresh()
        synchronized(lock) { waiting.addLast(videoId) }
        pump()
        return true
    }

    fun pause(videoId: String) {
        synchronized(lock) {
            pausedByUser.add(videoId)
            activeCalls[videoId]?.cancel()
            waiting.remove(videoId)
        }
        store.setState(videoId, DownloadState.PAUSED)
        refresh()
    }

    fun resume(videoId: String) {
        synchronized(lock) { pausedByUser.remove(videoId) }
        store.setState(videoId, DownloadState.QUEUED)
        DownloadService.start(app)
        refresh()
        synchronized(lock) { waiting.addLast(videoId) }
        pump()
    }

    fun retry(videoId: String) {
        // A failed transfer usually means an expired URL or a dead connection, and the staging file is
        // still valid, so retrying resumes rather than starting over.
        synchronized(lock) { pausedByUser.remove(videoId) }
        store.setState(videoId, DownloadState.QUEUED)
        DownloadService.start(app)
        refresh()
        synchronized(lock) { waiting.addLast(videoId) }
        pump()
    }

    /** Cancels and deletes everything on disk for this task. */
    fun cancel(videoId: String) {
        val task = store.find(videoId) ?: return
        synchronized(lock) {
            pausedByUser.add(videoId)
            activeCalls[videoId]?.cancel()
            activeCalls.remove(videoId)
            waiting.remove(videoId)
            liveProgress.remove(videoId)
            running.remove(videoId)
        }
        store.deleteEverywhere(task)
        DownloadNotifier.dismissIfIdle(app)
        refresh()
        pump()
    }

    fun pauseAll() {
        store.all().filter { it.isInFlight }.forEach { pause(it.videoId) }
    }

    fun resumeAll() {
        store.all().filter { it.state == DownloadState.PAUSED || it.state == DownloadState.FAILED }
            .forEach { resume(it.videoId) }
    }

    fun removeDownload(videoId: String) = cancel(videoId)

    /** Any download can be resumed from its staging file, so the byte count stays visible in the UI. */
    fun stagedBytes(videoId: String): Long = runCatching {
        store.stagingDir().listFiles()?.filter { it.name.startsWith(videoId) }?.sumOf { it.length() } ?: 0L
    }.getOrDefault(0L)

    // ------------------------------------------------------------------ queue

    private fun pump() {
        val toStart = ArrayList<String>()
        synchronized(lock) {
            while (running.size < MAX_CONCURRENT && waiting.isNotEmpty()) {
                val next = waiting.removeFirst() ?: break
                if (store.find(next)?.state == DownloadState.DONE) continue
                running.add(next)
                toStart.add(next)
            }
        }
        toStart.forEach { scope.launch { transfer(it) } }
    }

    private fun releaseSlot(videoId: String) {
        synchronized(lock) {
            running.remove(videoId)
            activeCalls.remove(videoId)
        }
        pump()
    }

    private fun refresh() {
        val rows = store.all().map { task ->
            val live = liveProgress[task.videoId] ?: return@map task
            task.copy(
                doneBytes = if (live.done > task.doneBytes) live.done else task.doneBytes,
                totalBytes = if (task.totalBytes > 0L) task.totalBytes else live.total,
                speedBps = live.speed,
                etaSec = live.eta,
                sizeIsEstimated = live.estimated
            )
        }
        _tasks.value = rows
        DownloadNotifier.update(app, rows)
    }

    // ------------------------------------------------------------------ transfer

    private fun transfer(videoId: String) {
        var attempts = 0
        try {
            while (attempts < MAX_ATTEMPTS) {
                attempts++
                val outcome = runAttempt(videoId, attempts)
                if (outcome == AttemptOutcome.DONE || outcome == AttemptOutcome.STOPPED) return
            }
            store.setState(videoId, DownloadState.FAILED, "Transfer stopped before the file was complete")
        } catch (e: Throwable) {
            // A cancelled call is a pause, not a failure: cancelling is exactly how pause stops the read.
            if (pausedByUserLocked(videoId) || e is java.io.InterruptedIOException) {
                store.setState(videoId, DownloadState.PAUSED)
            } else {
                store.setState(
                    videoId,
                    DownloadState.FAILED,
                    e.message?.take(140) ?: e.javaClass.simpleName
                )
            }
        } finally {
            synchronized(lock) { liveProgress.remove(videoId) }
            releaseSlot(videoId)
            refresh()
        }
    }

    private enum class AttemptOutcome { DONE, STOPPED, INCOMPLETE }

    private fun pausedByUserLocked(videoId: String): Boolean =
        synchronized(lock) { pausedByUser.contains(videoId) }

    private fun runAttempt(videoId: String, attempt: Int): AttemptOutcome {
        val task = store.find(videoId) ?: return AttemptOutcome.STOPPED
        store.setState(videoId, DownloadState.RUNNING)
        refresh()

        val resolution = resolveProgressiveStream(videoId)
        if (resolution.stream == null) {
            val unreachable = resolution.reason != null
            store.setState(
                videoId, DownloadState.FAILED,
                resolution.reason
                    ?: "This stream can only be delivered in pieces, so it cannot be saved as a file"
            )
            // An offline resolver will succeed on the next attempt; a segmented stream never will.
            return if (unreachable) AttemptOutcome.INCOMPLETE else AttemptOutcome.DONE
        }
        val stream = resolution.stream

        val extension = extensionFor(stream.mimeType)
        val mime = canonicalMime(stream.mimeType, extension)
        val staged = File(store.stagingDir(), "$videoId$extension")
        val declared = stream.contentLengthBytes ?: 0L
        val estimatedTotal = if (declared > 0L) declared
        else if (stream.durationSeconds != null && stream.bitrate != null && stream.durationSeconds > 0L)
            (stream.bitrate.toLong() / 8L) * stream.durationSeconds
        else estimateBytes(task.durationSec)
        val sizeIsEstimated = declared <= 0L

        store.saveStreamInfo(videoId, mime, if (sizeIsEstimated) 0L else declared, sizeIsEstimated)

        // Resume offset: everything already on disk is asked for again with a Range request.
        var offset = if (staged.isFile) staged.length() else 0L
        if (declared > 0L && offset >= declared) offset = 0L // a stale partial from a different stream
        val live = synchronized(lock) {
            liveProgress.getOrPut(videoId) { Live() }.also {
                it.done = offset
                it.total = if (declared > 0L) declared else estimatedTotal
                it.estimated = sizeIsEstimated
                it.windowStartMs = System.currentTimeMillis()
                it.windowStartBytes = offset
            }
        }

        val request = Request.Builder()
            .url(stream.url)
            .apply {
                stream.headers.forEach { (key, value) -> header(key, value) }
                // Identity encoding, or a transparent gzip would make the byte counts meaningless.
                header("Accept-Encoding", "identity")
                if (offset > 0L) header("Range", "bytes=$offset-")
            }
            .build()

        val call = NetworkClient.directMediaHttpClient.newCall(request)
        synchronized(lock) { activeCalls[videoId] = call }

        call.execute().use { response ->
            if (!response.isSuccessful && response.code != 206) {
                val code = response.code
                store.setState(videoId, DownloadState.FAILED, "Server replied $code")
                // An expired or forbidden URL will not change by retrying; a rate limit, a timeout or a
                // range the server refuses (416, after the file grew past the recorded length) will.
                return if (code == 408 || code == 416 || code == 429 || code >= 500) {
                    AttemptOutcome.INCOMPLETE
                } else {
                    AttemptOutcome.DONE
                }
            }
            val status = response.code
            if (status == 200 && offset > 0L) {
                // No range support: the only correct move is to start the file again, not to append a
                // whole copy onto the head of a partial one.
                offset = 0L
                live.done = 0L
            }
            val bodyLen = response.body?.contentLength() ?: -1L
            val servedTotal = when {
                status == 206 -> contentRangeTotal(response.header("Content-Range"))
                    ?: (declared.takeIf { it > 0L } ?: if (bodyLen > 0L) offset + bodyLen else 0L)
                else -> if (bodyLen > 0L) bodyLen else declared
            }
            if (servedTotal > 0L) {
                live.total = servedTotal
                live.estimated = false
                store.saveStreamInfo(videoId, mime, servedTotal, false)
            }
            val body = response.body ?: run {
                store.setState(videoId, DownloadState.FAILED, "Empty response")
                return AttemptOutcome.DONE
            }
            val source = body.byteStream()
            val sink = java.io.BufferedOutputStream(
                java.io.FileOutputStream(staged, offset > 0L), READ_BUFFER
            )
            val buffer = ByteArray(READ_BUFFER)
            var written = offset
            var lastRefresh = System.currentTimeMillis()
            try {
                while (true) {
                    val read = source.read(buffer)
                    if (read < 0) break
                    sink.write(buffer, 0, read)
                    written += read
                    val now = System.currentTimeMillis()
                    if (live.windowStartMs == 0L || now - live.windowStartMs >= SPEED_WINDOW_MS) {
                        // Close the window, fold its rate into a smoothed value, then restart it. Measuring
                        // per read would show nothing but socket jitter; averaging since the start of the
                        // file would hide a stall. A four-second window with smoothing tracks what the
                        // progress bar is actually doing without twitching.
                        val windowMs = now - live.windowStartMs
                        if (windowMs > 0L && live.windowStartBytes >= 0L) {
                            val instant = ((written - live.windowStartBytes) * 1000L) / windowMs
                            live.speed = if (live.speed <= 0L) instant
                            else (live.speed * 5L + instant * 3L) / 8L
                        }
                        live.windowStartMs = now
                        live.windowStartBytes = written
                    }
                    live.eta = if (live.total > 0L && live.speed > 0L) {
                        ((live.total - written) / live.speed).coerceAtLeast(0L)
                    } else {
                        -1L
                    }
                    live.done = written
                    val fraction = if (live.total > 0L) written.toDouble() / live.total.toDouble() else 0.0
                    if (now - lastRefresh >= PROGRESS_MS) {
                        lastRefresh = now
                        refresh()
                    }
                    if (fraction - live.lastSaveFraction >= DB_SAVE_STEP ||
                        (live.total > 0L && fraction >= 0.999)
                    ) {
                        live.lastSaveFraction = fraction
                        store.saveProgress(videoId, written, live.total, live.estimated)
                    }
                }
                sink.flush()
            } finally {
                runCatching { sink.close() }
            }
            if (live.total > 0L && written < live.total) return AttemptOutcome.INCOMPLETE
        }

        val finalSize = staged.length()
        if (!publish(videoId, task, mime, extension, staged, finalSize)) return AttemptOutcome.DONE
        runCatching { staged.delete() }
        DownloadNotifier.completed(app, task.title, task.artist)
        refresh()
        return AttemptOutcome.DONE
    }

    /**
     * Streams only complete files. The resolver returns one object with a known length for progressive
     * formats; SABR and HLS are segmented, and downloading them would need a re-muxer, not a fetch.
     */
    private class Resolution(val stream: ResolvedAudioStream?, val reason: String? = null)

    private suspend fun resolveProgressiveStream(videoId: String): Resolution {
        val order = listOf(
            runCatching { AccountPrefs.audioQuality }.getOrDefault(com.metrolist.innertubex.extraction.AudioQuality.HIGH),
            com.metrolist.innertubex.extraction.AudioQuality.HIGH,
            com.metrolist.innertubex.extraction.AudioQuality.MP4,
            com.metrolist.innertubex.extraction.AudioQuality.LOW
        )
        var resolutionReason: String? = null
        for (quality in order.distinct()) {
            val result = runCatching {
                SonicPulseEngine.streamResolver.resolve(
                    videoId = videoId,
                    forceRefresh = true,
                    audioQuality = quality
                )
            }
            val stream = result.getOrNull()
            if (stream == null) {
                if (resolutionReason == null) {
                    resolutionReason = result.exceptionOrNull()?.message?.take(120) ?: "Could not reach the stream"
                }
                continue
            }
            if (stream.isSabr || stream.isHls) continue // segmented: not a file that can be saved
            if (stream.url.isNotBlank()) return Resolution(stream)
        }
        // "No progressive format" is a real answer, and it must not be reported as a network problem.
        if (resolutionReason != null) return Resolution(null, "Could not reach the stream: $resolutionReason")
        return Resolution(null, null)
    }

    private fun estimateBytes(durationSec: Long): Long {
        // AAC 256k-ish, which is what the high-quality path returns; used only as an estimate.
        if (durationSec <= 0L) return 0L
        return (32_000L * durationSec)
    }

    private fun extensionFor(mimeType: String?): String = when {
        mimeType == null -> ".m4a"
        mimeType.contains("mpeg", true) && !mimeType.contains("mpegurl", true) -> ".mp3"
        mimeType.contains("mp4", true) || mimeType.contains("m4a", true) || mimeType.contains("aac", true) -> ".m4a"
        mimeType.contains("opus", true) -> ".opus"
        mimeType.contains("webm", true) -> ".webm"
        else -> ".m4a"
    }

    private fun canonicalMime(mimeType: String?, extension: String): String =
        mimeType?.substringBefore(';')?.trim()?.takeIf { it.contains('/') }
            ?: when (extension) {
                ".mp3" -> "audio/mpeg"
                ".opus" -> "audio/opus"
                ".webm" -> "audio/webm"
                else -> "audio/mp4"
            }

    /** "bytes 100-999/50000" -> 50000 */
    private fun contentRangeTotal(header: String?): Long? {
        val afterSlash = header?.substringAfterLast('/', "")?.trim()?.toLongOrNull() ?: return null
        return afterSlash.takeIf { it > 0L }
    }

    // ------------------------------------------------------------------ publishing

    /**
     * Copies the finished file into the user's Music/SonicPulse folder and records where it went.
     *
     * API 29+ goes through MediaStore, which needs no storage permission and puts the file where other
     * players and the Files app already look; the row is created as pending, written, then un-pended so a
     * half-written copy can never be indexed. Below 29 the file is written straight into the public
     * directory and handed to the media scanner.
     *
     * MP3 gets an ID3v2 tag with the cover embedded, because that is the one container where artwork
     * travels with the file to other apps. MP4 and Opus already carry their own metadata and are left
     * alone rather than having tags written where no reader expects them.
     */
    private fun publish(
        videoId: String,
        task: DownloadTask,
        mime: String,
        extension: String,
        staged: File,
        sizeBytes: Long
    ): Boolean {
        val display = safeDisplayName(task, extension)
        val cover = runCatching { fetchArtBytes(task.artUrl) }.getOrNull()
        val payload = if (extension == ".mp3" && cover != null) {
            runCatching { Id3Tagger.withCover(staged, task, cover) }.getOrNull() ?: staged
        } else {
            staged
        }
        val stored: String? = try {
            if (Build.VERSION.SDK_INT >= 29) publishThroughMediaStore(display, mime, task, payload)
            else publishToPublicDir(display, payload)
        } catch (e: Throwable) {
            store.setState(
                videoId, DownloadState.FAILED,
                if (e is SecurityException) "Storage permission denied — allow it to save files"
                else e.message?.take(140) ?: "Could not write the file"
            )
            null
        }
        if (payload !== staged) runCatching { payload.delete() }
        if (stored == null) return false
        // file_name stays the staging name so cleanup can always find the bytes, even if the display
        // title had to be altered for the filesystem.
        store.markDone(videoId, stored, "$videoId$extension", sizeBytes)
        return true
    }

    private fun publishThroughMediaStore(
        display: String,
        mime: String,
        task: DownloadTask,
        payload: File
    ): String? {
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, display)
            put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mime)
            put(
                android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_MUSIC + "/" + DownloadStore.PUBLISHED_FOLDER
            )
            put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
            put(android.provider.MediaStore.Audio.Media.TITLE, task.title)
            put(android.provider.MediaStore.Audio.Media.ARTIST, task.artist)
            if (task.album.isNotBlank()) put(android.provider.MediaStore.Audio.Media.ALBUM, task.album)
            put(android.provider.MediaStore.Audio.Media.DURATION, task.durationSec * 1000L)
            put(android.provider.MediaStore.Audio.Media.IS_MUSIC, 1)
        }
        val resolver = app.contentResolver
        val uri = resolver.insert(android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            ?: return null
        val copied = runCatching {
            val out = resolver.openOutputStream(uri) ?: return@runCatching false
            out.use { payload.inputStream().buffered().use { input -> input.copyTo(it, 128 * 1024) } }
            true
        }.getOrDefault(false)
        if (!copied) {
            runCatching { resolver.delete(uri, null, null) }
            return null
        }
        values.clear()
        values.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0)
        runCatching { resolver.update(uri, values, null, null) }
        return uri.toString()
    }

    /** Pre-Q behaviour: write into the public folder directly, then tell the media scanner about it. */
    private fun publishToPublicDir(display: String, payload: File): String? = runCatching {
        val target = File(publicDirLegacy(), display)
        payload.copyTo(target, overwrite = true)
        scanIntoMediaLibrary(target)
        Uri.fromFile(target).toString()
    }.getOrNull()

    private fun publicDirLegacy(): File {
        val music = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
        val dir = File(music, DownloadStore.PUBLISHED_FOLDER)
        if (!dir.isDirectory) dir.mkdirs()
        return dir
    }

    private fun safeDisplayName(task: DownloadTask, extension: String): String {
        val raw = listOf(task.artist, task.title).filter { it.isNotBlank() }.joinToString(" - ")
            .ifBlank { task.videoId }
        val cleaned = raw.replace(Regex("[\\/:*?\"<>|\n\r\t]"), " ")
            .replace(Regex(" {2,}"), " ").trim()
        return (cleaned.take(120).ifBlank { task.videoId }) + extension
    }

    private fun scanIntoMediaLibrary(file: File) {
        runCatching {
            app.sendBroadcast(
                android.content.Intent(
                    android.content.Intent.ACTION_MEDIA_SCANNER_SCAN_FILE,
                    Uri.fromFile(file)
                )
            )
        }
    }

    private fun fetchArtBytes(artUrl: String?): ByteArray? {
        if (artUrl.isNullOrBlank()) return null
        return runCatching {
            NetworkClient.sharedOkHttpClient.newCall(Request.Builder().url(artUrl).build())
                .execute().use { response ->
                    if (!response.isSuccessful) null
                    else response.body?.bytes()?.takeIf { it.size in 1..(4 * 1024 * 1024) }
                }
        }.getOrNull()
    }

    // ------------------------------------------------------------------ local playback

    /** The address of a finished download, for SonicPulseDataSource to short-circuit to. */
    fun localUriFor(videoId: String): Uri? {
        val task = store.find(videoId) ?: return null
        if (task.state != DownloadState.DONE) return null
        task.contentUri?.let { raw ->
            val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return@let
            if (raw.startsWith("content://")) return uri
            val path = uri.path
            if (path != null && File(path).isFile) return uri
        }
        task.fileName?.let { name ->
            val file = File(store.stagingDir(), name)
            if (file.isFile) return Uri.fromFile(file)
        }
        return null
    }

    fun isAvailable(videoId: String): Boolean = store.isDownloaded(videoId)
}
