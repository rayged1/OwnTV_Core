package tv.own.owntv.core.player

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.dao.ProgressDao
import tv.own.owntv.core.database.entity.PlaybackProgressEntity
import tv.own.owntv.core.model.MediaType
import java.lang.reflect.Proxy

/** A resume position is written when it moved, and a paused film keeps the time it was last watched. */
class ResumePositionSaverTest {
    private val written = mutableListOf<PlaybackProgressEntity>()
    private var failing = false
    private val dao = Proxy.newProxyInstance(ProgressDao::class.java.classLoader, arrayOf(ProgressDao::class.java)) { _, method, args ->
        check(method.name == "save") { method.name }
        if (failing) throw IllegalStateException("disk full")
        written += args[0] as PlaybackProgressEntity
        Unit
    } as ProgressDao
    private val saver = ResumePositionSaver(dao)

    private fun at(position: Long, time: Long, item: Long = 1, profile: Long = 1, type: MediaType = MediaType.MOVIE) =
        PlaybackProgressEntity(profileId = profile, mediaType = type, itemId = item, positionMs = position, durationMs = 6_000_000, updatedAt = time)

    @Test
    fun aPausedFilmKeepsItsTime() = runBlocking {
        assertTrue(saver.save(at(600_000, time = 10)))
        repeat(5) { assertFalse(saver.save(at(600_000, time = 20L + it))) }
        assertEquals(listOf(10L), written.map { it.updatedAt })
    }

    @Test
    fun aSeekWhilePausedIsSaved() = runBlocking {
        saver.save(at(600_000, time = 10))
        assertTrue(saver.save(at(900_000, time = 20)))
        assertTrue("and back again", saver.save(at(600_000, time = 30)))
    }

    @Test
    fun theSamePlaceInAnotherTitleOrProfileIsSaved() = runBlocking {
        saver.save(at(600_000, time = 10))
        assertTrue(saver.save(at(600_000, time = 20, item = 2)))
        assertTrue(saver.save(at(600_000, time = 30, item = 2, type = MediaType.EPISODE)))
        assertTrue(saver.save(at(600_000, time = 40, item = 2, type = MediaType.EPISODE, profile = 2)))
    }

    @Test
    fun aSaveThatFailedIsTriedAgain() = runBlocking {
        failing = true
        runCatching { saver.save(at(600_000, time = 10)) }
        failing = false
        assertTrue(saver.save(at(600_000, time = 20)))
    }
}
