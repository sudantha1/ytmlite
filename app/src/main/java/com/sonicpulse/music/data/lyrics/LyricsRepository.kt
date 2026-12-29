package com.sonicpulse.music.data.lyrics

import android.content.Context
import android.util.Log
import com.sonicpulse.music.data.SonicPulseEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Asks every enabled source at the same time and keeps the best answer: word synced (if preferred)
 * over line synced over plain text, then the source order chosen in Settings.
 */
object LyricsRepository {

    private const val TAG = "Lyrics"
    private const val TIMEOUT_MS = 10_000L
    private const val MISS_TTL_MS = 10L * 60_000L
    private const val MAX_FILES = 300

    private var dir: File? = null
    private val misses = ConcurrentHashMap<String, Long>()

    fun init(context: Context) {
        if (dir == null) dir = File(context.applicationContext.filesDir, "lyrics").apply { mkdirs() }
    }

    fun clear() {
        dir?.listFiles()?.forEach { it.delete() }
        misses.clear()
    }

    private fun cacheKey(q: LyricsQuery): String =
        (if (q.isVideo) "v_" else "") + q.videoId.filter { it.isLetterOrDigit() || it == '_' || it == '-' }

    /** [onBetter] receives each improvement as soon as it arrives. */
    suspend fun fetch(
        q: LyricsQuery,
        order: List<LyricsSource>,
        preferWords: Boolean,
        skipCache: Boolean = false,
        onBetter: suspend (LyricsResult) -> Unit = {},
    ): LyricsResult? {
        if (q.videoId.isBlank() || order.isEmpty()) return null
        val key = cacheKey(q)
        val wanted = if (preferWords) 2 else 1
        var best: LyricsResult? = null
        var bestIndex = Int.MAX_VALUE
        if (!skipCache) {
            val cached = withContext(Dispatchers.IO) { read(key) }
            // A source the user has since switched off must not come back from the cache.
            val index = order.indexOfFirst { it.label == cached?.source }
            if (cached != null && index >= 0) {
                onBetter(cached)
                if (cached.timing >= wanted) return cached
                best = cached
                bestIndex = index
            }
            if (System.currentTimeMillis() < (misses[key] ?: 0L)) return best
        }

        var failed = false
        coroutineScope {
            val answers = Channel<Pair<Int, LyricsResult?>>(order.size)
            val jobs = order.mapIndexed { index, source ->
                launch(Dispatchers.IO) {
                    val result = try {
                        withTimeout(TIMEOUT_MS) { ask(source, q) }
                    } catch (e: Exception) {
                        // A timeout is a CancellationException too; only a real cancel may pass.
                        coroutineContext.ensureActiveCompat()
                        Log.d(TAG, "${source.label}: ${e.message}")
                        failed = true
                        null
                    }
                    answers.send(index to result)
                }
            }
            val done = BooleanArray(order.size)
            repeat(order.size) {
                val (index, result) = answers.receive()
                done[index] = true
                val current = best
                if (result != null) {
                    val rank = if (preferWords) result.timing else minOf(result.timing, 1)
                    val oldRank = current?.let { if (preferWords) it.timing else minOf(it.timing, 1) } ?: -1
                    if (rank > oldRank || (rank == oldRank && index < bestIndex)) {
                        best = result
                        bestIndex = index
                        onBetter(result)
                    }
                }
                val good = (best?.timing ?: -1) >= wanted
                if (good && (0 until minOf(bestIndex, order.size)).all { done[it] }) {
                    jobs.forEach { it.cancel() }
                    return@coroutineScope
                }
            }
        }

        val result = best
        if (result != null) withContext(Dispatchers.IO) { write(key, result) }
        else if (!failed) misses[key] = System.currentTimeMillis() + MISS_TTL_MS
        return result
    }

    private fun kotlin.coroutines.CoroutineContext.ensureActiveCompat() {
        if (this[kotlinx.coroutines.Job]?.isActive == false) throw CancellationException()
    }

    private suspend fun ask(source: LyricsSource, q: LyricsQuery): LyricsResult? = when (source) {
        LyricsSource.YOUTUBE -> SonicPulseEngine.getLyrics(q.videoId)
        LyricsSource.CAPTIONS -> SonicPulseEngine.getCaptionLyrics(q.videoId)
        else -> LyricsHttp.fetch(source, q)
    }

    private fun read(key: String): LyricsResult? = runCatching {
        val file = File(dir ?: return null, key)
        if (!file.isFile) return null
        val root = JSONObject(file.readText())
        val lines = root.getJSONArray("lines")
        LyricsResult(
            lines = (0 until lines.length()).map { i ->
                val l = lines.getJSONObject(i)
                val words = l.getJSONArray("w")
                LyricLine(
                    l.getString("t"), l.getLong("s"), l.getLong("e"),
                    (0 until words.length()).map { j ->
                        val w = words.getJSONObject(j)
                        LyricWord(w.getLong("s"), w.getLong("e"), w.getString("t"), w.getBoolean("p"))
                    }
                )
            },
            isSynced = root.getBoolean("synced"),
            source = root.getString("source"),
        )
    }.getOrNull()

    private fun write(key: String, result: LyricsResult) {
        runCatching {
            val folder = dir ?: return
            val lines = JSONArray()
            result.lines.forEach { l ->
                val words = JSONArray()
                l.words.forEach {
                    words.put(JSONObject().put("s", it.startMs).put("e", it.endMs).put("t", it.text).put("p", it.spaceAfter))
                }
                lines.put(JSONObject().put("t", l.text).put("s", l.startMs).put("e", l.endMs).put("w", words))
            }
            File(folder, key).writeText(
                JSONObject().put("synced", result.isSynced).put("source", result.source).put("lines", lines).toString()
            )
            val files = folder.listFiles() ?: return
            if (files.size > MAX_FILES) {
                files.sortedBy { it.lastModified() }.take(files.size - MAX_FILES).forEach { it.delete() }
            }
        }
    }
}
