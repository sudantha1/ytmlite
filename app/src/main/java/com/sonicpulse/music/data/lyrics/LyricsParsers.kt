package com.sonicpulse.music.data.lyrics

import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs

data class LyricWord(val startMs: Long, val endMs: Long, val text: String, val spaceAfter: Boolean = true)

data class LyricLine(
    val text: String,
    val startMs: Long = 0L,
    val endMs: Long = 0L,
    val words: List<LyricWord> = emptyList(),
)

data class LyricsResult(
    val lines: List<LyricLine>,
    val isSynced: Boolean,
    val source: String = "YouTube Music",
) {
    /** 0 = plain text, 1 = line synced, 2 = word synced. */
    val timing: Int
        get() = when {
            !isSynced -> 0
            lines.any { it.words.isNotEmpty() } -> 2
            else -> 1
        }
}

object LyricsParsers {

    private val lineTag = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")
    private val wordTag = Regex("""<(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?>""")
    private val offsetTag = Regex("""\[offset:\s*([+-]?\d+)\s*]""", RegexOption.IGNORE_CASE)
    private val creditLine = Regex(
        """^(作词|作曲|编曲|制作人|词|曲|填词|混音|录音|监制|Lyrics by|Composed by|Written by|Composer|Arranger|Producer|Synced by)\s*[:：]?.*""",
        RegexOption.IGNORE_CASE,
    )

    private fun tagMs(m: MatchResult): Long =
        m.groupValues[1].toLong() * 60_000L + m.groupValues[2].toLong() * 1_000L +
            m.groupValues[3].padEnd(3, '0').toLong()

    /** LRC and enhanced (word tagged) LRC. Text without any time tag becomes plain lyrics. */
    fun lrc(raw: String, source: String): LyricsResult? {
        val offset = offsetTag.find(raw)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val timed = ArrayList<LyricLine>()
        val plain = ArrayList<LyricLine>()
        for (rawLine in raw.lines()) {
            val line = rawLine.trim()
            var at = 0
            val starts = ArrayList<Long>()
            while (true) {
                val m = lineTag.matchAt(line, at) ?: break
                starts += tagMs(m)
                at = m.range.last + 1
            }
            val body = line.substring(at).trim()
            if (starts.isEmpty()) {
                if (body.isNotEmpty() && !body.startsWith("[")) plain += LyricLine(body)
                continue
            }
            val tags = wordTag.findAll(body).toList()
            val words = ArrayList<LyricWord>()
            tags.forEachIndexed { i, tag ->
                val next = tags.getOrNull(i + 1)
                val piece = body.substring(tag.range.last + 1, next?.range?.first ?: body.length)
                if (piece.isBlank()) return@forEachIndexed
                val start = tagMs(tag)
                val end = next?.let(::tagMs) ?: (start + 500L)
                val w = (start - offset).coerceAtLeast(0L)
                words += LyricWord(w, (end - offset).coerceAtLeast(w), piece.trim(), piece.last().isWhitespace())
            }
            val text = body.replace(wordTag, "").replace(Regex("\\s+"), " ").trim()
            if (creditLine.matches(text)) continue
            starts.forEach { start ->
                timed += LyricLine(text, (start - offset).coerceAtLeast(0L), words = words)
            }
        }
        if (timed.isNotEmpty()) {
            return finish(timed, source)
        }
        return plain.takeIf { it.isNotEmpty() }?.let { LyricsResult(it, false, source) }
    }

    /** Sorts, fills missing end times and marks long silences. */
    fun finish(lines: List<LyricLine>, source: String): LyricsResult? {
        val sorted = lines.sortedBy { it.startMs }
        if (sorted.none { it.text.isNotBlank() }) return null
        val filled = sorted.mapIndexed { i, l ->
            if (l.endMs > l.startMs) l
            else l.copy(endMs = l.words.lastOrNull()?.endMs ?: sorted.getOrNull(i + 1)?.startMs ?: (l.startMs + 5_000L))
        }
        return LyricsResult(filled, true, source)
    }

    fun plain(raw: String, source: String): LyricsResult? =
        raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
            .takeIf { it.isNotEmpty() }
            ?.let { list -> LyricsResult(list.map { LyricLine(it) }, false, source) }

    // ---- TTML (BetterLyrics, lrc.red, Unison) ----

    fun ttmlTime(value: String): Long? {
        val v = value.trim()
        if (v.isEmpty()) return null
        val seconds = if (v.endsWith("ms")) {
            v.dropLast(2).toDoubleOrNull()?.div(1000.0)
        } else {
            v.removeSuffix("s").split(':').fold(0.0 as Double?) { total, part ->
                val n = part.toDoubleOrNull()
                if (total == null || n == null) null else total * 60.0 + n
            }
        }
        return seconds?.let { Math.round(it * 1000.0) }
    }

    fun ttml(raw: String, source: String): LyricsResult? {
        if (raw.length > 1_048_576 || raw.contains("<!DOCTYPE", ignoreCase = true)) return null
        val doc = runCatching {
            DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(InputSource(StringReader(raw)))
        }.getOrNull() ?: return null
        val paragraphs = doc.getElementsByTagName("p")
        val timed = ArrayList<LyricLine>()
        val untimed = ArrayList<LyricLine>()
        for (i in 0 until paragraphs.length) {
            val p = paragraphs.item(i) as Element
            val text = StringBuilder()
            val words = ArrayList<LyricWord>()
            collect(p, text, words)
            val clean = text.toString().replace(Regex("\\s+"), " ").trim()
            if (clean.isEmpty()) continue
            val start = ttmlTime(p.getAttribute("begin")) ?: words.minOfOrNull { it.startMs }
            if (start == null) {
                untimed += LyricLine(clean)
                continue
            }
            val end = ttmlTime(p.getAttribute("end")) ?: words.maxOfOrNull { it.endMs } ?: 0L
            timed += LyricLine(clean, start, end, words.sortedBy { it.startMs })
        }
        if (timed.isNotEmpty()) return finish(timed, source)
        return untimed.takeIf { it.isNotEmpty() }?.let { LyricsResult(it, false, source) }
    }

    private fun collect(node: Node, text: StringBuilder, words: MutableList<LyricWord>) {
        val children = node.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            if (child.nodeType == Node.TEXT_NODE) {
                val value = child.nodeValue.orEmpty()
                text.append(value)
                if (value.isNotEmpty() && value.first().isWhitespace() && words.isNotEmpty()) {
                    words[words.lastIndex] = words.last().copy(spaceAfter = true)
                }
            } else if (child is Element) {
                val role = child.getAttribute("ttm:role")
                if (role == "x-translation" || role == "x-roman") continue
                val start = ttmlTime(child.getAttribute("begin"))
                val end = ttmlTime(child.getAttribute("end"))
                val hasElementChild = (0 until child.childNodes.length)
                    .any { child.childNodes.item(it) is Element }
                if (start != null && end != null && !hasElementChild) {
                    val value = child.textContent.orEmpty()
                    text.append(value)
                    if (value.isNotBlank()) {
                        words += LyricWord(start, end, value.trim(), value.last().isWhitespace())
                    }
                } else {
                    collect(child, text, words)
                }
            }
        }
    }

    // ---- Candidate matching ----

    private val noise = Regex(
        """[(\[【][^)\]】]*(official|video|audio|lyrics?|visuali[sz]er|remaster|hd|4k|feat\.?|ft\.?)[^)\]】]*[)\]】]""",
        RegexOption.IGNORE_CASE,
    )
    private val variants = listOf("remix", "live", "acoustic", "instrumental", "karaoke", "slowed", "sped up", "reverb", "nightcore")

    fun cleanTitle(title: String): String =
        title.replace(noise, " ")
            .replace(Regex("""\s+(feat\.?|ft\.?)\s.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*\|.*$"""), "")
            .replace(Regex("\\s+"), " ").trim()
            .ifEmpty { title.trim() }

    fun cleanArtist(artist: String): String =
        artist.substringBefore(" • ").removeSuffix(" - Topic").removeSuffix("VEVO").trim()

    private fun norm(s: String): String =
        s.lowercase().replace(Regex("""[^\p{L}\p{M}\p{N}]+"""), " ").trim()

    private fun tokens(artist: String): List<String> =
        artist.split(Regex("""[,&/+、]|\s(feat\.?|ft\.?|and|x|with)\s""", RegexOption.IGNORE_CASE))
            .map(::norm).filter { it.isNotEmpty() }

    /** Rejects a different song, a different artist, another variant or a duration over 10 s apart. */
    fun matches(
        title: String,
        artist: String,
        durationSec: Long,
        candTitle: String,
        candArtist: String,
        candDurationSec: Long,
    ): Boolean {
        val a = norm(cleanTitle(title))
        val b = norm(cleanTitle(candTitle))
        if (a.isEmpty() || b.isEmpty()) return false
        val sameTitle = a == b || (minOf(a.length, b.length) >= 4 && (" $a ".contains(" $b ") || " $b ".contains(" $a ")))
        if (!sameTitle) return false
        if (variants.any { (" ${norm(title)} ".contains(" $it ")) != (" ${norm(candTitle)} ".contains(" $it ")) }) return false
        val wanted = tokens(cleanArtist(artist))
        val got = tokens(candArtist)
        if (wanted.isNotEmpty() && got.isNotEmpty() &&
            wanted.none { w -> got.any { g -> w == g || (w.length >= 4 && g.length >= 4 && (w in g || g in w)) } }
        ) return false
        return durationSec <= 0L || candDurationSec <= 0L || abs(durationSec - candDurationSec) <= 10L
    }
}
