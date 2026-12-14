package tv.own.owntv.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The gate that decides whether the reload rung may fire. Its failure modes are expensive in both
 * directions — a false "frozen" reloads a channel that was merely slow, and a false "arriving" leaves the
 * two-and-a-half-minute frozen picture measured on the S22 on 2026-12-14 — so both are pinned here.
 */
class ArrivalGateTest {
    private val gate = ArrivalGate(frozenForMs = 8_000)

    @Test
    fun `a moving counter is never frozen, however long it runs`() {
        var mark = 1_000L
        var now = 0L
        repeat(200) {
            now += 1_000
            mark += 40_000
            assertFalse("a feed that keeps arriving was called dead at ${now}ms", gate.frozen(mark, now))
        }
    }

    @Test
    fun `a counter that stops is frozen after the window, not before`() {
        assertFalse(gate.frozen(5_000L, 1_000))   // first sighting only starts the measurement
        assertFalse(gate.frozen(5_000L, 5_000))   // 4 s still
        assertFalse(gate.frozen(5_000L, 8_999))   // 7 999 ms — one tick short
        assertTrue(gate.frozen(5_000L, 9_000))    // 8 000 ms of nothing
    }

    @Test
    fun `one byte restarts the measurement`() {
        assertFalse(gate.frozen(5_000L, 0))
        assertFalse(gate.frozen(5_000L, 7_000))
        assertFalse(gate.frozen(5_001L, 7_500))   // one byte in: this is not a dead feed
        assertFalse(gate.frozen(5_001L, 15_000))  // 7 500 ms since that byte
        assertTrue(gate.frozen(5_001L, 15_500))   // 8 000 ms since that byte
    }

    @Test
    fun `a replaced copy does not read as frozen`() {
        assertFalse(gate.frozen(9_000_000L, 0))
        assertTrue(gate.frozen(9_000_000L, 9_000))   // frozen on the old ring…
        assertFalse(gate.frozen(12L, 9_100))        // …but a new copy restarts it
        assertTrue(gate.frozen(12L, 17_100))
    }

    @Test
    fun `nothing has arrived at all is not a freeze`() {
        // Before the first byte the counter is zero: that is a tune in progress, not a dead feed, and the
        // ladder's own budget already bounds it.
        assertFalse(gate.frozen(0L, 0))
        assertFalse(gate.frozen(0L, 60_000))
    }

    @Test
    fun `reset forgets the old measurement`() {
        assertFalse(gate.frozen(7_000L, 0))
        gate.reset()
        assertFalse(gate.frozen(7_000L, 20_000))
    }
}
