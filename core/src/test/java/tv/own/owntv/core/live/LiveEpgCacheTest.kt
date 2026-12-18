package tv.own.owntv.core.live

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.parser.XtEpgEntry

class LiveEpgCacheTest {

    private val minute = 60_000L
    private val show = XtEpgEntry("News", null, startMs = 0, stopMs = 30 * minute)

    @Test
    fun `a fresh entry whose programme is still on air is used`() {
        assertTrue(cachedNowNextUsable(cachedAt = 28 * minute, data = EpgNowNext(show, null), now = 29 * minute))
    }

    @Test
    fun `an ended programme is not returned even while the cache is young`() {
        assertFalse(cachedNowNextUsable(cachedAt = 28 * minute, data = EpgNowNext(show, null), now = 30 * minute))
        assertFalse(cachedNowNextUsable(cachedAt = 28 * minute, data = EpgNowNext(show, null), now = 31 * minute))
    }

    @Test
    fun `an entry with nothing on air stays cached for its lifetime`() {
        assertTrue(cachedNowNextUsable(cachedAt = 0, data = EpgNowNext(null, show), now = 4 * minute))
    }

    @Test
    fun `an old entry is not used`() {
        assertFalse(cachedNowNextUsable(cachedAt = 0, data = EpgNowNext(show, null), now = 5 * minute))
    }
}
