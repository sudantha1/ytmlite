package com.sonicpulse.music.data.lyrics

import android.util.Base64
import com.sonicpulse.music.data.NetworkClient
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs

data class LyricsQuery(
    val videoId: String,
    val title: String,
    val artist: String,
    val durationSec: Long,
    val isVideo: Boolean = false,
)

/** Sources, listed in their default priority order. */
enum class LyricsSource(val label: String, val info: String) {
    LRCRED("lrc.red", "Word by word"),
    LYRICSPLUS("LyricsPlus", "Word by word, open source aggregator"),
    LRCLIB("LrcLib", "Large open library"),
    BETTERLYRICS("BetterLyrics", "Word by word"),
    UNISON("Unison", "Community lyrics"),
    LIMUSIC("Limusic", "Matched by video id"),
    KUGOU("KuGou", "Strong for Asian songs"),
    SIMPMUSIC("SimpMusic", "Music videos only"),
    CAPTIONS("YouTube captions", "Subtitles of the video"),
    YOUTUBE("YouTube Music", "Official lyrics"),
    NETEASE("NetEase", "Huge synced catalogue"),
    LYRICSOVH("Lyrics.ovh", "Plain text fallback"),
}

/** HTTP lookups for the third-party sources. YouTube sources live in SonicPulseEngine. */
object LyricsHttp {

    private const val AGENT = "SonicPulse (https://github.com/sudantha1/ytmlite)"
    private const val MAX_BYTES = 2L * 1024L * 1024L

    private val client by lazy {
        NetworkClient.sharedOkHttpClient.newBuilder().callTimeout(9, TimeUnit.SECONDS).build()
    }

    private fun url(base: String, vararg params: Pair<String, String>): String =
        base.toHttpUrl().newBuilder().apply {
            params.forEach { (k, v) -> if (v.isNotBlank()) addQueryParameter(k, v) }
        }.build().toString()

    /** Body text, or null when the source has nothing for this song. Cancelling stops the call. */
    private suspend fun get(url: String): String? = suspendCancellableCoroutine { cont ->
        val call = client.newCall(Request.Builder().url(url).header("User-Agent", AGENT).build())
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val body = response.use {
                        when {
                            it.code == 404 -> null
                            !it.isSuccessful -> throw IOException("HTTP ${it.code}")
                            it.peekBody(MAX_BYTES + 1).contentLength() > MAX_BYTES -> null
                            else -> it.body.string()
                        }
                    }
                    if (cont.isActive) cont.resume(body)
                } catch (e: Exception) {
                    if (cont.isActive) cont.resumeWithException(e)
                }
            }
        })
    }

    private fun JSONObject.str(key: String): String =
        if (isNull(key)) "" else optString(key).trim()

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    /** Uploads are often titled "Artist - Song", so that split is tried when the first lookup is empty. */
    suspend fun fetch(source: LyricsSource, q: LyricsQuery): LyricsResult? {
        lookup(source, q)?.let { return it }
        val parts = LyricsParsers.cleanTitle(q.title).split(Regex("""\s+[-–—]\s+"""), limit = 2)
        if (parts.size < 2 || source == LyricsSource.LIMUSIC || source == LyricsSource.SIMPMUSIC) return null
        return lookup(source, q.copy(title = parts[1], artist = parts[0]))
    }

    private suspend fun lookup(source: LyricsSource, q: LyricsQuery): LyricsResult? {
        val title = LyricsParsers.cleanTitle(q.title)
        val artist = LyricsParsers.cleanArtist(q.artist)
        return when (source) {
            LyricsSource.LRCLIB -> lrcLib(q, title, artist)
            LyricsSource.LRCRED -> lrcRed(q, title, artist)
            LyricsSource.BETTERLYRICS -> betterLyrics(q, title, artist)
            LyricsSource.UNISON -> unison(q, title, artist)
            LyricsSource.LIMUSIC -> limusic(q)
            LyricsSource.KUGOU -> kuGou(q, title, artist)
            LyricsSource.SIMPMUSIC -> simpMusic(q)
            LyricsSource.LYRICSPLUS -> lyricsPlus(q, title, artist)
            LyricsSource.NETEASE -> netEase(q, title, artist)
            LyricsSource.LYRICSOVH -> lyricsOvh(title, artist)
            LyricsSource.CAPTIONS, LyricsSource.YOUTUBE -> null
        }
    }

    private suspend fun lrcLib(q: LyricsQuery, title: String, artist: String): LyricsResult? {
        return lrcLibSearch(q, url("https://lrclib.net/api/search", "track_name" to title, "artist_name" to artist))
            ?: lrcLibSearch(q, url("https://lrclib.net/api/search", "q" to "$title $artist".trim()))
    }

    private suspend fun lrcLibSearch(q: LyricsQuery, address: String): LyricsResult? {
        val best = JSONArray(get(address) ?: return null).objects()
            .filter {
                !it.optBoolean("instrumental") && LyricsParsers.matches(
                    q.title, q.artist, q.durationSec,
                    it.str("trackName"), it.str("artistName"), it.optDouble("duration", 0.0).toLong()
                )
            }
            .sortedWith(
                compareByDescending<JSONObject> { it.str("syncedLyrics").isNotEmpty() }
                    .thenBy { abs(it.optDouble("duration", 0.0) - q.durationSec) }
            )
            .firstOrNull() ?: return null
        val source = LyricsSource.LRCLIB.label
        return LyricsParsers.lrc(best.str("syncedLyrics"), source)
            ?: LyricsParsers.plain(best.str("plainLyrics"), source)
    }

    private suspend fun lrcRed(q: LyricsQuery, title: String, artist: String): LyricsResult? {
        val body = get(url("https://lrc.red/api/v1", "q" to "$title $artist".trim())) ?: return null
        val match = JSONObject(body).optJSONArray("results").objects()
            .filter {
                it.str("lyricsUrl").isNotEmpty() && LyricsParsers.matches(
                    q.title, q.artist, q.durationSec,
                    it.str("track_name"), it.str("artist_name"), it.optDouble("duration", 0.0).toLong()
                )
            }
            .minByOrNull { abs(it.optDouble("duration", 0.0) - q.durationSec) } ?: return null
        val path = match.str("lyricsUrl")
        val full = if (path.startsWith("/")) "https://lrc.red$path" else path
        if (!full.startsWith("https://lrc.red/")) return null
        return LyricsParsers.ttml(get(full) ?: return null, LyricsSource.LRCRED.label)
    }

    private suspend fun betterLyrics(q: LyricsQuery, title: String, artist: String): LyricsResult? {
        val body = get(
            url(
                "https://lyrics-api.boidu.dev/getLyrics",
                "s" to title,
                "a" to artist,
                "d" to q.durationSec.takeIf { it > 0 }?.toString().orEmpty()
            )
        ) ?: return null
        return LyricsParsers.ttml(JSONObject(body).str("ttml"), LyricsSource.BETTERLYRICS.label)
    }

    private suspend fun unison(q: LyricsQuery, title: String, artist: String): LyricsResult? {
        fun parse(body: String?): LyricsResult? {
            val root = JSONObject(body ?: return null)
            val data = root.optJSONObject("data")?.takeIf { root.optBoolean("success") } ?: return null
            val lyrics = data.str("lyrics")
            val source = LyricsSource.UNISON.label
            return when (data.str("format").lowercase()) {
                "ttml" -> LyricsParsers.ttml(lyrics, source)
                "lrc" -> LyricsParsers.lrc(lyrics, source)
                else -> LyricsParsers.plain(lyrics, source)
            }
        }
        val base = "https://unison.boidu.dev/lyrics"
        return parse(get(url(base, "v" to q.videoId)))
            ?: parse(
                get(
                    url(
                        base,
                        "song" to title,
                        "artist" to artist,
                        "duration" to q.durationSec.takeIf { it > 0 }?.toString().orEmpty()
                    )
                )
            )
    }

    private suspend fun limusic(q: LyricsQuery): LyricsResult? {
        if (q.videoId.length != 11) return null
        val root = JSONObject(get("https://lyrics.limusic.app/v1/lyrics/${q.videoId}") ?: return null)
        if (root.str("video_id") != q.videoId || root.optBoolean("instrumental")) return null
        val lines = root.optJSONArray("lines").objects().map { line ->
            val words = line.optJSONArray("words").objects().map {
                LyricWord(it.optLong("start_ms"), it.optLong("end_ms"), it.optString("text").trim(),
                    it.optString("text").endsWith(" "))
            }
            val start = if (line.isNull("time_ms")) words.minOfOrNull { it.startMs } else line.optLong("time_ms")
            val end = if (line.isNull("end_time_ms")) words.maxOfOrNull { it.endMs } else line.optLong("end_time_ms")
            // Word texts carry no spacing flag here; the line text does.
            val text = line.str("text")
            var at = 0
            val spaced = words.map { w ->
                val found = text.indexOf(w.text, at)
                if (found >= 0) at = found + w.text.length
                w.copy(spaceAfter = found < 0 || text.getOrNull(at)?.isWhitespace() == true)
            }
            Triple(start, LyricLine(text, start ?: 0L, end ?: 0L, spaced), start != null)
        }
        val source = LyricsSource.LIMUSIC.label
        val timed = lines.filter { it.third }.map { it.second }
        return if (timed.isNotEmpty()) LyricsParsers.finish(timed, source)
        else LyricsParsers.plain(lines.joinToString("\n") { it.second.text }, source)
    }

    private suspend fun kuGou(q: LyricsQuery, title: String, artist: String): LyricsResult? {
        val keyword = if (artist.isBlank()) title else "$title - $artist"
        val search = get(
            url(
                "https://lyrics.kugou.com/search",
                "ver" to "1", "man" to "yes", "client" to "pc", "keyword" to keyword,
                "duration" to q.durationSec.takeIf { it > 0 }?.let { (it * 1000).toString() }.orEmpty()
            )
        ) ?: return null
        val hit = JSONObject(search).optJSONArray("candidates").objects()
            .filter {
                LyricsParsers.matches(
                    q.title, q.artist, q.durationSec,
                    it.str("song"), it.str("singer"), it.optLong("duration") / 1000
                )
            }
            .minByOrNull { abs(it.optLong("duration") / 1000 - q.durationSec) } ?: return null
        val download = get(
            url(
                "https://lyrics.kugou.com/download",
                "fmt" to "lrc", "charset" to "utf8", "client" to "pc", "ver" to "1",
                "id" to hit.str("id"), "accesskey" to hit.str("accesskey")
            )
        ) ?: return null
        val content = JSONObject(download).str("content")
        if (content.isEmpty()) return null
        val lrc = String(Base64.decode(content, Base64.DEFAULT), Charsets.UTF_8)
        return LyricsParsers.lrc(lrc, LyricsSource.KUGOU.label)
    }

    private suspend fun simpMusic(q: LyricsQuery): LyricsResult? {
        // Its timing follows the video, not the album track.
        if (!q.isVideo) return null
        val root = JSONObject(get("https://api-lyrics.simpmusic.org/v1/${q.videoId}") ?: return null)
        val best = root.optJSONArray("data").objects()
            .filter { q.durationSec <= 0 || abs(it.optLong("durationSeconds") - q.durationSec) <= 10 }
            .minByOrNull { abs(it.optLong("durationSeconds") - q.durationSec) } ?: return null
        val raw = best.str("richSyncLyrics").ifEmpty { best.str("syncedLyrics") }
        return LyricsParsers.lrc(raw, LyricsSource.SIMPMUSIC.label)
    }

    private suspend fun lyricsPlus(q: LyricsQuery, title: String, artist: String): LyricsResult? {
        if (artist.isBlank()) return null
        val mirrors = listOf(
            "https://lyricsplus.prjktla.workers.dev",
            "https://lyricsplus.binimum.org",
            "https://lyricsplus-seven.vercel.app",
        )
        for (mirror in mirrors) {
            val body = try {
                withTimeoutOrNull(4_000L) {
                    get(
                        url(
                            "$mirror/v2/lyrics/get",
                            "title" to title,
                            "artist" to artist,
                            "duration" to q.durationSec.takeIf { it > 0 }?.toString().orEmpty()
                        )
                    )
                }
            } catch (e: IOException) {
                null
            } ?: continue
            parseLyricsPlus(JSONObject(body))?.let { return it }
        }
        return null
    }

    private fun parseLyricsPlus(root: JSONObject): LyricsResult? {
        val wordTimed = !root.str("type").equals("Line", ignoreCase = true)
        val lines = root.optJSONArray("lyrics").objects().map { line ->
            val start = line.optLong("time")
            val syllables = line.optJSONArray("syllabus").objects()
            val words = if (!wordTimed) emptyList() else syllables.mapNotNull {
                val raw = it.optString("text")
                if (raw.isBlank()) return@mapNotNull null
                val from = it.optLong("time")
                LyricWord(from, from + it.optLong("duration"), raw.trim(), raw.last().isWhitespace())
            }
            val text = line.str("text").ifEmpty {
                words.joinToString("") { it.text + if (it.spaceAfter) " " else "" }.trim()
            }
            LyricLine(text, start, start + line.optLong("duration"), words)
        }
        if (lines.none { it.startMs > 0L }) {
            return LyricsParsers.plain(lines.joinToString("\n") { it.text }, LyricsSource.LYRICSPLUS.label)
        }
        return LyricsParsers.finish(lines, LyricsSource.LYRICSPLUS.label)
    }

    private suspend fun netEase(q: LyricsQuery, title: String, artist: String): LyricsResult? {
        val search = get(
            url("https://music.163.com/api/search/get", "s" to "$title $artist".trim(), "type" to "1", "limit" to "10")
        ) ?: return null
        val hit = JSONObject(search).optJSONObject("result")?.optJSONArray("songs").objects()
            .filter { song ->
                val singers = song.optJSONArray("artists").objects().joinToString(", ") { it.str("name") }
                LyricsParsers.matches(
                    q.title, q.artist, q.durationSec,
                    song.str("name"), singers, song.optLong("duration") / 1000
                )
            }
            .minByOrNull { abs(it.optLong("duration") / 1000 - q.durationSec) } ?: return null
        val body = get(
            url("https://music.163.com/api/song/lyric", "id" to hit.str("id"), "lv" to "1", "kv" to "1", "tv" to "-1")
        ) ?: return null
        val lrc = JSONObject(body).optJSONObject("lrc")?.str("lyric").orEmpty()
        return LyricsParsers.lrc(lrc, LyricsSource.NETEASE.label)
    }

    private suspend fun lyricsOvh(title: String, artist: String): LyricsResult? {
        if (artist.isBlank()) return null
        val address = "https://api.lyrics.ovh/v1".toHttpUrl().newBuilder()
            .addPathSegment(artist).addPathSegment(title).build().toString()
        val body = get(address) ?: return null
        return LyricsParsers.plain(JSONObject(body).str("lyrics"), LyricsSource.LYRICSOVH.label)
    }
}
