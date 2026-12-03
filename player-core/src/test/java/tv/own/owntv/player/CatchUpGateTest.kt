package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.player.LiveTuneController.Companion.CATCH_UP_BEHIND_MS
import tv.own.owntv.player.LiveTuneController.Companion.CATCH_UP_RECOVERED_RATE
import tv.own.owntv.player.LiveTuneController.Companion.catchUpEdgeRate

/**
 * The catch-up's "is it done?" test.
 *
 * Measured 2026-12-03 7:54 AM (S22, 1.4c/core .27): the provider under-delivered for two minutes, the
 * copy's edge froze, and the one catch-up pass due then read **5.4 s of lead** — under the done-gate —
 * while the copy's newest byte was ~40 s behind the broadcast. The job returned, the copy then skipped
 * forward, and the playhead sat 75 s behind live for the last three minutes of the session with nothing
 * armed to walk it back. The gate therefore only counts as "done" when the copy's own edge is moving
 * again; a frozen edge is the one reading that must never end the job.
 */
class CatchUpGateTest {

    /** What the pass decides, in the terms the controller uses. */
    private fun done(behindMs: Long, rate: Double): Boolean =
        behindMs <= CATCH_UP_BEHIND_MS && rate >= CATCH_UP_RECOVERED_RATE

    @Test
    fun `a frozen copy edge is not recovery, however close the playhead reads`() {
        // The incident: 30 s of wall, the edge did not move at all.
        val rate = catchUpEdgeRate(from = 1_000_000L, to = 1_000_000L, fromAt = 0L, toAt = 30_000L)
        assertEquals(0.0, rate, 0.0001)
        assertFalse("the job must stay armed: $rate", done(5_400L, rate))
    }

    @Test
    fun `a copy that is keeping up ends the job once the picture is close`() {
        val rate = catchUpEdgeRate(from = 1_000_000L, to = 1_030_000L, fromAt = 0L, toAt = 30_000L)
        assertEquals(1.0, rate, 0.0001)
        assertTrue("rejoined at ${rate * 100}% of realtime", done(5_400L, rate))
    }

    @Test
    fun `a copy still losing ground keeps the job armed`() {
        // 6 s of media in 30 s of wall — yesterday's shape, and today's 7% sample.
        val rate = catchUpEdgeRate(from = 1_000_000L, to = 1_006_000L, fromAt = 0L, toAt = 30_000L)
        assertTrue(rate < CATCH_UP_RECOVERED_RATE)
        assertFalse("2 s behind a copy that is 80% behind the broadcast is not live", done(2_000L, rate))
    }

    @Test
    fun `the rate is measured from when the job was armed, not from the first pass`() {
        // The first pass has a 30 s baseline, so it can already tell a frozen copy from a moving one.
        val frozen = catchUpEdgeRate(from = 500L, to = 500L, fromAt = 0L, toAt = 30_000L)
        val moving = catchUpEdgeRate(from = 500L, to = 30_500L, fromAt = 0L, toAt = 30_000L)
        assertFalse(done(4_000L, frozen))
        assertTrue(done(4_000L, moving))
    }

    @Test
    fun `an unmeasured copy is never called recovered`() {
        assertEquals(0.0, catchUpEdgeRate(from = null, to = 5L, fromAt = 0L, toAt = 30_000L), 0.0001)
        assertEquals(
            "two samples 1 s apart are noise",
            0.0,
            catchUpEdgeRate(from = 0L, to = 1_000L, fromAt = 0L, toAt = 1_000L),
            0.0001,
        )
        assertFalse(done(0L, 0.0))
    }

    @Test
    fun `a copy that skipped forward is a seek, not a rejoin`() {
        // 50 pieces (~100 s of media) in 28 s of wall, as at 7:55 AM today.
        val rate = catchUpEdgeRate(from = 1_000_000L, to = 1_090_000L, fromAt = 0L, toAt = 28_000L)
        assertTrue("rate is capped, not absurd: $rate", rate <= 4.0)
        assertTrue(rate >= CATCH_UP_RECOVERED_RATE)
        // ...and with the picture now 75 s back, the gap branch must seek rather than end the job.
        assertFalse(done(75_000L, rate))
    }
}
