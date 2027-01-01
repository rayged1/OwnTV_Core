package tv.own.owntv.core.repository

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.OwnTVDatabase
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.ContentOrderEntity
import tv.own.owntv.core.database.entity.CustomCategoryMemberEntity
import tv.own.owntv.core.database.entity.DownloadEntity
import tv.own.owntv.core.database.entity.EpisodeEntity
import tv.own.owntv.core.database.entity.FavoriteEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.PlaybackProgressEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.ReminderEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.SeriesSortOrderEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.entity.SubtitleSelectionEntity
import tv.own.owntv.core.database.entity.SubtitleTimingEntity
import tv.own.owntv.core.database.entity.WatchHistoryEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType

/** Two playlists with the same user data on both; deleting one takes exactly its own. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DeletedPlaylistTest {

    private lateinit var db: OwnTVDatabase

    @Before
    fun open() { db = jvmTestDatabase() }

    @After
    fun close() = db.close()

    @Test
    fun `a deleted playlist takes its user data along and nothing else`() = runBlocking {
        db.profileDao().insert(ProfileEntity(id = 1, name = "Me", avatarColor = 0))
        // Items are numbered 11, 12, … for playlist 1 and 21, 22, … for playlist 2.
        listOf(1L, 2L).forEach { fill(it) }
        db.downloadDao().upsert(DownloadEntity(id = 1, profileId = 1, mediaType = MediaType.MOVIE, itemId = 12, title = "Film", streamUrl = "u"))

        db.sourceDao().deleteWithUserData(db.sourceDao().getById(1)!!)

        assertEquals(listOf(21L, 22L, 23L, 24L), db.favoriteDao().getAllOnce().map { it.itemId }.sorted())
        assertEquals(listOf(21L, 22L, 23L, 24L), db.historyDao().getAllOnce().map { it.itemId }.sorted())
        assertEquals("the downloaded film resumes", listOf(12L, 21L, 22L, 23L, 24L), db.progressDao().getAllOnce().map { it.itemId }.sorted())
        assertEquals(listOf(21L), db.contentOrderDao().getAllOnce().map { it.itemId })
        assertEquals(listOf(21L), db.customCategoryDao().getAllOnce().map { it.itemId })
        assertEquals(listOf(23L), db.seriesSortOrderDao().getAllOnce().map { it.seriesId })
        assertEquals(listOf(21L), db.reminderDao().all().map { it.channelId })
        assertEquals(listOf("movie:2:r"), db.subtitleDao().allSelectionsOnce().map { it.contentKey })
        assertEquals(listOf("episode:2:s:S1E1"), db.subtitleDao().allTimingsOnce().map { it.contentKey })
        assertEquals("the file stays the user's", 1, db.downloadDao().getById(1)?.id?.toInt())
        assertEquals("no other device may lose them", 0, db.tombstoneDao().count())
        assertEquals(listOf(2L), db.sourceDao().getAllOnce().map { it.id })
    }

    private suspend fun fill(source: Long) {
        val channel = source * 10 + 1
        val movie = source * 10 + 2
        val show = source * 10 + 3
        val episode = source * 10 + 4
        db.sourceDao().insert(SourceEntity(id = source, name = "P$source", type = SourceType.M3U, url = "http://h/$source"))
        db.channelDao().insertAll(listOf(ChannelEntity(id = channel, sourceId = source, name = "C", streamUrl = "u")))
        db.movieDao().insertAll(listOf(MovieEntity(id = movie, sourceId = source, name = "M", streamUrl = "u")))
        db.seriesDao().insertSeries(listOf(SeriesEntity(id = show, sourceId = source, name = "S")))
        db.seriesDao().upsertEpisodes(listOf(EpisodeEntity(id = episode, seriesId = show, seasonNumber = 1, episodeNumber = 1, name = "E", streamUrl = "u")))
        listOf(MediaType.LIVE to channel, MediaType.MOVIE to movie, MediaType.SERIES to show, MediaType.EPISODE to episode).forEach { (type, id) ->
            db.favoriteDao().add(FavoriteEntity(profileId = 1, mediaType = type, itemId = id))
            db.historyDao().insertIfAbsent(WatchHistoryEntity(profileId = 1, mediaType = type, itemId = id))
            db.progressDao().insertIfAbsent(PlaybackProgressEntity(profileId = 1, mediaType = type, itemId = id, positionMs = 1, durationMs = 9))
        }
        db.contentOrderDao().insertAll(listOf(ContentOrderEntity(profileId = 1, mediaType = MediaType.LIVE, contextKey = "k", itemId = channel, position = 0)))
        db.customCategoryDao().insertAll(listOf(CustomCategoryMemberEntity(profileId = 1, mediaType = MediaType.LIVE, contextKey = "custom:a", itemId = channel, position = 0)))
        db.seriesSortOrderDao().insertAll(listOf(SeriesSortOrderEntity(profileId = 1, seriesId = show, seasonsDescending = true)))
        db.reminderDao().upsert(ReminderEntity(profileId = 1, channelId = channel, channelName = "C", title = "T", startMs = 5, stopMs = 6, leadMinutes = 0, createdAt = 1))
        db.subtitleDao().upsertSelection(SubtitleSelectionEntity(1, "movie:$source:r", updatedAt = 1))
        db.subtitleDao().upsertTiming(SubtitleTimingEntity(1, "episode:$source:s:S1E1", "opensub:1", 100, 1))
    }
}
