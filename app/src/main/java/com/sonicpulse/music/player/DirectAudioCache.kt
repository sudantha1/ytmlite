package com.sonicpulse.music.player

import android.content.Context
import com.metrolist.innertubex.extraction.AudioQuality
import com.sonicpulse.music.data.AccountPrefs
import java.io.File
import java.io.RandomAccessFile

/**
 * LRU disk cache for completed audio tracks. The budget is user-tunable from the Settings
 * screen (0 MB = cache disabled) instead of being hard-coded, and entries are namespaced by
 * [AudioQuality] so switching quality never replays a file recorded at a different bitrate.
 *
 * Avoids Media3 CacheDataSource fragmenting/reopening SabrInputStream and HttpRangeInputStream.
 */
object DirectAudioCache {

    private const val DIR_NAME = "audio_cache_v2"
    private const val SUFFIX = ".audio"
    private const val MIN_TRACK_BYTES = 8_192L

    private val lock = Any()

    @Volatile
    private var cacheDir: File? = null

    fun init(context: Context) {
        if (cacheDir == null) {
            synchronized(lock) {
                if (cacheDir == null) {
                    val dir = File(context.applicationContext.cacheDir, DIR_NAME)
                    dir.mkdirs()
                    cacheDir = dir
                }
            }
        }
    }

    /** Effective budget in bytes. `0` means "never store finished tracks". */
    val maxBytes: Long
        get() = runCatching { AccountPrefs.audioCacheMaxBytes.coerceAtLeast(0L) }
            .getOrDefault(AccountPrefs.DEFAULT_CACHE_MAX_BYTES)

    val isEnabled: Boolean get() = maxBytes > 0L

    /** Effective quality applied to writes/reads right now (AUTO adapts to network speed). */
    val currentQuality: AudioQuality
        get() = runCatching {
            com.sonicpulse.music.data.NetworkQualityMonitor.resolveEffectiveQuality(AccountPrefs.audioQuality)
        }.getOrDefault(AudioQuality.AUTO)

    private fun fileNameFor(videoId: String, quality: AudioQuality): String {
        val safe = videoId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return if (quality == AudioQuality.AUTO) "$safe$SUFFIX"
        else "$safe@${quality.name.lowercase()}$SUFFIX"
    }

    /** Video id encoded in a cache file name, stripping any `@quality` namespace. */
    private fun videoIdOf(fileName: String): String =
        fileName.removeSuffix(SUFFIX).substringBefore('@')

    private fun fileFor(videoId: String, quality: AudioQuality): File? {
        val dir = cacheDir ?: return null
        return File(dir, fileNameFor(videoId, quality))
    }

    private fun fileFor(videoId: String): File? = fileFor(videoId, currentQuality)

    private fun audioFiles(): List<File> =
        cacheDir?.listFiles()?.filter { it.isFile && it.name.endsWith(SUFFIX) }.orEmpty()

    fun getCompleteFile(videoId: String): File? {
        if (!isEnabled) return null
        return getCompleteFile(videoId, currentQuality)
    }

    fun getCompleteFile(videoId: String, quality: AudioQuality): File? {
        if (!isEnabled) return null
        val file = fileFor(videoId, quality) ?: return null
        if (file.isFile && file.length() > MIN_TRACK_BYTES) {
            file.setLastModified(System.currentTimeMillis())
            return file
        }
        return null
    }

    /** Distinct cached tracks, newest first. Same track in two qualities counts once. */
    fun getCachedVideoIds(): Set<String> {
        return audioFiles()
            .asSequence()
            .filter { it.length() > MIN_TRACK_BYTES }
            .sortedByDescending { it.lastModified() }
            .map { videoIdOf(it.name) }
            .distinct()
            .toCollection(LinkedHashSet())
    }

    /** Total bytes currently held by finished tracks (what the Settings usage bar shows). */
    fun usageBytes(): Long = audioFiles().sumOf { it.length() }

    fun cachedTrackCount(): Int = getCachedVideoIds().size

    /** Deletes every cached variant and returns how many bytes were reclaimed. */
    fun clearAll(): Long {
        synchronized(lock) {
            val files = audioFiles()
            var reclaimed = 0L
            files.forEach { file ->
                reclaimed += file.length()
                file.delete()
            }
            // Leftover in-flight temp files from interrupted downloads.
            cacheDir?.listFiles()?.forEach { tmp ->
                if (tmp.name.endsWith(".tmp")) {
                    reclaimed += tmp.length()
                    tmp.delete()
                }
            }
            return reclaimed
        }
    }

    fun commitCompleteFile(videoId: String, sourceFile: File): Boolean =
        commitCompleteFile(videoId, currentQuality, sourceFile)

    fun commitCompleteFile(videoId: String, quality: AudioQuality, sourceFile: File): Boolean {
        if (!isEnabled) return false
        val dest = fileFor(videoId, quality) ?: return false
        if (!sourceFile.isFile || sourceFile.length() <= MIN_TRACK_BYTES) return false
        synchronized(lock) {
            val tmp = File(dest.parentFile, "${dest.name}.tmp")
            return try {
                sourceFile.inputStream().buffered().use { input ->
                    tmp.outputStream().buffered().use { output ->
                        input.copyTo(output, 64 * 1024)
                    }
                }
                if (dest.exists()) dest.delete()
                val ok = tmp.renameTo(dest)
                if (!ok) tmp.delete()
                evictIfNeededLocked()
                ok
            } catch (_: Exception) {
                tmp.delete()
                false
            }
        }
    }

    fun commitCompleteBytes(videoId: String, quality: AudioQuality, writeBlock: (File) -> Boolean): Boolean {
        if (!isEnabled) return false
        val dest = fileFor(videoId, quality) ?: return false
        synchronized(lock) {
            val tmp = File(dest.parentFile, "${dest.name}.tmp")
            return try {
                val written = writeBlock(tmp)
                if (!written || tmp.length() <= MIN_TRACK_BYTES) {
                    tmp.delete()
                    return false
                }
                if (dest.exists()) dest.delete()
                val ok = tmp.renameTo(dest)
                if (!ok) tmp.delete()
                evictIfNeededLocked()
                ok
            } catch (_: Exception) {
                tmp.delete()
                false
            }
        }
    }

    fun evict(videoId: String) {
        synchronized(lock) {
            val prefix = videoId.replace(Regex("[^A-Za-z0-9_-]"), "_")
            audioFiles().forEach { file ->
                if (videoIdOf(file.name) == prefix) file.delete()
            }
        }
    }

    /** Re-trim immediately after the user moves the cache-limit slider. */
    fun applyMaxSize() {
        synchronized(lock) { evictIfNeededLocked() }
    }

    private fun evictIfNeededLocked() {
        val dir = cacheDir ?: return
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(SUFFIX) } ?: return
        val budget = maxBytes
        var total = files.sumOf { it.length() }
        val sortedOldest = files.sortedBy { it.lastModified() }
        if (budget <= 0L) {
            sortedOldest.forEach { it.delete() }
            return
        }
        if (total <= budget) return
        for (file in sortedOldest) {
            if (total <= budget) break
            val len = file.length()
            if (file.delete()) {
                total -= len
            }
        }
    }
}

/**
 * Local file SeekableMediaSource for instant offline playback from DirectAudioCache.
 */
class FileSeekableMediaSource(
    private val file: File,
) : SeekableMediaSource {
    private val lock = Any()
    private val raf = RandomAccessFile(file, "r")

    @Volatile
    private var closed = false

    override val mediaSize: Long = file.length()
    override val streamFailure: Throwable? = null

    override fun readAtMediaPosition(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        if (closed || position >= mediaSize) return -1
        if (length == 0) return 0
        synchronized(lock) {
            if (closed) return -1
            raf.seek(position)
            val toRead = minOf(length.toLong(), mediaSize - position).toInt()
            return raf.read(buffer, offset, toRead)
        }
    }

    override fun seekToMediaPosition(position: Long): Long = position.coerceIn(0L, mediaSize)

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            runCatching { raf.close() }
        }
    }
}
