package tv.own.owntv.core.timeshift

/**
 * A media playlist for the timeshift ring — the shape ExoPlayer actually supports for live seeking.
 *
 * Why this exists: ExoPlayer reads a growing `.ts` as a file whose duration is fixed at first read and clamps
 * seeks to that window (androidx/media #320: *"ExoPlayer always return me to 6 minutes even if the file has
 * now 12 minutes"*). Every live open we make is that shape, so a rewind, a rejoin, a resume and a mid-stream
 * reconnect are all seeks into a file whose length the parser believes is frozen — the documented root of the
 * torn-start and behind-live-drift failures.
 *
 * Only **complete** pieces are listed. That is the whole point: a segment appears in the playlist only once
 * the downloader has closed it, so a player can never begin inside a half-written piece — the failure that
 * answered `ERROR_CODE_PARSING_CONTAINER_MALFORMED` on the S22 at 2026-12-14 4:32:20.
 *
 * Pure by design, so the rules below are unit-tested rather than argued about.
 */
object HlsPlaylist {

    /** One listed segment: which piece, and how long it really runs. */
    data class Segment(val index: Long, val durationMs: Long)

    /**
     * The document for [segments], oldest first.
     *
     * [segments] must be complete pieces in ring order and must all still exist — a listed piece the ring has
     * dropped is a 404 on refresh, which a live player treats as a dead stream. Durations are printed to the
     * millisecond; `EXT-X-TARGETDURATION` is rounded **up** so no segment is ever longer than the declaration,
     * which is the one arithmetic error that makes players stall at a segment boundary.
     */
    fun text(segments: List<Segment>): String {
        require(segments.isNotEmpty()) { "an empty playlist is answered with 503, never with this document" }
        val target = ((segments.maxOf { it.durationMs } + 999) / 1000).coerceAtLeast(1)
        return buildString {
            append("#EXTM3U\n")
            append("#EXT-X-VERSION:3\n")
            append("#EXT-X-TARGETDURATION:").append(target).append('\n')
            append("#EXT-X-MEDIA-SEQUENCE:").append(segments.first().index).append('\n')
            // No #EXT-X-ENDLIST: the ring grows, so this playlist is live and the player refreshes it.
            for (s in segments) {
                append("#EXTINF:").append(seconds(s.durationMs)).append(",\n")
                append(s.index).append(".ts\n")
            }
        }
    }

    /** `8.000` — three decimals, the resolution HLS players assume. */
    private fun seconds(ms: Long): String {
        val whole = ms / 1000
        val frac = ms % 1000
        return "$whole.${frac.toString().padStart(3, '0')}"
    }

    /**
     * How many segments a media playlist may list. A stop, not a window.
     *
     * The ring already trims itself to the rewind length, so the honest document lists **everything
     * still held** — that is what lets a viewer scrub the whole copy the setting promises instead of
     * the 80 seconds a 40-segment cap allowed with a healthy feed's ~2 s pieces (measured on the onn
     * 2026-12-20: 40 segments, ~82 s, against a 15-minute setting). The cap only exists so a
     * pathologically long piece list cannot make a refresh expensive; 600 pieces is 20 minutes at
     * 2 s and several hours at the long pieces a starved feed cuts, so it never binds in practice.
     */
    const val WINDOW = 600
}
