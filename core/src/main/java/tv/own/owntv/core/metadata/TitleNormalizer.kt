package tv.own.owntv.core.metadata

/**
 * Cleans messy IPTV VOD titles into a searchable query + an extracted year. Providers ship
 * titles like `EN| The Movie Name (2021) [HD] (MULTI-SUB)` — prefixes, quality tags, country flags and
 * embedded years all confuse a TMDB search. This strips the noise; the shared matcher then searches TMDB.
 *
 * Pure and stateless so it's trivially unit-testable.
 */
object TitleNormalizer {

    data class Normalized(val query: String, val year: Int?)

    // Leading provider/language tag ending in a pipe or colon, e.g. "EN|", "4K|", "AR:", "VIP:",
    // or hyphenated compound tags like "AR-ST:", "AR-EG:", "4K-AR:" (see [stripPipeTag]).
    // Applied repeatedly to peel stacked tags ("EN| 4K| Movie" → "Movie").
    private val PIPE_TAG = Regex("""^\s*([A-Z0-9+]{1,8}(?:-[A-Z0-9+]{1,8}){0,2})\s*[|:]\s*""")

    // Upper-case words a compound tag is made of besides two-letter codes and anything with a digit.
    private val TAG_WORDS = "HD SD FHD UHD HEVC VIP MULTI SUB DUB LAT".split(' ').toSet()

    // Leading provider/quality prefix that ends at a " - " separator, e.g. "4K-OSN+ - Title",
    // "VIP - 4K - Title", "OSN - Title". The captured prefix is all uppercase/digits/+/-, so a normal
    // Title-Case title ("Gangs of London", "Mission: Impossible") is never matched. To avoid eating a
    // genuinely upper-case multi-word title ("MAD MAX - Fury Road"), we only strip when the prefix looks
    // provider-ish: it contains a digit or '+', OR it is a single token (see [stripDashPrefix]).
    private val DASH_PREFIX = Regex("""^\s*([0-9A-Z][0-9A-Z+\-]*(?:\s+[0-9A-Z+\-]+)*)\s+[-–—]\s+""")

    // Bracketed / parenthesised tags: [HD], (MULTI-SUB), {1080p}. Years in parens are handled separately.
    private val BRACKET_TAG = Regex("""[\[{(][^\[\]{}()]*[\]})]""")

    // Standalone quality / release markers anywhere in the title.
    private val QUALITY_MARKER = Regex(
        "(?i)\\b(4k|uhd|fhd|hd|sd|hevc|h\\.?265|h\\.?264|x265|x264|hdr10?\\+?|dolby|atmos|" +
            "multi[- ]?sub|multisub|dual[- ]?audio|remux|web[- ]?dl|webrip|bluray|bdrip|dvdrip|hdrip|" +
            "imax|extended|uncut|remastered|vip|" +
            "vostfr|vost|vf|subbed|dubbed|dublado|legendado|castellano|truefrench|hdlight|" +
            // [257]\.1 needs the literal dot so "Area 51" / "Formula 51" are never touched.
            "10bit|8bit|60fps|50fps|aac|e?ac3|dts|ddp?|[257]\\.1|hdtc|hdcam|camrip)\\b"
    )

    // Trailing season/episode tail on a series name: "Breaking Bad S05", "Loki Season 2",
    // "Dark Staffel 1", "Casa Temporada 3 E04". The bare "s" form must sit directly against the
    // number (S05) so possessives ("Ocean's 8") and plural words are never eaten.
    private val SEASON_EPISODE_TAIL = Regex(
        "(?i)[\\s\\-–—:._]*(?:(?:season|saison|temporada|staffel)\\s*\\d{1,2}|s\\d{1,2})" +
            "(?:\\s*(?:e|ep|episode|x)\\s*\\d{1,4})?\\s*$"
    )

    // Trailing UPPERCASE language tag providers append ("Movie Name FR", "Show LAT").
    // Case-sensitive on purpose: a title-case word like "Fr"/"Sub" is never touched, and the risky
    // real-word codes (IT, US) are deliberately excluded.
    private val TRAILING_LANG_TAG = Regex("""\s+(?:FR|EN|DE|ES|PT|NL|PL|TR|AR|RU|LAT|SUB|DUB|MULTI)$""")

    // Trailing upper-case cinema-recording tag after a dash ("Tum Mere Ho - CAM", "Film - HDTS"): a bare
    // "CAM" is not a QUALITY_MARKER because it is a real word ("Cam", "Cam Girl"), so only the
    // dash-separated, upper-case form at the very end is treated as a tag.
    private val TRAILING_RELEASE_TAG = Regex("""\s+[-–—]\s+(?:CAM|TS|HDTS|TC|PRE-?DVD)$""")

    // A 4-digit year, optionally in parens/brackets: (2021), [1999], 2015.
    private val YEAR = Regex("""[\[(]?\b(19\d{2}|20\d{2})\b[\])]?""")

    // Trailing junk separators/flags left after stripping.
    private val EMOJI_FLAG = Regex("""[🇦-🇿]""")
    private val MULTI_SPACE = Regex("""\s{2,}""")
    private val EDGE_JUNK = Regex("""^[\s\-–—|:._]+|[\s\-–—|:._]+$""")

    fun normalize(raw: String): Normalized {
        if (raw.isBlank()) return Normalized("", null)
        // A no-break space is not `\s` to these patterns, and some panels put one after "FR -".
        var s = if (raw.indexOfAny(ODD_SPACES) < 0) raw else raw.map { if (it in ODD_SPACES) ' ' else it }.joinToString("")

        // 1. Extract a year (prefer the last 4-digit year — series often carry a leading channel number).
        val year = YEAR.findAll(s).mapNotNull { it.groupValues[1].toIntOrNull() }
            .lastOrNull()?.takeIf { it in 1900..2099 }

        // 2. Strip leading provider/language tags repeatedly: pipe/colon tags first ("EN| 4K| Movie"),
        //    then provider prefixes that end at a " - " separator ("4K-OSN+ - Gangs of London").
        var prev: String
        do { prev = s; s = stripPipeTag(s); s = stripDashPrefix(s) } while (s != prev)

        // 3. Remove bracketed tags, quality markers, flags, and any remaining year token.
        s = s.replace(BRACKET_TAG, " ")
            .replace(QUALITY_MARKER, " ")
            .replace(YEAR, " ")
            .replace(EMOJI_FLAG, " ")

        // 3b. Peel trailing season/episode tails and language tags (repeatedly — "Show S01 FR"),
        //     but never down to an empty query (a title that IS just "S01E01" stays as-is).
        val beforeTails = s
        do {
            prev = s
            s = stripReleaseTag(s.trimEnd().replace(SEASON_EPISODE_TAIL, "").replace(TRAILING_LANG_TAG, ""))
        } while (s != prev)
        if (s.isBlank()) s = beforeTails

        // 3c. A translation after a Latin-script title ("Red Sonja سونیای سرخ") is not part of the
        //     title TMDB knows, and sent along it matches nothing. A title with no Latin letter at all
        //     is left whole.
        s = stripTrailingOtherScript(s)

        // 4. Collapse separators/whitespace and trim edge junk.
        s = s.replace('_', ' ').replace('.', ' ')
            .replace(MULTI_SPACE, " ")
            .replace(EDGE_JUNK, "")
            .trim()

        return Normalized(s, year)
    }

    /**
     * The release-tag pattern needs a dash, and most titles have none. This runs for every
     * title a sync writes (through the catalogue parser), and every regex call is a trip into ICU, so
     * the cheap scan decides first.
     */
    private fun stripReleaseTag(s: String): String =
        if (s.indexOfAny(DASHES) < 0) s else s.replace(TRAILING_RELEASE_TAG, "")

    private val DASHES = charArrayOf('-', '–', '—')

    /** Cuts what follows the last Latin-script word when that tail holds letters of another script. */
    private fun stripTrailingOtherScript(s: String): String {
        val last = s.indexOfLast { it.isLetter() && Character.UnicodeScript.of(it.code) == Character.UnicodeScript.LATIN }
        if (last < 0) return s
        var end = last + 1
        while (end < s.length && !s[end].isWhitespace()) end++
        val other = s.substring(end).indexOfFirst { it.isLetter() }
        return if (other < 0) s else s.substring(0, end + other).trimEnd()
    }

    private val ODD_SPACES = charArrayOf('\u00A0', '\u2007', '\u202F')

    /**
     * Strip one leading "TAG|" or "TAG:". A tag joined by hyphens ("AR-ST:", "4K-OSN+:") counts only
     * when every part looks like a tag — a two-letter code, a quality word, or something with a digit
     * or '+' — so an upper-case title such as "X-MEN: Apocalypse" keeps its name.
     */
    private fun stripPipeTag(s: String): String {
        val m = PIPE_TAG.find(s) ?: return s
        val parts = m.groupValues[1].split('-')
        val tag = parts.size == 1 || parts.all { part ->
            part.length == 2 || part in TAG_WORDS || part.any { it.isDigit() || it == '+' }
        }
        return if (tag) s.substring(m.value.length) else s
    }

    /**
     * Strip one leading "PROVIDER - " prefix when it looks provider-ish. Only strips if the matched prefix
     * contains a digit or '+' (e.g. "4K-OSN+", "1080P VIP") or is a single token (e.g. "OSN", "EN") — so a
     * genuine upper-case multi-word title like "MAD MAX - Fury Road" is preserved.
     */
    private fun stripDashPrefix(s: String): String {
        val m = DASH_PREFIX.find(s) ?: return s
        val prefix = m.groupValues[1].trim()
        val provider = prefix.any { it.isDigit() || it == '+' } || !prefix.contains(' ')
        return if (provider) s.substring(m.value.length) else s
    }
}
