package tv.own.owntv.core.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.TrendingItemEntity
import tv.own.owntv.core.model.MediaType

class TmdbRowTest {

    private fun item(type: MediaType, tmdbId: Int, rank: Int): TrendingHomeItem {
        val snapshot = TrendingItemEntity(
            sourceId = 1, position = rank, tmdbId = tmdbId, mediaType = type, trendingRank = rank,
            providerItemId = tmdbId.toLong(), providerRemoteId = null, providerStableKey = "$tmdbId",
            providerRawName = "$tmdbId", canonicalTitle = "$tmdbId", providerLanguage = null,
            advertisedQuality = null, advertisedCapabilities = null, localizedTitle = "$tmdbId",
            originalTitle = null, year = null, overview = null, posterPath = null, backdropPath = null,
            rating = null, trailerKey = null, generationId = "g", refreshedAt = 0,
        )
        return if (type == MediaType.MOVIE) TrendingHomeItem.Movie(snapshot, MovieEntity(sourceId = 1, name = "$tmdbId", streamUrl = ""))
            else TrendingHomeItem.Series(snapshot, SeriesEntity(sourceId = 1, name = "$tmdbId"))
    }

    private fun movies(ids: IntRange) = ids.mapIndexed { rank, id -> item(MediaType.MOVIE, id, rank) }
    private fun series(ids: IntRange) = ids.mapIndexed { rank, id -> item(MediaType.SERIES, id, rank) }

    @Test
    fun `new titles skip what Popular shows and go on with the next ones`() {
        val popular = tmdbRow(movies(1..10) + series(1..10), emptySet()).mapTo(mutableSetOf()) { it.stableKey }
        assertEquals(20, popular.size)
        val new = tmdbRow(movies(4..23) + series(1..12), popular)
        assertEquals((11..20).toList(), new.filterIsInstance<TrendingHomeItem.Movie>().map { it.snapshot.tmdbId })
        assertEquals(listOf(11, 12), new.filterIsInstance<TrendingHomeItem.Series>().map { it.snapshot.tmdbId })
    }

    @Test
    fun `a film and a series with one number are two titles`() {
        val row = tmdbRow(movies(1..4) + series(1..4), setOf("MOVIE:1"))
        assertEquals(7, row.size)
    }

    @Test
    fun `a row with too little left is not shown`() {
        assertTrue(tmdbRow(movies(1..5), setOf("MOVIE:1", "MOVIE:2")).isEmpty())
    }
}
