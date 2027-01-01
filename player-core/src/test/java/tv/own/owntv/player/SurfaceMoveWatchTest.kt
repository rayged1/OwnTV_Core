package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.player.SurfaceMoveWatch.Step

class SurfaceMoveWatchTest {

    /** Moves the surface at 0 and polls every 2.5 s from [firstPollMs]; returns what every poll asked for. */
    private fun SurfaceMoveWatch.afterMove(drops: List<Long>, startMs: Long = 0L, firstPollMs: Long = 2_500L): List<Step> {
        surfaceMoved(startMs)
        return drops.mapIndexed { i, total -> poll(startMs + firstPollMs + i * 2_500L, total) }
    }

    private fun List<Step>.asked() = filter { it != Step.NONE }

    @Test
    fun `frames still being dropped once the switch has settled ask for one hold`() {
        assertEquals(listOf(Step.NONE, Step.HOLD), SurfaceMoveWatch().afterMove(listOf(39L, 67L)))
    }

    @Test
    fun `frames lost in the switch itself never count`() {
        assertTrue(SurfaceMoveWatch().afterMove(listOf(31L, 31L, 34L, 34L)).asked().isEmpty())
    }

    @Test
    fun `a poll right after the move does not start the count`() {
        // The switch's own drops fall between the first two polls here.
        assertTrue(SurfaceMoveWatch().afterMove(listOf(0L, 31L, 31L), firstPollMs = 20L).asked().isEmpty())
        assertEquals(listOf(Step.NONE, Step.NONE, Step.HOLD), SurfaceMoveWatch().afterMove(listOf(18L, 51L, 73L), firstPollMs = 20L))
    }

    @Test
    fun `drops on a channel whose surface never moved are not this watch's business`() {
        val w = SurfaceMoveWatch()
        assertTrue((0L..10L).map { w.poll(it * 2_500L, it * 100L) }.asked().isEmpty())
    }

    @Test
    fun `a move that settled clean is closed, later drops have another cause`() {
        assertTrue(SurfaceMoveWatch().afterMove(listOf(5L, 5L, 105L, 205L, 305L)).asked().isEmpty())
    }

    @Test
    fun `a hold that did not help asks for a new decoder, once`() {
        assertEquals(listOf(Step.HOLD, Step.FRESH_DECODER), SurfaceMoveWatch().afterMove(List(20) { it * 40L }).asked())
    }

    @Test
    fun `nothing more is asked on a channel where the new decoder drops frames too`() {
        val w = SurfaceMoveWatch()
        w.afterMove(List(6) { it * 40L })
        assertEquals(listOf(Step.HOLD), w.afterMove(List(6) { it * 40L }, startMs = 20_000L).asked())
        assertTrue(w.afterMove(List(6) { it * 40L }, startMs = 60_000L).asked().isEmpty())
        w.reset()
        assertEquals(Step.HOLD, w.afterMove(List(6) { it * 40L }, startMs = 120_000L).asked().first())
    }

    @Test
    fun `a new decoder that helped leaves the next move its own`() {
        val w = SurfaceMoveWatch()
        w.afterMove(List(6) { it * 40L })
        assertTrue(w.afterMove(listOf(0L, 0L, 0L), startMs = 20_000L).asked().isEmpty())
        assertEquals(listOf(Step.HOLD, Step.FRESH_DECODER), w.afterMove(List(6) { it * 40L }, startMs = 60_000L).asked())
    }

    @Test
    fun `a hold that helped leaves the next move its own`() {
        val w = SurfaceMoveWatch()
        assertEquals(listOf(Step.HOLD), w.afterMove(listOf(39L, 67L, 70L, 70L)).asked())
        assertEquals(listOf(Step.HOLD), w.afterMove(listOf(90L, 120L), startMs = 60_000L).asked())
    }

    @Test
    fun `a counter that starts over restarts the count`() {
        assertTrue(SurfaceMoveWatch().afterMove(listOf(200L, 20L, 20L)).asked().isEmpty())
    }
}
