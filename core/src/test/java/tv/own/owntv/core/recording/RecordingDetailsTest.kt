package tv.own.owntv.core.recording

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.RecordingEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.live.epgKeyOf
import tv.own.owntv.core.model.RecordingStatus

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RecordingDetailsTest {
    private val db = jvmTestDatabase()
    private val channel = ChannelEntity(sourceId = 1, name = "Channel", streamUrl = "", epgChannelId = "guide")
    private val row = RecordingEntity(
        profileId = 1, sourceId = 1, channelId = 2, channelName = channel.name, streamUrl = "", title = "News",
        programmeStartMs = 100_000, programmeStopMs = 900_000, startMs = 90_000, stopMs = 910_000,
    )
    private val show = EpgProgrammeEntity(
        sourceId = 2, epgChannelId = "guide", startMs = 100_000, stopMs = 900_000, title = "NEWS",
        description = "Headlines", categories = "Local", year = 2024, rating = "G", lengthMin = 13, episode = "E2",
    )

    @After fun close() = db.close()

    private suspend fun saved(recording: RecordingEntity, cust: SectionCustomizations = SectionCustomizations()): RecordingEntity =
        recording.withProgrammeDetails(db.epgDao()) { epgKeyOf(channel, cust) }

    @Test fun guideKeepsExistingDescriptionAndRating() = runBlocking {
        db.epgDao().upsertProgrammes(listOf(show))
        val result = saved(row.copy(description = "Preview", rating = "PG"))
        assertEquals("Preview", result.description)
        assertEquals(show.details.copy(rating = "PG"), result.details)
    }

    @Test fun recordNowUsesProgrammeTimeAndAllowsOneMinute() = runBlocking {
        db.epgDao().upsertProgrammes(listOf(show.copy(startMs = 160_000)))
        val result = saved(row.copy(startMs = 500_000))
        assertEquals(show.details, result.details)
        assertEquals(show.description, result.description)
        assertEquals(row.copy(programmeStartMs = 99_999), saved(row.copy(programmeStartMs = 99_999)))
    }

    @Test fun manualMatchWinsOverChannelId() = runBlocking {
        db.epgDao().upsertProgrammes(listOf(show.copy(year = 2020), show.copy(epgChannelId = "other")))
        val cust = SectionCustomizations(epgMatches = mapOf(CustomizeKeys.channel(channel) to "other"))
        assertEquals(show.details, saved(row, cust).details)
    }

    @Test fun manualTimesDoNotBorrowAnotherTitle() = runBlocking {
        db.epgDao().upsertProgrammes(listOf(show))
        val manual = row.copy(title = channel.name)
        assertEquals(manual, saved(manual))
    }

    @Test fun failedLookupStillStoresAScheduledRow() = runBlocking {
        db.profileDao().insert(ProfileEntity(id = 1, name = "Profile", avatarColor = 0))
        val result = row.withProgrammeDetails(db.epgDao()) { throw IllegalStateException() }
        val id = db.recordingDao().upsert(result)
        assertEquals(row.copy(id = id), db.recordingDao().scheduled().single())
    }

    @Test(expected = CancellationException::class)
    fun cancellationEscapesLookup() = runBlocking<Unit> {
        row.withProgrammeDetails(db.epgDao()) { throw CancellationException() }
    }

    @Test fun movedAndExtendedTimersStoreTheUpdatedFacts() = runBlocking {
        db.profileDao().insert(ProfileEntity(id = 1, name = "Profile", avatarColor = 0))
        val dao = db.recordingDao()
        val id = dao.upsert(row)
        dao.moveScheduled(
            id, show.title, show.description, show.categories, show.year, show.rating, show.lengthMin, show.episode,
            200_000, 1_000_000, 190_000, 1_010_000, row.streamUrl, null, null, 1,
        )
        val moved = checkNotNull(dao.getById(id))
        assertEquals(show.details, moved.details)
        assertEquals(show.description, moved.description)
        dao.update(moved.copy(status = RecordingStatus.RECORDING))
        dao.extendRunning(id, 1_200_000, 1_210_000, show.categories, show.year, show.rating, 17, show.episode, 2)
        assertEquals(show.details.copy(lengthMin = 17), dao.getById(id)?.details)
        dao.extendRunning(id, 1_300_000, 1_310_000, null, null, null, null, null, 3)
        assertEquals("a shorter guide entry takes nothing away", show.details.copy(lengthMin = 17), dao.getById(id)?.details)
    }
}
