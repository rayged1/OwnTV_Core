package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BehindLiveTest {

    private val meter = BehindLive()

    /** A channel that opened with a burst of 25 s and has settled. */
    private fun settled() {
        meter.sample(4_000, playing = true, nowMs = 0)
        meter.sample(25_000, playing = true, nowMs = 3_000)
        meter.sample(18_000, playing = true, nowMs = 9_000)
        meter.sample(24_000, playing = true, nowMs = 21_000)
    }

    @Test
    fun `the delay a channel opens with is not behind`() {
        settled()
        assertNull(meter.behindMs(25_000, nowMs = 30_000))
        assertNull(meter.behindMs(34_000, nowMs = 30_000))
    }

    @Test
    fun `it appears ten seconds behind and leaves under five`() {
        settled()
        assertEquals(10_000L, meter.behindMs(35_000, nowMs = 30_000))
        assertEquals(6_000L, meter.behindMs(31_000, nowMs = 31_000))
        assertNull(meter.behindMs(29_000, nowMs = 32_000))
        assertNull("not back at six seconds", meter.behindMs(31_000, nowMs = 33_000))
    }

    @Test
    fun `nothing is said while the channel settles or without a delay`() {
        meter.sample(2_000, playing = true, nowMs = 0)
        assertNull(meter.behindMs(40_000, nowMs = 5_000))
        assertNull(meter.behindMs(null, nowMs = 50_000))
        assertEquals(38_000L, meter.behindMs(40_000, nowMs = 50_000))
    }

    @Test
    fun `an early pause is not taken for the normal delay`() {
        meter.sample(6_000, playing = true, nowMs = 0)
        meter.sample(9_000, playing = false, nowMs = 5_000)
        meter.sample(19_000, playing = false, nowMs = 15_000)
        assertEquals(13_000L, meter.behindMs(19_000, nowMs = 15_000))
    }

    /** Nine seconds of normal delay, and a player that stops reading at thirty. */
    private fun pausedFor(ms: Long) {
        meter.sample(9_000, playing = true, nowMs = 0)
        meter.sample(9_000, playing = true, nowMs = 21_000)
        meter.paused(9_000, nowMs = 30_000)
        meter.resumed(30_000, nowMs = 30_000 + ms)
    }

    @Test
    fun `a pause longer than the buffer counts in full`() {
        pausedFor(50_000)
        assertEquals(50_000L, meter.behindMs(30_000, nowMs = 81_000))
        assertEquals(29_000L, meter.unread(30_000, nowMs = 81_000))
    }

    @Test
    fun `it already counts while paused and a second pause comes on top`() {
        pausedFor(25_000)
        assertEquals(25_000L, meter.behindMs(30_000, nowMs = 56_000))
        meter.paused(30_000, nowMs = 60_000)
        assertEquals(35_000L, meter.behindMs(30_000, nowMs = 70_000))
        meter.resumed(30_000, nowMs = 75_000)
        assertEquals(40_000L, meter.behindMs(30_000, nowMs = 76_000))
    }

    @Test
    fun `a pause that fits into the buffer is only counted once`() {
        meter.sample(9_000, playing = true, nowMs = 0)
        meter.sample(9_000, playing = true, nowMs = 21_000)
        meter.paused(9_000, nowMs = 30_000)
        meter.resumed(24_000, nowMs = 45_000)
        assertEquals(15_000L, meter.behindMs(24_000, nowMs = 46_000))
        assertEquals(0L, meter.unread(24_000, nowMs = 46_000))
    }

    @Test
    fun `once the buffer runs down it tells the whole delay again`() {
        pausedFor(50_000)
        meter.sample(29_000, playing = true, nowMs = 82_000)
        assertEquals("still full", 49_000L, meter.behindMs(29_000, nowMs = 82_000))
        meter.sample(22_000, playing = true, nowMs = 90_000)
        assertEquals(13_000L, meter.behindMs(22_000, nowMs = 90_000))
    }

    private val cache = """{"cache-end":130.0,"seekable-ranges":[{"start":20.0,"end":60.0},{"start":80.5,"end":130.0}],"eof":false}"""

    @Test
    fun `mpv jumps inside the cached range on screen, to the channel's normal delay`() {
        assertEquals(110_000L, BehindLive.mpvJumpTarget(cache, positionMs = 90_000, normalDelayMs = 20_000))
        assertEquals("never onto the last bytes", 127_000L, BehindLive.mpvJumpTarget(cache, positionMs = 90_000, normalDelayMs = 0))
    }

    @Test
    fun `mpv does not jump when the cache does not hold the target`() {
        assertNull(BehindLive.mpvJumpTarget(cache, positionMs = 70_000, normalDelayMs = 1_000))
        assertNull(BehindLive.mpvJumpTarget(cache, positionMs = 120_000, normalDelayMs = 20_000))
        assertNull(BehindLive.mpvJumpTarget("""{"seekable-ranges":[]}""", positionMs = 1_000, normalDelayMs = 0))
        assertNull(BehindLive.mpvJumpTarget(null, positionMs = 1_000, normalDelayMs = 0))
    }
}
