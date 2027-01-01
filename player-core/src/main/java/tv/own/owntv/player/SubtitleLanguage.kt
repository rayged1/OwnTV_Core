package tv.own.owntv.player

import tv.own.owntv.core.player.TrackLanguages
import java.util.Locale

/** Matches ISO-639-1/2 and regional tags (for example eng, en, and en-US). */
internal fun subtitleLanguageMatches(preferred: String, actual: String?): Boolean {
    if (preferred.isBlank() || actual.isNullOrBlank()) return false
    return languageIdentity(preferred) == languageIdentity(actual)
}

private fun languageIdentity(code: String): String {
    val raw = code.trim().replace('_', '-').lowercase(Locale.ROOT)
    val normalized = TrackLanguages.BIBLIOGRAPHIC_TO_TERMINOLOGY[raw.substringBefore('-')]
        ?.let { it + raw.removePrefix(raw.substringBefore('-')) } ?: raw
    val locale = Locale.forLanguageTag(normalized)
    return runCatching { locale.isO3Language.lowercase(Locale.ROOT) }
        .getOrNull()
        .takeUnless { it.isNullOrBlank() }
        ?: normalized.substringBefore('-')
}

/**
 * An mpv `alang` / `slang` value for one preferred language: every spelling a track may carry, since
 * mpv compares the text. "deu" → "deu,ger,de". Blank stays blank (no preference).
 */
internal fun mpvLanguageList(code: String): String {
    val t = code.trim().lowercase(Locale.ROOT)
    if (t.isEmpty()) return ""
    val b = TrackLanguages.BIBLIOGRAPHIC_TO_TERMINOLOGY.entries.firstOrNull { it.value == t }?.key
    return listOfNotNull(t, b, TrackLanguages.twoLetter(t)).distinct().joinToString(",")
}
