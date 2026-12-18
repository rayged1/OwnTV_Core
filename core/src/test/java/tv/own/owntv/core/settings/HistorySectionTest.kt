package tv.own.owntv.core.settings

import org.junit.Assert.assertEquals
import org.junit.Test
import tv.own.owntv.core.model.MediaType

class HistorySectionTest {

    @Test
    fun `each content type maps to its own History section, an episode to Series`() {
        assertEquals("live", historySection(MediaType.LIVE))
        assertEquals("movies", historySection(MediaType.MOVIE))
        assertEquals("series", historySection(MediaType.SERIES))
        assertEquals("series", historySection(MediaType.EPISODE))
    }

    @Test
    fun `every section a type maps to is one a backup carries`() {
        MediaType.entries.forEach { assertEquals(true, historySection(it) in HISTORY_SECTIONS) }
    }
}
