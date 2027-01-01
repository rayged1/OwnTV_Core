package tv.own.owntv.core.database

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.entity.TrendingAttemptStatus
import tv.own.owntv.core.database.entity.TrendingItemEntity
import tv.own.owntv.core.database.entity.TrendingSnapshotEntity
import tv.own.owntv.core.database.entity.TrendingSnapshotStatus
import tv.own.owntv.core.metadata.TmdbList
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TrendingDaoTest {
    @Test fun `New allows twenty of each type while Popular rejects eleven movies`() = runBlocking {
        val db = jvmTestDatabase()
        try {
            db.sourceDao().insert(SourceEntity(id = 1, name = "List", type = SourceType.M3U, url = "http://h/list"))
            val dao = db.trendingDao()
            suspend fun replace(feed: String, movies: Int, series: Int) {
                val items = (0 until movies + series).map { i ->
                    TrendingItemEntity(
                        sourceId = 1, feed = feed, position = i, tmdbId = i + 1, trendingRank = i,
                        mediaType = if (i < movies) MediaType.MOVIE else MediaType.SERIES,
                        providerItemId = i.toLong(), providerRemoteId = null, providerStableKey = "$i",
                        providerRawName = "$i", canonicalTitle = "$i", providerLanguage = null,
                        advertisedQuality = null, advertisedCapabilities = null, localizedTitle = "$i",
                        originalTitle = null, year = null, overview = null, posterPath = null, backdropPath = null,
                        rating = null, trailerKey = null, generationId = "g", refreshedAt = 0,
                    )
                }
                val state = TrendingSnapshotEntity(
                    1, feed, TrendingSnapshotStatus.ELIGIBLE, "en", 0, 0, "g", items.size,
                    lastAttemptStatus = TrendingAttemptStatus.SUCCESS,
                )
                dao.replaceSnapshot(state, items)
            }
            replace(TmdbList.NEW.feed, 20, 20)
            assertEquals(40, dao.getItems(1, TmdbList.NEW.feed).size)
            val failure = runCatching { replace(TmdbList.POPULAR.feed, 11, 0) }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
        } finally {
            db.close()
        }
    }
}
