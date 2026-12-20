package com.sonicpulse.music.player

import android.system.ErrnoException
import android.system.OsConstants
import com.sonicpulse.music.data.ResolvedAudioStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.BitSet
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Pause and cancel, separated from the transport.
 *
 * An earlier version stopped a download by cancelling the OkHttp call and reading the resulting
 * `IOException` back as "the user paused". That conflates three outcomes — a pause that must keep every byte
 * on disk, a cancel that must delete them, and a network failure that must be retried — and the conflation
 * showed up as rows flipping to FAILED when they were tapped to pause.
 *
 * So the control is its own object: [pause] makes the transfer threads wait between reads, leaving the file
 * and the queue entry intact, while [cancel] additionally abandons in-flight calls so the work stops now
 * rather than at the end of a chunk nobody wants.
 */
class DownloadControl {

    @Volatile
    private var cancelled = false
    private val paused = AtomicBoolean(false)
    private val calls = CopyOnWriteArrayList<Call>()

    val isCancelled: Boolean get() = cancelled
    val isPaused: Boolean get() = paused.get()

    fun cancel() {
        cancelled = true
        calls.forEach { runCatching { it.cancel() } }
    }

    fun pause() {
        paused.set(true)
    }

    fun resume() {
        paused.set(false)
    }

    /**
     * Blocks while paused. False means the task was cancelled during the wait, which every loop reads as
     * "stop without reporting a failure".
     */
    fun awaitIfPaused(): Boolean {
        while (paused.get() && !cancelled) {
            try {
                Thread.sleep(POLL_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return !cancelled
            }
        }
        return !cancelled
    }

    /** Registers a call so [cancel] can abandon it; the transfer [release]s it when finished. */
    fun track(call: Call): Call {
        calls.add(call)
        return call
    }

    fun release(call: Call) {
        calls.remove(call)
    }

    private companion object {
        const val POLL_MS = 150L
    }
}

/** Why a transfer stopped. The UI turns these into sentences, the engine into retries. */
enum class DownloadFailure {
    /** The file is whole. */
    NONE,

    /** The user paused it; bytes are kept and the row stays resumable. */
    PAUSED,

    /** The user removed it; the caller deletes the staging file. */
    CANCELLED,

    /** Not enough free space for what is left — checked before writing, not after the disk throws. */
    STORAGE_FULL,

    /** The app was not allowed to write where it wanted. */
    STORAGE_ACCESS,

    /** Connection died, timed out, or DNS failed. Worth another attempt. */
    NETWORK,

    /** The signed stream URL expired mid-transfer. Only a fresh resolve fixes this, so retry that way. */
    URL_EXPIRED,

    /** Finished short, or the server's byte ranges never matched what was asked. */
    INCOMPLETE,

    /** The stream is segmented (SABR/HLS) rather than one fetchable object. */
    SEGMENTED,

    /** The resolver produced no stream at all. */
    NO_STREAM,

    /** A range request was answered with the whole file, so the chunk plan is void. */
    SESSION_REPLACED,

    OTHER;

    val isRetryable: Boolean
        get() = this == NETWORK || this == URL_EXPIRED || this == INCOMPLETE
}

/** What a transfer moved, and what the server actually said while doing it. */
data class TransferResult(
    val failure: DownloadFailure,
    val message: String? = null,
    val mimeType: String? = null,
    val totalBytes: Long = 0L,
    val downloadedBytes: Long = 0L,
    val speedBps: Long = 0L
)

/**
 * The byte mover: a resumable, multi-connection range download with a single-stream fallback.
 *
 * **Why ranges at all.** YouTube throttles each connection hard, so one sequential read of a 48 MB file
 * crawls however fast the phone is. The server honours `Range`, so the file is pulled as four concurrent
 * chunk leases off one shared counter — the shape Metrolist uses — which turns a stalled single pipe into
 * four independent ones. It also makes resume honest: a chunk is either whole or it is not, so a restarted
 * transfer skips the finished ones instead of downloading them again, and the progress bar still means
 * something after an interruption.
 *
 * **Why the file is preallocated.** Writing a chunk at its real offset needs a seekable sink, so the staging
 * file is set to its final length first and chunks then land in whatever order they finish.
 *
 * **Why the finished-chunk bitmap lives on disk.** A process kill loses the counter, not the bytes. The
 * sidecar records which chunks are whole; if the length or chunk size disagrees with what the server says
 * now, the bitmap is thrown away and the file refetched, rather than stitched into a corrupt track.
 *
 * **Why every response is verified.** A server that ignored the range and answered 200 with the whole body
 * would otherwise be written at an offset into a file that already holds those bytes, silently producing
 * garbage. `Content-Range` must name exactly the requested span and a matching total, or the chunk is not
 * accepted; a 200 is handled as its own path and abandons the plan.
 */
object DownloadTransfer {

    private const val PARALLEL_CHUNKS = 4
    private const val MIN_CHUNK_BYTES = 512L * 1024
    private const val MAX_CHUNK_BYTES = 4L * 1024 * 1024
    private const val PROGRESS_STEP_BYTES = 192L * 1024
    private const val MAX_CHUNK_ATTEMPTS = 4
    private const val MIN_FREE_BYTES = 64L * 1024 * 1024
    private const val READ_BUFFER = 64 * 1024
    private const val MIN_AUDIO_BYTES = 32L * 1024
    private const val MAX_AUDIO_BYTES = 512L * 1024 * 1024
    private const val SAVE_PART_STEP = 6

    /**
     * @param file the staging file; bytes already on disk are reused when the recorded plan still matches.
     * @param onProgress (done, total, smoothed speed, seconds left) — total is 0 while still unknown.
     */
    fun runInto(
        http: OkHttpClient,
        stream: ResolvedAudioStream,
        file: File,
        declaredTotal: Long,
        control: DownloadControl,
        onProgress: (done: Long, total: Long, speedBps: Long, etaSec: Long) -> Unit
    ): TransferResult = try {
        transfer(http, stream, file, declaredTotal, control, Meter(onProgress))
    } catch (e: Throwable) {
        TransferResult(
            classify(e, control),
            describe(e),
            stream.mimeType,
            0L,
            if (file.isFile) file.length() else 0L
        )
    }

    private fun transfer(
        http: OkHttpClient,
        stream: ResolvedAudioStream,
        file: File,
        declaredTotal: Long,
        control: DownloadControl,
        meter: Meter
    ): TransferResult {
        file.parentFile?.mkdirs()
        var total = declaredTotal.coerceAtLeast(0L)
        var mime = stream.mimeType

        if (total <= 0L) {
            val probed = probe(http, stream, control)
            if (probed.first > 0L) total = probed.first
            if (!probed.second.isNullOrBlank()) mime = probed.second
        }
        if (total > MAX_AUDIO_BYTES) {
            return TransferResult(DownloadFailure.STORAGE_FULL, "That stream is larger than this app will save", mime, total)
        }
        if (total in 1 until MIN_AUDIO_BYTES) {
            return TransferResult(DownloadFailure.INCOMPLETE, "The server claims a file too small to be audio", mime, total)
        }

        // No length and no range answer: one sequential read is all there is, still resumable from disk.
        if (total <= 0L) return fetchWhole(http, stream, file, control, meter, mime)

        val chunk = chunkSizeFor(stream, total)
        val count = ((total + chunk - 1L) / chunk).toInt()
        preallocate(file, total)
        val plan = PartPlan(file, total, chunk, count)
        plan.load()
        val alreadyThere = (plan.completed() * chunk).coerceAtMost(total)
        if (alreadyThere > 0L) meter.seed(alreadyThere, total)
        if (alreadyThere >= total && file.length() == total) {
            plan.clear()
            return TransferResult(DownloadFailure.NONE, null, mime, total, total, 0L)
        }
        requireRoom(file, total - alreadyThere)

        val next = AtomicInteger(0)
        val failures = ConcurrentLinkedQueue<TransferResult>()
        val stopped = AtomicBoolean(false)
        val wholeBody = AtomicBoolean(false)
        val threads = (0 until minOf(PARALLEL_CHUNKS, count)).map {
            Thread {
                while (!stopped.get() && !wholeBody.get()) {
                    val index = next.getAndIncrement()
                    if (index >= count) break
                    if (!control.awaitIfPaused()) {
                        failures.add(TransferResult(if (control.isCancelled) DownloadFailure.CANCELLED else DownloadFailure.PAUSED))
                        stopped.set(true)
                        break
                    }
                    if (plan.isDone(index)) {
                        meter.touch()
                        continue
                    }
                    val outcome = fetchChunk(http, stream, file, index, chunk, total, control, meter, plan, wholeBody)
                    when (outcome.failure) {
                        DownloadFailure.NONE -> Unit
                        DownloadFailure.SESSION_REPLACED -> wholeBody.set(true)
                        else -> {
                            failures.add(outcome)
                            stopped.set(true)
                            break
                        }
                    }
                }
            }.apply {
                isDaemon = true
                name = "sonicpulse-download-chunk"
                start()
            }
        }
        threads.forEach { it.join() }
        stopped.set(true)

        val halted = failures.firstOrNull()
        if (halted != null && halted.failure != DownloadFailure.NONE) {
            return halted.copy(mimeType = mime, totalBytes = total, downloadedBytes = meter.downloaded.get())
        }
        plan.save()
        if (file.length() != total) {
            return TransferResult(DownloadFailure.INCOMPLETE, "The saved file is shorter than the stream", mime, total, file.length())
        }
        if (!wholeBody.get() && !plan.isComplete()) {
            return TransferResult(DownloadFailure.INCOMPLETE, "The transfer stopped before the file was whole", mime, total, meter.downloaded.get())
        }
        plan.clear()
        // A preallocated file is the right length before a single byte is real, so length alone cannot
        // prove a finished transfer. This marker is what the engine trusts when it decides an attempt only
        // has to publish an existing file instead of refetching it.
        markComplete(file, total)
        return TransferResult(DownloadFailure.NONE, null, mime, total, total, meter.speed())
    }

    // ------------------------------------------------------------------ chunked path

    private fun fetchChunk(
        http: OkHttpClient,
        stream: ResolvedAudioStream,
        file: File,
        index: Int,
        chunk: Long,
        total: Long,
        control: DownloadControl,
        meter: Meter,
        plan: PartPlan,
        wholeBody: AtomicBoolean
    ): TransferResult {
        val start = index.toLong() * chunk
        val end = minOf(start + chunk - 1L, total - 1L)
        val expected = end - start + 1L
        // Bytes of this chunk already credited, so a retry that rewrites its first half cannot double-count.
        val credited = AtomicLong(0L)
        var attempts = 0
        while (!wholeBody.get()) {
            attempts++
            if (!control.awaitIfPaused()) {
                return TransferResult(if (control.isCancelled) DownloadFailure.CANCELLED else DownloadFailure.PAUSED)
            }
            val call = control.track(http.newCall(buildRequest(stream, "bytes=$start-$end")))
            try {
                call.execute().use { response ->
                    val servedType = response.header("Content-Type") ?: stream.mimeType
                    if (response.code == 200) {
                        // Ranges were ignored: read the one body from the beginning and abandon the plan,
                        // rather than splice a whole file into an offset in the middle of one.
                        val written = writeStream(response.body?.byteStream(), file, 0L, total, control, meter, credited, true)
                        if (control.isCancelled) return TransferResult(DownloadFailure.CANCELLED)
                        if (written < 0L) return TransferResult(DownloadFailure.NETWORK, "Connection dropped", servedType, total)
                        plan.markAllDone()
                        return TransferResult(DownloadFailure.SESSION_REPLACED, null, servedType, total)
                    }
                    if (response.code == 401 || response.code == 403 || response.code == 410) {
                        return TransferResult(DownloadFailure.URL_EXPIRED, "The stream link expired (HTTP ${response.code})", null, total)
                    }
                    if (response.code == 416) {
                        return TransferResult(DownloadFailure.INCOMPLETE, "The server has fewer bytes than expected", null, total)
                    }
                    if (response.code !in 200..299) {
                        return TransferResult(
                            if (response.code >= 500) DownloadFailure.NETWORK else DownloadFailure.OTHER,
                            "Server replied ${response.code}", null, total
                        )
                    }
                    if (!rangeMatches(response.header("Content-Range"), start, end, total)) {
                        return TransferResult(DownloadFailure.INCOMPLETE, "The server returned the wrong byte range", null, total)
                    }
                    val got = writeStream(response.body?.byteStream(), file, start, expected, control, meter, credited, false)
                    if (got == expected) {
                        plan.markDone(index)
                        return TransferResult(DownloadFailure.NONE, null, servedType, total)
                    }
                    if (control.isCancelled) return TransferResult(DownloadFailure.CANCELLED)
                    if (control.isPaused) return TransferResult(DownloadFailure.PAUSED)
                    if (attempts >= MAX_CHUNK_ATTEMPTS) {
                        return TransferResult(DownloadFailure.NETWORK, "A chunk kept arriving incomplete", null, total)
                    }
                }
            } catch (e: IOException) {
                if (control.isCancelled) return TransferResult(DownloadFailure.CANCELLED)
                if (control.isPaused) return TransferResult(DownloadFailure.PAUSED)
                if (e is InsufficientStorageException) return TransferResult(DownloadFailure.STORAGE_FULL, describe(e), null, total)
                // SecurityException is not an IOException, so it cannot reach this catch; the outer
                // Throwable handler in runInto classifies it as STORAGE_ACCESS.
                if (!isTransport(e) || attempts >= MAX_CHUNK_ATTEMPTS) {
                    return TransferResult(classify(e, control), describe(e), null, total)
                }
            } finally {
                control.release(call)
            }
        }
        return TransferResult(DownloadFailure.SESSION_REPLACED)
    }

    /**
     * Copies a response body into the file at [offset], crediting only newly covered bytes to [meter].
     *
     * Returns the number of bytes written, or -1 when the read failed in a way the caller should retry.
     */
    private fun writeStream(
        source: InputStream?,
        file: File,
        offset: Long,
        expected: Long,
        control: DownloadControl,
        meter: Meter,
        credited: AtomicLong,
        fromStart: Boolean
    ): Long {
        if (source == null) return -1L
        if (fromStart) meter.restart()
        var written = 0L
        val buffer = ByteArray(READ_BUFFER)
        return try {
            RandomAccessFile(file, "rw").use { sink ->
                source.use { input ->
                    sink.seek(offset)
                    while (true) {
                        if (control.isCancelled) break
                        if (!control.awaitIfPaused()) break
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (written + read > expected) break
                        requireRoom(file, read.toLong())
                        sink.write(buffer, 0, read)
                        written += read
                        val fresh = written - credited.get()
                        if (fresh > 0L) {
                            credited.addAndGet(fresh)
                            meter.credit(fresh)
                        }
                    }
                }
            }
            written
        } catch (e: IOException) {
            if (e is InsufficientStorageException) throw e
            if (control.isCancelled) written else -1L
        }
    }

    // ------------------------------------------------------------------ single-stream path

    private fun fetchWhole(
        http: OkHttpClient,
        stream: ResolvedAudioStream,
        file: File,
        control: DownloadControl,
        meter: Meter,
        mime: String?
    ): TransferResult {
        val offset = if (file.isFile) file.length() else 0L
        if (offset > 0L) meter.seed(offset, 0L)
        val call = control.track(http.newCall(buildRequest(stream, if (offset > 0L) "bytes=$offset-" else null)))
        return try {
            call.execute().use { response ->
                if (response.code in 401..410) {
                    return TransferResult(DownloadFailure.URL_EXPIRED, "The stream link expired (HTTP ${response.code})", mime, 0L, offset)
                }
                if (!response.isSuccessful && response.code != 206) {
                    return TransferResult(DownloadFailure.NETWORK, "Server replied ${response.code}", mime, 0L, offset)
                }
                val body = response.body ?: return TransferResult(DownloadFailure.INCOMPLETE, "Empty response", mime, 0L, offset)
                val servedTotal = rangeTotal(response.header("Content-Range"))?.let { if (offset > 0L) it else offset + it }
                    ?: body.contentLength().takeIf { it > 0L }?.plus(offset)
                    ?: 0L
                if (servedTotal > 0L) meter.setTotal(servedTotal)
                val out = java.io.FileOutputStream(file, offset > 0L).buffered(READ_BUFFER)
                var written = offset
                try {
                    body.byteStream().use { input ->
                        val buffer = ByteArray(READ_BUFFER)
                        while (true) {
                            if (control.isCancelled) break
                            if (!control.awaitIfPaused()) break
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (written + read > MAX_AUDIO_BYTES) {
                                return TransferResult(DownloadFailure.STORAGE_FULL, "That stream is larger than this app will save")
                            }
                            requireRoom(file, read.toLong())
                            out.write(buffer, 0, read)
                            written += read
                            meter.advanceTo(written)
                        }
                    }
                } finally {
                    runCatching { out.flush() }
                    runCatching { out.close() }
                }
                if (control.isCancelled) return TransferResult(DownloadFailure.CANCELLED, null, mime, servedTotal, written)
                if (control.isPaused) return TransferResult(DownloadFailure.PAUSED, null, mime, servedTotal, written)
                if (written <= 0L) return TransferResult(DownloadFailure.NETWORK, "Nothing arrived", mime, servedTotal, written)
                if (servedTotal > 0L && written != servedTotal) {
                    return TransferResult(DownloadFailure.INCOMPLETE, "The connection closed early", mime, servedTotal, written)
                }
                TransferResult(DownloadFailure.NONE, null, response.header("Content-Type") ?: mime, servedTotal, written, meter.speed())
            }
        } catch (e: IOException) {
            TransferResult(classify(e, control), describe(e), mime, 0L, if (file.isFile) file.length() else 0L)
        } finally {
            control.release(call)
        }
    }

    /** Asks for one byte, to learn the real length when the resolver could not. */
    private fun probe(
        http: OkHttpClient,
        stream: ResolvedAudioStream,
        control: DownloadControl
    ): Pair<Long, String?> {
        val call = control.track(http.newCall(buildRequest(stream, "bytes=0-0")))
        return try {
            call.execute().use { response ->
                val total = if (response.code == 206) {
                    rangeTotal(response.header("Content-Range")) ?: 0L
                } else {
                    response.body?.contentLength()?.takeIf { it > 0L } ?: 0L
                }
                total to response.header("Content-Type")
            }
        } catch (e: IOException) {
            0L to null
        } finally {
            control.release(call)
            runCatching { call.cancel() }
        }
    }

    // ------------------------------------------------------------------ pieces

    private fun buildRequest(stream: ResolvedAudioStream, range: String?): Request =
        Request.Builder()
            .url(stream.url)
            .apply {
                stream.headers.forEach { (key, value) -> header(key, value) }
                // Identity encoding, or a transparent gzip makes every byte count a lie.
                header("Accept-Encoding", "identity")
                if (range != null) header("Range", range)
            }
            .build()

    private fun chunkSizeFor(stream: ResolvedAudioStream, total: Long): Long {
        val base = if (stream.rangeChunkSizeBytes > 0L) stream.rangeChunkSizeBytes else MIN_CHUNK_BYTES * 2L
        return base.coerceIn(MIN_CHUNK_BYTES, MAX_CHUNK_BYTES).coerceAtMost(maxOf(MIN_CHUNK_BYTES, total))
    }

    private fun preallocate(file: File, total: Long) {
        if (file.length() == total) return
        runCatching { RandomAccessFile(file, "rw").use { it.setLength(total) } }
    }

    /** "bytes 0-499/50000" -> 50000 */
    private fun rangeTotal(header: String?): Long? {
        val afterSlash = header?.substringAfterLast('/', "")?.trim()?.toLongOrNull() ?: return null
        return afterSlash.takeIf { it > 0L }
    }

    private val rangePattern = Regex("bytes (\\d+)-(\\d+)/(\\d+)")

    private fun rangeMatches(header: String?, start: Long, end: Long, total: Long): Boolean {
        val match = header?.let { rangePattern.matchEntire(it.trim()) } ?: return false
        return match.groupValues[1].toLongOrNull() == start &&
            match.groupValues[2].toLongOrNull() == end &&
            match.groupValues[3].toLongOrNull() == total
    }

    /**
     * Space is refused before a write, not after the filesystem fails inside one. A download that dies at
     * 97% on a full disk leaves a truncated file the user has to notice and clean up themselves.
     */
    private fun requireRoom(file: File, bytes: Long) {
        // A write that cannot be backed by real blocks fails the task the same way as a full disk, however
        // sparse the preallocated file currently is.
        if (bytes <= 0L) return
        val usable = file.parentFile?.usableSpace ?: Long.MAX_VALUE
        if (usable <= bytes + MIN_FREE_BYTES) throw InsufficientStorageException()
    }

    private fun isTransport(error: IOException): Boolean =
        error is SocketTimeoutException || error is UnknownHostException || error is SocketException ||
            error is SSLException || error is ProtocolException || error is ConnectException ||
            error is InterruptedIOException

    private fun classify(error: Throwable, control: DownloadControl): DownloadFailure = when {
        control.isCancelled -> DownloadFailure.CANCELLED
        control.isPaused -> DownloadFailure.PAUSED
        error is InsufficientStorageException -> DownloadFailure.STORAGE_FULL
        // ENOSPC reaching the write anyway means the disk filled between the check and the copy.
        error is ErrnoException && error.errno == OsConstants.ENOSPC -> DownloadFailure.STORAGE_FULL
        error is SecurityException -> DownloadFailure.STORAGE_ACCESS
        error is IOException -> DownloadFailure.NETWORK
        else -> DownloadFailure.OTHER
    }

    private fun describe(error: Throwable?): String = when {
        error == null -> "Stopped"
        error is InsufficientStorageException -> "Not enough free space on this phone"
        error is ErrnoException && error.errno == OsConstants.ENOSPC -> "Not enough free space on this phone"
        error is SecurityException -> "Storage permission denied — allow it to save files"
        error.message.isNullOrBlank() -> error.javaClass.simpleName
        else -> error.message!!.take(140)
    }

    /** Thrown by [requireRoom] before a write, instead of letting the filesystem fail mid-file. */
    class InsufficientStorageException : IOException("Not enough free space")

    /** Marks a staging file as genuinely complete, and clears any stale claim about one being rewritten. */
    internal fun markComplete(file: File, total: Long) {
        runCatching { markerFor(file).writeText(total.toString()) }
    }

    /**
     * True only when a previous attempt finished writing this exact file.
     *
     * The length is checked twice on purpose: the marker stores what the server reported at the time, and
     * a file whose size has since been changed by anything else is not the same file.
     */
    internal fun isComplete(file: File, expectedBytes: Long): Boolean = runCatching {
        if (!file.isFile || file.length() < expectedBytes) return false
        val recorded = markerFor(file).readText().trim().toLongOrNull() ?: return false
        expectedBytes > 0L && recorded == expectedBytes && file.length() >= recorded
    }.getOrDefault(false)

    private fun markerFor(file: File): File = File(file.parentFile, "${file.name}.complete")

    /**
     * Tracks what the user actually reads: how fast bytes arrive, and how long that leaves.
     *
     * A rate averaged since the start hides a stall completely, and a rate sampled per read is nothing but
     * socket jitter. A four-second window folded into the previous value at 5:3 moves with the progress bar
     * without twitching. Callbacks are additionally stepped by bytes rather than by time, so a fast
     * connection does not fire dozens per second and a slow one still visibly moves.
     */
    private class Meter(private val onProgress: (done: Long, total: Long, speedBps: Long, etaSec: Long) -> Unit) {
        val downloaded = AtomicLong(0L)
        private val windowBytes = AtomicLong(0L)
        private val windowStartMs = AtomicLong(System.currentTimeMillis())
        private val totalSeen = AtomicLong(0L)
        private val lastReported = AtomicLong(0L)
        @Volatile
        private var speed = 0L

        /** Bytes already on disk when a resumed transfer starts counting. */
        fun seed(bytes: Long, total: Long) {
            downloaded.set(bytes)
            lastReported.set(bytes)
            if (total > 0L) totalSeen.set(total)
        }

        /** The whole file is being rewritten from zero, so nothing counted so far is still true. */
        fun restart() {
            downloaded.set(0L)
            lastReported.set(0L)
            windowBytes.set(0L)
        }

        fun setTotal(total: Long) {
            if (total > 0L) totalSeen.set(total)
        }

        /** New bytes from a chunked read, already de-duplicated against retries by the caller. */
        fun credit(delta: Long) {
            if (delta <= 0L) return
            windowBytes.addAndGet(delta)
            emit(downloaded.addAndGet(delta))
        }

        /** Absolute position from a sequential read, which cannot overlap itself. */
        fun advanceTo(position: Long) {
            val delta = position - downloaded.get()
            if (delta <= 0L) return
            windowBytes.addAndGet(delta)
            emit(position)
        }

        /** Re-emits while skipping chunks found complete, so a resume does not look frozen. */
        fun touch() = emit(downloaded.get())

        private fun emit(done: Long) {
            val now = System.currentTimeMillis()
            val windowMs = now - windowStartMs.get()
            if (windowMs >= SPEED_WINDOW_MS) {
                val instant = (windowBytes.getAndSet(0L) * 1000L) / windowMs.coerceAtLeast(1L)
                speed = if (speed <= 0L) instant else (speed * 5L + instant * 3L) / 8L
                windowStartMs.set(now)
            }
            val total = totalSeen.get()
            val finished = total > 0L && done >= total
            if (done - lastReported.get() < PROGRESS_STEP_BYTES && !finished) return
            lastReported.set(done)
            val eta = if (total > 0L && speed > 0L) ((total - done) / speed).coerceAtLeast(0L) else -1L
            runCatching { onProgress(done, total, speed, eta) }
        }

        fun speed(): Long = speed

        companion object {
            private const val SPEED_WINDOW_MS = 4_000L
        }
    }

    /**
     * Which chunks of the staging file are whole, kept in a sidecar beside it.
     *
     * The header repeats the length, chunk size and count, so a plan left by an earlier attempt is checked
     * against what the server reports now; any disagreement discards the bitmap instead of trusting a
     * description of different bytes.
     */
    private class PartPlan(
        private val file: File,
        private val total: Long,
        private val chunk: Long,
        private val count: Int
    ) {
        private val done = BitSet(count)
        private val sidecar = File(file.parentFile, "${file.name}.parts")
        private var sinceSave = 0

        fun isDone(index: Int): Boolean = synchronized(done) { done.get(index) }

        fun isComplete(): Boolean = synchronized(done) { done.cardinality() >= count }

        fun completed(): Int = synchronized(done) { done.cardinality() }

        fun load() {
            val raw = runCatching { if (sidecar.isFile) sidecar.readBytes() else null }.getOrNull() ?: return
            if (raw.size < HEADER_BYTES) return
            val buffer = java.nio.ByteBuffer.wrap(raw)
            if (buffer.int != MAGIC) return
            if (buffer.long != total || buffer.long != chunk || buffer.int != count) return
            val length = buffer.int
            if (length < 0 || raw.size < HEADER_BYTES + length) return
            if (file.length() != total) return
            val bytes = ByteArray(length)
            buffer.get(bytes)
            synchronized(done) {
                try {
                    done.or(BitSet.valueOf(bytes))
                } catch (e: Throwable) {
                    done.clear()
                }
            }
        }

        fun markDone(index: Int) {
            synchronized(done) {
                if (done.get(index)) return
                done.set(index)
                sinceSave++
            }
            if (sinceSave >= SAVE_PART_STEP) {
                sinceSave = 0
                save()
            }
        }

        fun markAllDone() {
            synchronized(done) { done.set(0, count) }
            save()
        }

        fun save() {
            val snapshot = synchronized(done) { done.toByteArray() }
            runCatching {
                val header = java.nio.ByteBuffer.allocate(HEADER_BYTES)
                header.putInt(MAGIC).putLong(total).putLong(chunk).putInt(count).putInt(snapshot.size)
                sidecar.parentFile?.mkdirs()
                val temp = File(sidecar.parentFile, "${sidecar.name}.tmp")
                temp.outputStream().buffered().use { out ->
                    out.write(header.array())
                    out.write(snapshot)
                }
                if (!temp.renameTo(sidecar)) temp.delete()
            }
        }

        fun clear() {
            runCatching { sidecar.delete() }
        }

        private companion object {
            const val MAGIC = 0x53505254 // "SPRT"
            const val HEADER_BYTES = 28
        }
    }
}
