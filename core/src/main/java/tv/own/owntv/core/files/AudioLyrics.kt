package tv.own.owntv.core.files

import tv.own.owntv.core.R

data class LyricLine(val text: String, val timestampMs: Long? = null)

enum class LyricsSource(val labelRes: Int) {
    FILE(R.string.audio_source_file),
    LRCLIB(R.string.audio_source_online),
    JELLYFIN(R.string.setup_jellyfin),
}

data class AudioLyrics(val lines: List<LyricLine>, val source: LyricsSource) {
    fun currentLine(positionMs: Long): Int =
        lines.indexOfLast { (it.timestampMs ?: Long.MAX_VALUE) <= positionMs }

    companion object {
        private val timestamp = Regex("""\[(\d{1,4}):(\d{2})(?:[.:](\d{1,3}))?]""")
        private val metadata = Regex("""^\[[a-z]+:.*]$""", RegexOption.IGNORE_CASE)
        private val offset = Regex("""^\[offset:([+-]?\d+)]$""", RegexOption.IGNORE_CASE)

        fun parse(text: String, source: LyricsSource): AudioLyrics? {
            val rows = text.removePrefix("\uFEFF").lineSequence().map(String::trim).toList()
            val shift = rows.firstNotNullOfOrNull { offset.matchEntire(it)?.groupValues?.get(1)?.toLongOrNull() }
                ?.coerceIn(-3_600_000, 3_600_000) ?: 0L
            val timed = rows.flatMap { row ->
                val tags = timestamp.findAll(row).toList()
                if (tags.isEmpty()) return@flatMap emptyList()
                val words = row.substring(tags.last().range.last + 1).trim()
                tags.mapNotNull { tag ->
                    val minutes = tag.groupValues[1].toLong()
                    val seconds = tag.groupValues[2].toInt()
                    if (seconds >= 60) return@mapNotNull null
                    val millis = tag.groupValues[3].padEnd(3, '0').toInt()
                    LyricLine(words, (minutes * 60_000 + seconds * 1_000 + millis + shift).coerceAtLeast(0))
                }
            }.sortedBy { it.timestampMs }
            val lines = if (timed.isNotEmpty()) timed else rows.filter { it.isNotBlank() && !metadata.matches(it) }.map { LyricLine(it) }
            return lines.takeIf { it.any { line -> line.text.isNotBlank() } }?.let { AudioLyrics(it, source) }
        }
    }
}
