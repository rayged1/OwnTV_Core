package tv.own.owntv.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeConfigTmdbRowsTest {

    @Test
    fun `the TMDB rows are on in a new Home`() {
        val config = HomeConfig()
        assertEquals(HomeRow.tmdbLists, config.visibleTmdbLists)
        assertTrue(config.copy(hidden = config.hidden + HomeRow.TRENDING).showsTmdbRows)
        assertFalse(config.copy(hidden = config.hidden + HomeRow.TRENDING + HomeRow.tmdbLists).showsTmdbRows)
    }

    @Test
    fun `a Home saved before the rows existed shows them last and changes nothing else`() {
        val config = HomeConfig.fromJson("""{"order":["HERO","FAVORITE_MOVIES"],"hidden":["FAVORITE_MOVIES"]}""")
        assertEquals(setOf(HomeRow.FAVORITE_MOVIES), config.hidden)
        assertEquals(HomeRow.tmdbLists.toList(), config.visibleOrder.takeLast(3))
    }

    @Test
    fun `a row that was switched off stays off after saving and loading`() {
        val off = HomeConfig().let { it.copy(hidden = it.hidden + HomeRow.TMDB_TOP_RATED) }
        val loaded = HomeConfig.fromJson(off.toJson().toString())
        assertEquals(HomeRow.tmdbLists - HomeRow.TMDB_TOP_RATED, loaded.visibleTmdbLists)
        assertFalse(HomeRow.TMDB_TOP_RATED in loaded.visibleOrder)
    }
}
