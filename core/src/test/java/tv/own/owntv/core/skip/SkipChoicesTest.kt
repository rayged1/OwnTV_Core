package tv.own.owntv.core.skip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkipChoicesTest {

    @Test
    fun `the button shows for the first 10 s, the first 30 s, or the whole part`() {
        assertTrue(SkipButtonShow.START.showsAt(9_999L))
        assertFalse(SkipButtonShow.START.showsAt(10_000L))

        assertTrue(SkipButtonShow.START_30.showsAt(29_999L))
        assertFalse(SkipButtonShow.START_30.showsAt(30_000L))

        assertTrue(SkipButtonShow.WHOLE.showsAt(3_600_000L))
    }

    @Test
    fun `a stored name is read back, and an unknown one falls back to the first 10 s`() {
        assertEquals(SkipButtonShow.START_30, SkipButtonShow.fromName("START_30"))
        assertEquals(SkipButtonShow.WHOLE, SkipButtonShow.fromName("WHOLE"))
        assertEquals(SkipButtonShow.START, SkipButtonShow.fromName("SOMETHING_ELSE"))
        assertEquals(SkipButtonShow.START, SkipButtonShow.fromName(null))
    }
}
