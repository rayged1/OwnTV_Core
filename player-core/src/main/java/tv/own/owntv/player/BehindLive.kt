package tv.own.owntv.player

import org.json.JSONObject

/**
 * How far a live stream is behind where it normally plays.
 *
 * Every live stream runs some way behind its newest picture on purpose: a playlist starts a few segments
 * back, a panel opens a `.ts` channel with a burst of 20–30 s. That is not "behind live", so the delay of
 * the first [SETTLE_MS] is taken as normal and only what comes on top of it (a pause, a stall) counts.
 * The largest delay of that time is used: a playlist's delay goes up and down by a segment, and a lower one
 * would read a healthy channel as late.
 *
 * Each engine feeds it from its own events, at no cost of its own; the players ask [behindMs] once a second,
 * and only while they show it. Main thread only. A data class, so a stream state holding a fresh one equals a
 * fresh state.
 */
internal data class BehindLive(
    private var normalMs: Long? = null,
    private var firstAtMs: Long = 0L,
    private var settled: Boolean = false,
    private var shown: Boolean = false,
    private var pausedAtMs: Long = 0L,
    private var pausedDelayMs: Long = 0L,
    private var unreadMs: Long = 0L,
    private var fullDelayMs: Long = 0L,
) {
    /** The stream is [delayMs] behind its newest picture. A pause ends the settling, or its time would count as normal. */
    fun sample(delayMs: Long, playing: Boolean, nowMs: Long) {
        // The buffer is no longer full: the player has read up to the newest picture, so it tells the whole delay again.
        if (playing && pausedAtMs == 0L && delayMs < fullDelayMs - DRAINED_MS) unreadMs = 0L
        if (settled) return
        val normal = normalMs
        if (normal == null) {
            if (!playing) return
            firstAtMs = nowMs
            normalMs = delayMs
        } else if (!playing || nowMs - firstAtMs >= SETTLE_MS) {
            settled = true
        } else {
            normalMs = maxOf(normal, delayMs)
        }
    }

    /**
     * The stream was paused with [delayMs] buffered. A player that measures its delay by its buffer stops
     * reading when that is full, so in a longer pause the delay grows on the server where it cannot see it.
     */
    fun paused(delayMs: Long?, nowMs: Long) {
        if (delayMs == null || pausedAtMs != 0L) return
        pausedAtMs = nowMs
        pausedDelayMs = delayMs
    }

    /** It plays again: the part of the pause the buffer did not take in stays behind the buffer. */
    fun resumed(delayMs: Long?, nowMs: Long) {
        if (pausedAtMs == 0L) return
        unreadMs = unread(delayMs, nowMs)
        fullDelayMs = delayMs ?: pausedDelayMs
        pausedAtMs = 0L
    }

    /** How much television lies between the end of the buffer and the newest picture because of a pause. */
    fun unread(delayMs: Long?, nowMs: Long): Long {
        if (pausedAtMs == 0L) return unreadMs
        val taken = (delayMs ?: pausedDelayMs) - pausedDelayMs
        return unreadMs + (nowMs - pausedAtMs - taken).coerceAtLeast(0L)
    }

    /** The delay this stream normally has; null before anything is known. */
    val normalDelayMs: Long? get() = normalMs

    /**
     * What to show for a stream [delayMs] behind its newest picture: null at live, while the stream settles
     * and when the delay cannot be measured. It appears at [SHOW_MS] and stays until under [HIDE_MS], so it does not flicker.
     */
    fun behindMs(delayMs: Long?, nowMs: Long): Long? {
        val normal = normalMs
        if (delayMs == null || normal == null || (!settled && nowMs - firstAtMs < SETTLE_MS)) return null
        val behind = delayMs - normal + unread(delayMs, nowMs)
        shown = behind >= if (shown) HIDE_MS else SHOW_MS
        return behind.takeIf { shown }
    }

    companion object {
        const val SETTLE_MS = 20_000L
        const val SHOW_MS = 10_000L
        const val HIDE_MS = 5_000L

        /** A buffer this much smaller than at the end of the pause is not full any more. */
        private const val DRAINED_MS = 3_000L

        /** What stays in front of the picture at least after a jump inside mpv's cache. */
        private const val MIN_MARGIN_MS = 3_000L

        /**
         * Where in its cache mpv has to jump for the normal delay, in ms, or null when the jump would leave
         * what is cached: a live server cannot be asked to seek. [cacheState] is mpv's
         * `demuxer-cache-state`; [positionMs] is what is on screen.
         */
        fun mpvJumpTarget(cacheState: String?, positionMs: Long, normalDelayMs: Long?): Long? {
            val ranges = runCatching { JSONObject(cacheState.orEmpty()).optJSONArray("seekable-ranges") }.getOrNull() ?: return null
            for (i in 0 until ranges.length()) {
                val range = ranges.optJSONObject(i) ?: continue
                val start = range.optDouble("start") * 1000
                val end = range.optDouble("end") * 1000
                if (start.isNaN() || end.isNaN() || positionMs < start - 1_000 || positionMs > end) continue
                val target = end.toLong() - maxOf(normalDelayMs ?: 0L, MIN_MARGIN_MS)
                return target.takeIf { it > positionMs }
            }
            return null
        }
    }
}
