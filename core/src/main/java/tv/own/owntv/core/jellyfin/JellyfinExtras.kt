package tv.own.owntv.core.jellyfin

import org.json.JSONObject
import tv.own.owntv.core.files.AudioLyrics
import tv.own.owntv.core.files.LyricLine
import tv.own.owntv.core.files.LyricsSource
import tv.own.owntv.core.skip.RawSkipSegment
import tv.own.owntv.core.skip.SkipKind

internal fun readJellyfinLyrics(data: JSONObject): AudioLyrics? {
    val tracks = data.objects("Tracks")
    val track = tracks.firstOrNull { it.optString("Type") == "Main" } ?: tracks.firstOrNull() ?: data
    val lines = track.objects("Lyrics").ifEmpty { track.objects("Lines") }.mapNotNull { line ->
        val text = line.optString("Text").takeUnless { line.isNull("Text") } ?: return@mapNotNull null
        LyricLine(text, line.optLong("Start", -1L).takeIf { it >= 0L }?.div(10_000L))
    }
    return lines.takeIf { it.any { line -> line.text.isNotBlank() } }?.let { AudioLyrics(it, LyricsSource.JELLYFIN) }
}

internal fun readJellyfinSegments(data: JSONObject): List<RawSkipSegment> = data.objects("Items").mapNotNull { part ->
    val kind = when (part.optString("Type")) {
        "Intro" -> SkipKind.INTRO
        "Outro" -> SkipKind.CREDITS
        "Recap" -> SkipKind.RECAP
        "Preview" -> SkipKind.PREVIEW
        else -> return@mapNotNull null
    }
    val start = part.optLong("StartTicks", -1L)
    val end = part.optLong("EndTicks", -1L)
    if (start < 0 || end <= start) return@mapNotNull null
    RawSkipSegment(kind, start / 10_000L, end / 10_000L)
}
