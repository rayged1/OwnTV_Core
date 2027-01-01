package tv.own.owntv.player

/**
 * Sees a live picture that stays behind its sound after the running decoder was moved to another surface.
 *
 * Going from the preview to full screen moves a 4K decoder to a new surface, and the display path is torn
 * down and rebuilt under it. Measured on a Realtek TV with HEVC 4K50, the decoder hands out nothing for up
 * to 0.4 s. It decodes little faster than real time, so when it came back 85-140 ms behind the sound it
 * never caught up: every picture arrived at the limit where ExoPlayer drops it, 10-40 pictures a second
 * for as long as the channel stayed on. Moves that came back up to 50 ms behind recovered within a second.
 *
 * Fed the dropped-frame total once per health poll, it asks for a [Step.HOLD] when frames are still being
 * dropped after the switch has settled; the engine then holds the sound for a moment (see
 * [AudioDelayClock.hold]), which gives the decoder the time it is missing. Only the first settled poll
 * interval after a move is judged, so there is one hold per move at most, and none when drops start later
 * for another reason. A hold that does not stop the drops asks for a [Step.FRESH_DECODER]: one that starts
 * on the new surface has no lag to catch up. When the drops go on after that as well, the decoder is too
 * slow for the stream, and nothing is asked again until [reset].
 */
internal class SurfaceMoveWatch {
    private var movedAtMs = NONE
    private var baseline = NONE
    private var held = false
    private var rebuilt = false
    private var gaveUp = false

    enum class Step { NONE, HOLD, FRESH_DECODER }

    /** A new stream: nothing has moved yet. */
    fun reset() {
        movedAtMs = NONE; baseline = NONE; held = false; rebuilt = false; gaveUp = false
    }

    fun surfaceMoved(nowMs: Long) {
        movedAtMs = nowMs; baseline = NONE; held = false
    }

    fun poll(nowMs: Long, droppedTotal: Long): Step {
        if (gaveUp || movedAtMs == NONE || nowMs - movedAtMs < SETTLE_MS) return Step.NONE
        // A counter that went backwards belongs to a new decoder session: count from there.
        if (baseline == NONE || droppedTotal < baseline) { baseline = droppedTotal; return Step.NONE }
        val stillDropping = droppedTotal - baseline >= MIN_DROPS
        if (stillDropping && !held) {
            surfaceMoved(nowMs) // judge the hold the same way: let it settle, then one interval
            held = true
            return Step.HOLD
        }
        movedAtMs = NONE
        if (stillDropping && !rebuilt) {
            rebuilt = true // the new decoder's surface counts as a move, so it is judged too
            return Step.FRESH_DECODER
        }
        gaveUp = stillDropping
        rebuilt = false
        return Step.NONE
    }

    companion object {
        private const val NONE = -1L
        /** The drops of the switch itself end within this time, in good moves and bad ones. */
        const val SETTLE_MS = 1_600L
        /** Per 2.5 s health poll. The bad moves lost 22 or more, the good ones at most 3. */
        const val MIN_DROPS = 15L
        /** Longer than the lag that did not recover (140 ms at most), short enough to pass as a blip. */
        const val HOLD_MS = 300L
    }
}
