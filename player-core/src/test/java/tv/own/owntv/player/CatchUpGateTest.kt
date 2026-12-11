package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.player.LiveTuneController.Companion.CATCH_UP_BEHIND_MS
import tv.own.owntv.player.LiveTuneController.Companion.CATCH_UP_KEEP_MS
import tv.own.owntv.player.LiveTuneController.Companion.CATCH_UP_MIN_AHEAD_MS
import tv.own.owntv.player.LiveTuneController.Companion.CATCH_UP_RECOVERED_RATE
import tv.own.owntv.player.LiveTuneController.Companion.CATCH_UP_SEEKS
import tv.own.owntv.player.LiveTuneController.Companion.catchUpAimMs
import tv.own.owntv.player.LiveTuneController.Companion.catchUpEdgeRate
import tv.own.owntv.player.LiveTuneController.Companion.catchUpStep

/**
 * The catch-up's decision table, written by the two runs that exposed it.
 *
 * 2026-12-03 7:54 AM (S22, 1.4c/core .27): the provider under-delivered for two minutes and the
 * copy's edge froze, so the single pass due then read **5.4 s of lead** — under the done-gate — while
 * the copy's newest byte was ~40 s behind the broadcast. The job returned, the copy skipped forward,
 * and the playhead sat 75 s back for the last three minutes with nothing armed.
 *
 * 2026-12-03 5:47 PM (S22, 1.4d/core .28): the gate held and the rejoin fired — the first time it
 * ever has — but the copy was mid-resync. It ran **1.25 pieces/s (~2.6x realtime)** right after the
 * seek, so the 8 s rejoin was 30 s again within sixteen seconds, and the job had already returned.
 */
class CatchUpGateTest {

    private fun step(behindMs: Long, rate: Double, aheadMs: Long = 9_000L, seeks: Int = 0, target: Long? = null) =
        if (target == null) catchUpStep(behindMs, rate, aheadMs, seeks)
        else catchUpStep(behindMs, rate, aheadMs, seeks, target)

    @Test
    fun `a catch-up comes back to the rewind the viewer chose`() {
        // 2026-12-09, S22: a deliberate 30 s rewind at 07:45, the feed starved at 07:48, and the
        // catch-up put the picture 8 s behind the edge at 07:49 — a recovery that silently turned
        // "I am watching 30 s back" into "I am live". The aim is the viewer's offset, not the cushion.
        val aim = catchUpAimMs(30_000L)
        assertEquals(30_000L, aim)
        assertEquals("back at their own offset is arrived", CatchUpStep.HOLD, step(30_000L, 0.9, target = aim))
        assertEquals("the stall's extra is not theirs to keep", CatchUpStep.SEEK, step(52_000L, 0.9, target = aim))
    }

    @Test
    fun `with no rewind of their own the catch-up still lands on the cushion`() {
        assertEquals(CATCH_UP_KEEP_MS, catchUpAimMs(null))
        assertEquals("a shallow rewind is floored at the cushion", CATCH_UP_KEEP_MS, catchUpAimMs(3_000L))
    }

    @Test
    fun `a frozen copy edge is not recovery, however close the playhead reads`() {
        // The 7:54 AM incident: 30 s of wall, the edge did not move at all.
        val rate = catchUpEdgeRate(from = 1_000_000L, to = 1_000_000L, fromAt = 0L, toAt = 30_000L)
        assertEquals(0.0, rate, 0.0001)
        assertEquals(CatchUpStep.WAIT_FROZEN, step(5_400L, rate))
    }

    @Test
    fun `a copy that is keeping up is held, not given up on`() {
        val rate = catchUpEdgeRate(from = 1_000_000L, to = 1_030_000L, fromAt = 0L, toAt = 30_000L)
        assertEquals(1.0, rate, 0.0001)
        assertEquals(CatchUpStep.HOLD, step(5_400L, rate))
    }


    @Test
    fun `a rejoin that lands 8 s behind a sprinting edge is caught again`() {
        // 2026-12-04 5:54 PM (S22, 1.4e/core .29), the run this table was extended by. The rejoin
        // aimed 8 s behind the edge and the first pass read exactly that — but the copy then sprinted
        // (300% of realtime, pieces 243 -> 304) and the picture was left 80 s back for three minutes
        // with nothing armed. So the aim must hold the job, and the reopened gap must seek again.
        val settledEdge = catchUpEdgeRate(from = 1_000_000L, to = 1_030_000L, fromAt = 0L, toAt = 30_000L)
        assertEquals("the aim itself is not an exit", CatchUpStep.HOLD, step(8_000L, settledEdge, seeks = 1))
        assertEquals("the gap reopening is", CatchUpStep.SEEK, step(77_000L, settledEdge, seeks = 1))
        // And while the sprint is still running the seek waits for it, rather than aiming at a moving edge.
        val sprint = catchUpEdgeRate(from = 1_000_000L, to = 1_024_000L, fromAt = 0L, toAt = 8_000L)
        assertEquals(CatchUpStep.WAIT_RACING, step(77_000L, sprint, seeks = 1))
    }

    @Test
    fun `a settled copy 30 s behind is rejoined`() {
        // The 5:47 PM shape once the resync burst stops.
        assertEquals(CatchUpStep.SEEK, step(30_000L, 0.9))
    }

    @Test
    fun `the copy's own rate decides before the buffer does`() {
        // A sprinting edge makes the buffer look thin too; the seek must wait for the sprint, not for
        // the buffer, or it lands short again exactly as it did at 5:47 PM.
        assertEquals(CatchUpStep.WAIT_RACING, step(30_000L, 2.6, aheadMs = 1_000L))
    }

    @Test
    fun `a thin buffer holds the seek back`() {
        assertEquals(CatchUpStep.WAIT_THIN, step(30_000L, 0.9, aheadMs = CATCH_UP_MIN_AHEAD_MS - 1))
    }

    @Test
    fun `the gap reopening after a rejoin is joined again`() {
        // A rejoin no longer ends the job: the next pass may seek again, up to the budget.
        for (seeks in 0 until CATCH_UP_SEEKS) {
            assertEquals("seek $seeks should still be allowed", CatchUpStep.SEEK, step(30_000L, 1.0, seeks = seeks))
        }
        assertEquals(CatchUpStep.GIVE_UP, step(30_000L, 1.0, seeks = CATCH_UP_SEEKS))
    }

    @Test
    fun `a copy still losing ground keeps the job armed`() {
        // 6 s of media in 30 s of wall — yesterday's shape, and this morning's 7% sample.
        val rate = catchUpEdgeRate(from = 1_000_000L, to = 1_006_000L, fromAt = 0L, toAt = 30_000L)
        assertTrue(rate < CATCH_UP_RECOVERED_RATE)
        assertEquals(
            "2 s behind a copy that is 80% behind the broadcast is not live",
            CatchUpStep.WAIT_FROZEN,
            step(2_000L, rate),
        )
    }

    @Test
    fun `the rate is measured from when the job was armed, not from the first pass`() {
        // The first pass has a 30 s baseline, so it can already tell a frozen copy from a moving one.
        val frozen = catchUpEdgeRate(from = 500L, to = 500L, fromAt = 0L, toAt = 30_000L)
        val moving = catchUpEdgeRate(from = 500L, to = 30_500L, fromAt = 0L, toAt = 30_000L)
        assertEquals(CatchUpStep.WAIT_FROZEN, step(4_000L, frozen))
        assertEquals(CatchUpStep.HOLD, step(4_000L, moving))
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
        assertEquals(CatchUpStep.WAIT_FROZEN, step(0L, 0.0))
    }

    @Test
    fun `a copy that skipped forward never reads as a rejoin`() {
        // 50 pieces (~100 s of media) in 28 s of wall, as at 7:55 AM.
        val rate = catchUpEdgeRate(from = 1_000_000L, to = 1_090_000L, fromAt = 0L, toAt = 28_000L)
        assertTrue("rate is capped, not absurd: $rate", rate <= 4.0)
        assertTrue(rate >= CATCH_UP_RECOVERED_RATE)
        // ...and with the picture now 75 s back, the gap branch must wait for the sprint, not seek at it.
        assertFalse(step(75_000L, rate) == CatchUpStep.HOLD)
        assertEquals(CatchUpStep.WAIT_RACING, step(75_000L, rate))
    }

    @Test
    fun `a rejoin two seconds away is not worth the cut`() {
        // 2026-12-10 21:14–21:17 on the S22 (1.4p / core .39): the picture sat at 10.4 s behind live
        // after the recovery rejoin, every 15 s pass read that as SEEK, and the 60 s gate turned it
        // into three more jump cuts — none of which moved the number. The aim lands on a piece
        // boundary, so a 2 s gain is not there to be had; hold instead.
        assertEquals(CatchUpStep.WAIT_CLOSE, step(10_400L, 0.9))
        assertEquals(CatchUpStep.WAIT_CLOSE, step(13_900L, 0.9))
        assertEquals("a real gap still gets its cut", CatchUpStep.SEEK, step(14_100L, 0.9))
    }

    @Test
    fun `the rejoin leaves a cushion behind the edge`() {
        assertTrue("a zero cushion would re-stall instantly", CATCH_UP_KEEP_MS >= 5_000L)
        assertTrue("the done-gate must sit above the cushion", CATCH_UP_BEHIND_MS > CATCH_UP_KEEP_MS)
    }
}
