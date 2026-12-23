package com.homektv.tv.player

/**
 * 轻量级 LRC 时间轴解析器，支持一行多个时间戳与增强逐字时间标签。
 * 同时捕获行尾空时间戳 `<mm:ss.xxx>` 作为显式 [LyricLine.endMs]，确保扫光精准停在尾音结束处。
 */
data class LyricWord(val startMs: Long, val text: String)
data class LyricLine(
    val startMs: Long,
    val text: String,
    val words: List<LyricWord> = emptyList(),
    val endMs: Long? = null,
)

/** LRC lyric parser and timestamp conversion utilities. / LRC 歌词解析与时间戳转换工具。 */
object LrcParser {
    private val lineTag = Regex("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?]")
    private val wordTag = Regex("<(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?>")
    private val offsetTag = Regex("^\\s*\\[offset\\s*:\\s*([+-]?\\d+)\\s*]\\s*$", RegexOption.IGNORE_CASE)

    fun parse(raw: String): List<LyricLine> {
        val cleaned = raw.removePrefix("\uFEFF")
        val offsetMs = extractOffsetMs(cleaned)
        val applyOffset: (Long) -> Long = { ms -> (ms - offsetMs).coerceAtLeast(0L) }
        return cleaned.lineSequence().flatMap { line ->
            val trimmed = line.trim()
            if (offsetTag.matches(trimmed)) return@flatMap emptySequence()
            val lineMatches = lineTag.findAll(trimmed).toList()
            if (lineMatches.isEmpty()) return@flatMap emptySequence()
            val content = trimmed.substring(lineMatches.last().range.last + 1).trim()
            val matches = wordTag.findAll(content).toList()
            val segments = matches.mapIndexed { index, tagMatch ->
                val end = matches.getOrNull(index + 1)?.range?.first ?: content.length
                LyricWord(applyOffset(toMillis(tagMatch)), content.substring(tagMatch.range.last + 1, end))
            }
            val trailingEndMs = segments.lastOrNull()?.takeIf { it.text.isEmpty() }?.startMs
            val words = segments.filter { it.text.isNotBlank() }
            val text = content.replace(wordTag, "").trim()
            lineMatches.asSequence().map {
                val start = applyOffset(toMillis(it))
                LyricLine(start, text, words, trailingEndMs?.takeIf { end -> end > start })
            }
        }.filter { it.text.isNotBlank() }.sortedBy { it.startMs }.toList()
    }

    private fun extractOffsetMs(raw: String): Long {
        var offset = 0L
        raw.lineSequence().forEach { line ->
            val m = offsetTag.matchEntire(line.trim())
            if (m != null) {
                offset = m.groupValues[1].toLongOrNull() ?: offset
            }
        }
        return offset
    }

    private fun toMillis(match: MatchResult): Long {
        val fraction = match.groupValues[3]
            .let { if (it.isEmpty()) 0 else it.padEnd(3, '0').take(3).toLong() }
        return (match.groupValues[1].toLong() * 60 + match.groupValues[2].toLong()) * 1000 + fraction
    }
}
