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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.Request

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
    private const val DB_SAVE_STEP = 0.02
    private const val MAX_ATTEMPTS = 4
    private const val MIN_SAVED_BYTES = 32L * 1024

    private lateinit var app: Context
    private val store: DownloadStore by lazy { DownloadStore.get(app) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val lock = Any()
    private val running = HashSet<String>()
    private val waiting = ArrayDeque<String>()
    private val activeControls = HashMap<String, DownloadControl>()
    private val pausedByUser = HashSet<String>()

    // Read by the UI thread on every refresh while the transfer thread writes it, so it is concurrent
    // rather than a plain HashMap: a resize racing a read can hang a HashMap outright.
    private val liveProgress = java.util.concurrent.ConcurrentHashMap<String, Live>()

    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())

    /** Everything the Downloads UI shows, live. */
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    /**
     * Live progress for one transfer.
     *
     * Up to four chunk threads report into the same row now, so the numbers the UI reads are volatile
     * rather than plain vars: an unsynchronised long can be read half-written, and a progress bar that
     * occasionally shows garbage is exactly the kind of thing that makes a download look broken. The save
     * timing is deliberately not volatile — a stale read there only delays a SQLite write.
     */
    private class Live {
        @Volatile var done: Long = 0L
        @Volatile var total: Long = 0L
        @Volatile var speed: Long = 0L
        @Volatile var eta: Long = -1L
        @Volatile var estimated: Boolean = false
        @Volatile var lastRefreshMs: Long = 0L
        var lastSaveFraction: Double = 0.0
    }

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

    /**
     * Pauses without discarding anything. The transfer threads wait between reads and then report PAUSED,
     * which is why this no longer cancels the socket and guesses at the cause afterwards.
     */
    fun pause(videoId: String) {
        val control = synchronized(lock) {
            pausedByUser.add(videoId)
            waiting.remove(videoId)
            activeControls[videoId]
        }
        control?.pause()
        store.setState(videoId, DownloadState.PAUSED)
        refresh()
    }

    fun resume(videoId: String) {
        val control = synchronized(lock) {
            pausedByUser.remove(videoId)
            activeControls[videoId]
        }
        control?.resume()
        store.setState(videoId, DownloadState.QUEUED)
        DownloadService.start(app)
        refresh()
        synchronized(lock) { waiting.addLast(videoId) }
        pump()
    }

    fun retry(videoId: String) {
        // A failed transfer usually means an expired link or a dead connection, and the staging file plus
        // its chunk plan are still valid, so retrying resumes from the missing chunks instead of starting
        // over — and a fresh resolve runs first, because an expired URL only a new one can fix.
        val control = synchronized(lock) {
            pausedByUser.remove(videoId)
            activeControls[videoId]
        }
        control?.resume()
        store.setState(videoId, DownloadState.QUEUED)
        DownloadService.start(app)
        refresh()
        synchronized(lock) { waiting.addLast(videoId) }
        pump()
    }

    /** Cancels and deletes everything on disk for this task. */
    fun cancel(videoId: String) {
        val task = store.find(videoId) ?: return
        val control = synchronized(lock) {
            pausedByUser.add(videoId)
            waiting.remove(videoId)
            liveProgress.remove(videoId)
            running.remove(videoId)
            activeControls.remove(videoId)
        }
        control?.cancel()
        runCatching { File(store.stagingDir(), "$videoId.parts").delete() }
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
            activeControls.remove(videoId)?.cancel()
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
                // A pause during an earlier attempt must not burn the remaining retries: the cancelled call
                // surfaces as an IOException, which would otherwise read as a broken transfer and be
                // reported as FAILED rather than PAUSED.
                if (pausedByUserLocked(videoId)) {
                    store.setState(videoId, DownloadState.PAUSED)
                    return
                }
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

        // The resolver is a suspend function and this thread already came from Dispatchers.IO, so blocking
        // here costs nothing and keeps the transfer written as ordinary sequential code.
        val resolution = runBlocking { resolveProgressiveStream(videoId) }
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

        // Anything already on disk is reused: the transfer checks the recorded chunk plan against the
        // length the server reports now and skips the chunks that are whole, so a resume after a kill or a
        // pause costs only what is actually missing.
        if (declared > 0L && staged.isFile && staged.length() >= declared) {
            // The file is already whole on disk — this attempt only has to publish it. Re-downloading here
            // would double the user's data for a task that failed at the storage step last time.
            return if (finish(videoId, task, mime, extension, staged)) {
                AttemptOutcome.DONE
            } else {
                AttemptOutcome.STOPPED
            }
        }

        val live = synchronized(lock) {
            liveProgress.getOrPut(videoId) { Live() }.also {
                it.done = if (staged.isFile) staged.length() else 0L
                it.total = if (declared > 0L) declared else estimatedTotal
                it.estimated = sizeIsEstimated
                it.lastRefreshMs = System.currentTimeMillis()
            }
        }

        // Four chunk readers share one lease counter, and the control is what pause and cancel talk to.
        // The meter inside credits only newly covered bytes, so a retried chunk cannot inflate the bar.
        val control = DownloadControl()
        synchronized(lock) { activeControls[videoId] = control }
        val result = try {
            DownloadTransfer.runInto(
                NetworkClient.directMediaHttpClient,
                stream,
                staged,
                declared,
                control
            ) { done, total, speed, eta ->
                live.done = done
                if (total > 0L) {
                    live.total = total
                    live.estimated = false
                }
                live.speed = speed
                live.eta = eta
                val fraction = if (live.total > 0L) done.toDouble() / live.total.toDouble() else 0.0
                val now = System.currentTimeMillis()
                if (now - live.lastRefreshMs >= PROGRESS_MS) {
                    live.lastRefreshMs = now
                    refresh()
                }
                if (fraction - live.lastSaveFraction >= DB_SAVE_STEP || (live.total > 0L && fraction >= 0.999)) {
                    live.lastSaveFraction = fraction
                    store.saveProgress(videoId, done, live.total, live.estimated)
                }
            }
        } finally {
            synchronized(lock) { activeControls.remove(videoId) }
        }

        // What the server actually said wins over what the resolver guessed, because a percentage measured
        // against a lie is worse than one honestly labelled as an estimate.
        if (result.totalBytes > 0L && result.totalBytes != declared) {
            live.total = result.totalBytes
            live.estimated = false
            store.saveStreamInfo(videoId, canonicalMime(result.mimeType, extension), result.totalBytes, false)
        }
        refresh()

        when (result.failure) {
            DownloadFailure.NONE -> {
                if (staged.length() < MIN_SAVED_BYTES) {
                    store.setState(videoId, DownloadState.FAILED, "What arrived was too small to be a song")
                    return AttemptOutcome.DONE
                }
            }
            // A pause is an instruction, not a failure: the bytes stay, the row stays resumable, and no
            // retry is burned on it.
            DownloadFailure.PAUSED -> {
                store.setState(videoId, DownloadState.PAUSED)
                return AttemptOutcome.STOPPED
            }
            DownloadFailure.CANCELLED -> {
                runCatching { staged.delete() }
                return AttemptOutcome.STOPPED
            }
            else -> {
                store.setState(
                    videoId,
                    DownloadState.FAILED,
                    result.message ?: describeFailure(result.failure)
                )
                return if (result.failure.isRetryable) AttemptOutcome.INCOMPLETE else AttemptOutcome.DONE
            }
        }

        // The row may have been removed while the last bytes were arriving (cancelled from the sheet or
        // the notification). Publishing then would hand the user a file they asked never to exist.
        if (store.find(videoId) == null || pausedByUserLocked(videoId)) {
            runCatching { staged.delete() }
            return AttemptOutcome.STOPPED
        }
        return if (finish(videoId, task, mime, extension, staged)) {
            AttemptOutcome.DONE
        } else {
            AttemptOutcome.STOPPED
        }
    }

    /** A plain sentence for the failures that arrive without one of their own. */
    private fun describeFailure(failure: DownloadFailure): String = when (failure) {
        DownloadFailure.STORAGE_FULL -> "Not enough free space on this phone"
        DownloadFailure.STORAGE_ACCESS -> "Storage permission denied — allow it to save files"
        DownloadFailure.SEGMENTED -> "This stream can only be delivered in pieces, so it cannot be saved as a file"
        DownloadFailure.NO_STREAM -> "Could not reach the stream"
        DownloadFailure.URL_EXPIRED -> "The stream link expired before the file finished"
        DownloadFailure.INCOMPLETE -> "Transfer stopped before the file was complete"
        DownloadFailure.NETWORK -> "The connection dropped"
        else -> "download failed"
    }

    /** Publish the staged file and close the task out. False when the row was left FAILED. */
    private fun finish(
        videoId: String,
        task: DownloadTask,
        mime: String,
        extension: String,
        staged: File
    ): Boolean {
        val finalSize = staged.length()
        if (!publish(videoId, task, mime, extension, staged, finalSize)) return false
        DownloadNotifier.completed(app, task.title, task.artist)
        refresh()
        return true
    }

    /**
     * Streams only complete files. The resolver returns one object with a known length for progressive
     * formats; SABR and HLS are segmented, and downloading them would need a re-muxer, not a fetch.
     */
    private class Resolution(val stream: ResolvedAudioStream?, val reason: String? = null)

    /**
     * Containers Android's media database will index as music.
     *
     * This list exists because of a real failure: a WebM/Opus stream downloaded perfectly, reached 100%,
     * and then `MediaStore.insert` rejected it with "Unsupported MIME type: audio/webm" — the whole
     * transfer wasted. Android's audio table knows mpeg/mp4/aac/ogg/flac/wav (and opus on newer
     * releases) but not webm, so the ladder below tries for a stream the user's own Music app can see
     * before settling for anything saveable.
     */
    private val indexableMimes = setOf(
        "audio/mp4", "audio/mpeg", "audio/mp3", "audio/aac", "audio/x-aac", "audio/aacp",
        "audio/ogg", "audio/opus", "audio/flac", "audio/wav", "audio/x-wav", "audio/amr", "audio/3gpp"
    )

    private fun isIndexable(mimeType: String?): Boolean {
        val base = mimeType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        if (base.isEmpty()) return true // unknown: judged by the extension we derive instead
        return base in indexableMimes
    }

    private suspend fun resolveProgressiveStream(videoId: String): Resolution {
        val order = listOf(
            runCatching { AccountPrefs.audioQuality }.getOrDefault(com.metrolist.innertubex.extraction.AudioQuality.HIGH),
            com.metrolist.innertubex.extraction.AudioQuality.HIGH,
            com.metrolist.innertubex.extraction.AudioQuality.MP4,
            com.metrolist.innertubex.extraction.AudioQuality.LOW
        )
        var resolutionReason: String? = null
        var saveableButUnindexable: ResolvedAudioStream? = null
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
            if (stream.url.isBlank()) continue
            if (isIndexable(stream.mimeType)) return Resolution(stream)
            if (saveableButUnindexable == null) saveableButUnindexable = stream
        }
        // Nothing the media database can index, but the bytes are still worth saving.
        if (saveableButUnindexable != null) return Resolution(saveableButUnindexable)
        // "No progressive format" is a real answer, and it must not be reported as a network problem.
        if (resolutionReason != null) return Resolution(null, "Could not reach the stream: $resolutionReason")
        return Resolution(null, null)
    }

    private fun estimateBytes(durationSec: Long): Long {
        // AAC 256k-ish, which is what the high-quality path returns; used only as an estimate.
        if (durationSec <= 0L) return 0L
        return (32_000L * durationSec)
    }

    /**
     * The extension comes from the container named before the semicolon, never from the codecs parameter:
     * `audio/webm; codecs=opus` is a WebM file, and naming it .opus describes a container it does not have.
     */
    private fun extensionFor(mimeType: String?): String {
        val base = mimeType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        return when {
            base.isEmpty() -> ".m4a"
            base == "audio/mp3" || base.endsWith("/mpeg") -> ".mp3"
            base.contains("webm") -> ".webm"
            base.contains("ogg") -> ".ogg"
            base.contains("opus") -> ".opus"
            base.contains("mp4") || base.contains("m4a") || base.contains("aac") -> ".m4a"
            else -> ".m4a"
        }
    }

    private fun canonicalMime(mimeType: String?, extension: String): String =
        mimeType?.substringBefore(';')?.trim()?.takeIf { it.contains('/') }
            ?: when (extension) {
                ".mp3" -> "audio/mpeg"
                ".opus" -> "audio/opus"
                ".webm" -> "audio/webm"
                else -> "audio/mp4"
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
        val artBytes = runCatching { fetchArtBytes(task.artUrl) }.getOrNull()
        val artwork = runCatching { AudioExportArtwork.of(artBytes) }.getOrNull()
        val metadata = AudioExportMetadata(
            title = task.title,
            artist = task.artist,
            album = task.album.takeIf { it.isNotBlank() },
            albumArtist = task.artist.takeIf { it.isNotBlank() },
            year = null,
            artwork = artwork
        )

        // A stream off YouTube is bare audio in a container chosen for streaming, not for a library:
        // Opus wrapped in WebM, AAC wrapped in fragments. Both get remuxed into a plain Ogg/MP4 file with
        // the title, artist, album and cover already inside it, because a file in the Music folder is read
        // by the Files app, a car, and three other players that never ask SonicPulse anything. MP3 is the
        // one container already fit to keep, so it only needs an ID3v2 tag written onto it. A failed export
        // falls back to the downloaded bytes rather than throwing away a finished transfer.
        val exported: Pair<File, String>? = runCatching { AudioExporter.export(staged, mime, metadata) }.getOrNull()
        val tagged: File? = exported?.first ?: if (extension == ".mp3" && artBytes != null && artBytes.size > 0) {
            runCatching { Id3Tagger.withCover(staged, task, artBytes) }.getOrNull()
        } else null
        val payload = tagged ?: staged
        val storedMime = exported?.second ?: mime
        val publishedExtension = if (exported != null) AudioExporter.extensionFor(storedMime) else extension
        val display = safeDisplayName(task, publishedExtension)
        var keptPrivate = false
        val publishedBytes = if (payload.isFile) payload.length() else sizeBytes
        val stored: String? = try {
            if (Build.VERSION.SDK_INT >= 29) {
                publishThroughMediaStore(display, mimeCandidates(publishedExtension, storedMime), task, payload)
                    ?: run {
                        // Every declared mime was rejected: keep the real bytes rather than losing a
                        // completed transfer. The file stays in the app's own Music directory, which is
                        // why the row says so instead of claiming it is in the shared folder.
                        keptPrivate = true
                        Uri.fromFile(payload).toString()
                    }
            } else publishToPublicDir(display, payload)
        } catch (e: Throwable) {
            store.setState(
                videoId, DownloadState.FAILED,
                if (e is SecurityException) "Storage permission denied — allow it to save files"
                else e.message?.take(140) ?: "Could not write the file"
            )
            null
        }
        if (stored == null) {
            if (payload !== staged) runCatching { payload.delete() }
            return false
        }
        // Whatever version of the bytes ended up being the one that lives on — the remuxed file when there
        // is one, otherwise the staging copy — is the one kept; the other is deleted. A MediaStore row owns
        // its own copy, so both local files can go.
        val keptName = if (keptPrivate) payload.name else "$videoId$extension"
        if (keptPrivate) {
            if (payload !== staged) runCatching { staged.delete() }
        } else {
            runCatching { staged.delete() }
            if (payload !== staged) runCatching { payload.delete() }
        }
        store.markDone(
            videoId, stored, keptName, publishedBytes,
            if (keptPrivate) "kept inside SonicPulse storage" else null
        )
        return true
    }

    /**
     * Mime types to try, honest one first.
     *
     * `MediaStore` throws on a type its table does not know, so a WebM file gets `audio/webm` attempted
     * and only then the codec-level types; the extension on disk always keeps describing the real
     * container, and Android's extractor sniffs the bytes rather than trusting the row.
     */
    private fun mimeCandidates(extension: String, mime: String): List<String> {
        val primary = mime.substringBefore(';').trim().ifBlank { "audio/$extension" }
        val alternates = when (extension) {
            ".webm" -> listOf("audio/opus", "audio/ogg")
            ".opus" -> listOf("audio/ogg")
            ".m4a" -> listOf("audio/aac", "audio/mp4")
            ".mp3" -> listOf("audio/mpeg")
            else -> emptyList()
        }
        return (listOf(primary) + alternates).distinct()
    }

    private fun publishThroughMediaStore(
        display: String,
        mimes: List<String>,
        task: DownloadTask,
        payload: File
    ): String? {
        // One row is attempted per declared type; the first one Android will index wins.
        mimes.forEach { mime ->
            publishThroughMediaStoreOnce(display, mime, task, payload)?.let { return it }
        }
        return null
    }

    private fun publishThroughMediaStoreOnce(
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
        // A type the audio table does not know throws here rather than returning null, and that throw has
        // to be per candidate or the fallback list never gets tried.
        val uri = runCatching {
            resolver.insert(android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
        }.getOrNull() ?: return null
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

    /**
     * The saved file for a finished download, for SonicPulseDataSource to short-circuit to.
     *
     * Returning a File rather than a uri is deliberate: [FileSeekableMediaSource] already reads a path with
     * RandomAccessFile and is the same code the cache uses, whereas Android offers no seekable open on a
     * content:// descriptor. When the user has deleted the file elsewhere, the row is corrected to FAILED
     * and playback falls back to streaming instead of failing the track.
     */
    fun localFileFor(videoId: String): File? {
        val task = store.find(videoId) ?: return null
        if (task.state != DownloadState.DONE) return null
        val file = store.localFileFor(videoId)
        if (file == null) {
            store.setState(videoId, DownloadState.FAILED, "The saved file is no longer on this phone")
        }
        return file
    }

    fun isAvailable(videoId: String): Boolean = store.isDownloaded(videoId)
}
