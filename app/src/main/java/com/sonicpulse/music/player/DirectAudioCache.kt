package com.sonicpulse.music.player

import android.content.Context
import java.io.File
import java.io.RandomAccessFile

/**
 * Lightweight 150 MB LRU disk cache for completed audio tracks.
 * Avoids Media3 CacheDataSource fragmenting/reopening SabrInputStream and HttpRangeInputStream.
 */
object DirectAudioCache {

    private const val MAX_CACHE_BYTES = 150L * 1024L * 1024L // 150 MB
    private const val DIR_NAME = "audio_cache_v2"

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

    private fun fileFor(videoId: String): File? {
        val dir = cacheDir ?: return null
        val safe = videoId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return File(dir, "$safe.audio")
    }

    fun getCompleteFile(videoId: String): File? {
        val file = fileFor(videoId) ?: return null
        if (file.isFile && file.length() > 8_192L) {
            file.setLastModified(System.currentTimeMillis())
            return file
        }
        return null
    }

    fun getCachedVideoIds(): Set<String> {
        val dir = cacheDir ?: return emptySet()
        return dir.listFiles()
            ?.asSequence()
            ?.filter { it.isFile && it.name.endsWith(".audio") && it.length() > 8_192L }
            ?.sortedByDescending { it.lastModified() }
            ?.map { it.name.removeSuffix(".audio") }
            ?.toCollection(LinkedHashSet())
            ?: emptySet()
    }

    fun commitCompleteFile(videoId: String, sourceFile: File): Boolean {
        val dest = fileFor(videoId) ?: return false
        if (!sourceFile.isFile || sourceFile.length() <= 8_192L) return false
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

    fun commitCompleteBytes(videoId: String, writeBlock: (File) -> Boolean): Boolean {
        val dest = fileFor(videoId) ?: return false
        synchronized(lock) {
            val tmp = File(dest.parentFile, "${dest.name}.tmp")
            return try {
                val written = writeBlock(tmp)
                if (!written || tmp.length() <= 8_192L) {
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
            fileFor(videoId)?.delete()
        }
    }

    private fun evictIfNeededLocked() {
        val dir = cacheDir ?: return
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".audio") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_CACHE_BYTES) return
        val sortedOldest = files.sortedBy { it.lastModified() }
        for (file in sortedOldest) {
            if (total <= MAX_CACHE_BYTES) break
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
