package tv.own.owntv.player

/**
 * "Is anything still arriving?" — the one question a rewind, a hand-over and a reconnect all fail to ask.
 *
 * Watches a monotonically increasing byte counter and answers true only once that counter has stood still
 * for [frozenForMs]. A healthy copy's counter moves on every flush, so a moving feed can never trip this;
 * a slow feed moves it too, just later. Only a dead one leaves it standing.
 *
 * A counter that goes backwards (a fresh copy, a new session) restarts the measurement rather than
 * reporting frozen, so a reload can never be triggered by the ring being replaced.
 *
 * Pure and clock-injected on purpose: the first version of this check watched the copy's live edge instead,
 * which is measured against the wall clock and therefore keeps moving while not one byte arrives — it could
 * never fire. This one is unit-tested for that exact false negative.
 */
internal class ArrivalGate(private val frozenForMs: Long) {
    private var mark = -1L
    private var sinceMs = 0L

    fun reset() {
        mark = -1L
        sinceMs = 0L
    }

    /** @param markNow the counter's value now; @param nowMs the wall clock. */
    fun frozen(markNow: Long, nowMs: Long): Boolean {
        if (markNow != mark || markNow <= 0L) {
            mark = markNow
            sinceMs = nowMs
            return false
        }
        return nowMs - sinceMs >= frozenForMs
    }
}
