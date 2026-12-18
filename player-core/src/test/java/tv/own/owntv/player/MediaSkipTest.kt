package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaSkipTest {
    @Test
    fun `standalone phone media buttons use the configured step in both directions`() {
        val single = NavState(false, false)
        assertEquals(30_000L, single.skipSeekMs(true, false, true, 30_000))
        assertEquals(-15_000L, single.skipSeekMs(true, false, false, 15_000))
        assertNull(single.skipSeekMs(false, false, true, 30_000))
        assertNull(single.skipSeekMs(true, true, false, 30_000))
    }

    @Test
    fun `even the ends of a queue keep normal navigation`() {
        for (nav in listOf(NavState(true, false), NavState(false, true), NavState(true, true))) {
            for (forward in listOf(true, false)) assertNull(nav.skipSeekMs(true, false, forward, 30_000))
        }
    }
}
