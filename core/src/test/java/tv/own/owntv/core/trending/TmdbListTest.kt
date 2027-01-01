package tv.own.owntv.core.trending

import org.junit.Assert.assertEquals
import org.junit.Test
import tv.own.owntv.core.metadata.MetadataType
import tv.own.owntv.core.metadata.TmdbList
import tv.own.owntv.core.metadata.TmdbProvider

class TmdbListTest {

    @Test
    fun `films and shows alternate and the longer list goes on alone`() {
        assertEquals(listOf("m1", "s1", "m2", "s2", "s3"), interleave(listOf("m1", "m2"), listOf("s1", "s2", "s3")))
        assertEquals(listOf("m1"), interleave(listOf("m1"), emptyList()))
    }

    @Test
    fun `a list address carries page, language and key, and the Trending address is as before`() {
        assertEquals(
            "https://x/3/tv/top_rated?page=2&language=de-DE&api_key=k",
            TmdbProvider.buildFeedUrl("https://x/", "k", "de-DE", TmdbList.TOP_RATED.tvPath, 2),
        )
        assertEquals(
            "https://x/3/trending/movie/day?page=1",
            TmdbProvider.buildTrendingUrl("https://x", null, "", MetadataType.MOVIE, 1),
        )
    }
}
