package tv.own.owntv.core.ui.stage

import java.util.Locale
import tv.own.owntv.core.database.entity.SourceEntity

/**
 * The short outlined mark that says which playlist a row comes from ("GOLD"), and its colour as an
 * ARGB long (core has no Compose `Color`; each app wraps it once). Shared by the TV and the phone.
 */
data class PlaylistMark(val text: String, val argb: Long) {
    companion object {
        /**
         * The first four letters of the playlist's name, upper-case, after dropping a
         * leading "IPTV" or "TV" word and every separator — IPTV_GOLD → GOLD, Junior → JUNI, X → X. A
         * prefix only counts as a whole word, so "Tvoli" keeps its T; a name that is nothing but the
         * prefix keeps it.
         *
         * The colour comes from [Palette] by [index]: the playlist's place by age (see [forSources]).
         */
        internal fun of(name: String, index: Int): PlaylistMark = PlaylistMark(textOf(name), Palette[Math.floorMod(index, Palette.size)])

        /**
         * The marks of a list of playlists, by id. The colours go by the playlists' age, not by their place
         * in the list, so they stay distinct and moving a playlist never recolours one.
         */
        fun forSources(sources: List<SourceEntity>, nameOf: (SourceEntity) -> String = { it.name }): Map<Long, PlaylistMark> =
            sources.sortedWith(compareBy({ it.createdAt }, { it.id }))
                .withIndex().associate { (i, s) -> s.id to of(nameOf(s), i) }

        internal fun textOf(name: String): String {
            val words = name.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
            val kept = words.dropWhile { it.equals("IPTV", ignoreCase = true) || it.equals("TV", ignoreCase = true) }
                .ifEmpty { words }
            val letters = kept.joinToString("").uppercase(Locale.ROOT)
            val end = if (letters.codePointCount(0, letters.length) <= 4) letters.length else letters.offsetByCodePoints(0, 4)
            return letters.substring(0, end)
        }

        /** The first three are the Stage palette's; the rest continue its spacing round the colour wheel. */
        private val Palette = listOf(
            0xFFE8B64AL,
            0xFF6FB0FFL,
            0xFFFF8A7AL,
            0xFF7BE3A4L,
            0xFFC792FFL,
            0xFF52DBC8L,
        )
    }
}
