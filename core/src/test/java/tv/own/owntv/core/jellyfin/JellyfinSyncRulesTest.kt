package tv.own.owntv.core.jellyfin

import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.sync.episodesChanged

class JellyfinSyncRulesTest {
    private fun pulled(type: MediaType, id: Long, at: Long, series: Long? = null) =
        JellyfinProgress.Pulled(type, id, series, positionMs = 1_000, durationMs = 10_000, at = at)

    @Test
    fun serverStateIsTakenOnlyWhenNewerThanWhatIsStored() = runTest {
        val (progress, history) = planPull(
            listOf(pulled(MediaType.MOVIE, 1, at = 200), pulled(MediaType.MOVIE, 2, at = 100)),
            storedProgress = mapOf((MediaType.MOVIE to 1L) to 100L, (MediaType.MOVIE to 2L) to 300L),
            storedHistory = mapOf((MediaType.MOVIE to 2L) to 100L),
            savesHistory = { true },
        ) { _, _, _, _ -> false }
        assertEquals(listOf(1L), progress.map { it.itemId })
        assertEquals(listOf(Triple(MediaType.MOVIE, 1L, 200L)), history)
    }

    @Test
    fun aPausedTitleKeepsTheTimeItWasLastPlayed() {
        fun event(position: Long, at: Long, watched: Boolean = false) =
            JellyfinProgressEvent(JellyfinProgressKind.PROGRESS, position, null, null, transcode = false, paused = true, watched = watched, at = at)
        val first = event(600_000, at = 10)
        val still = event(600_000, at = 20).keepingTimeOf(first)
        assertEquals(10, still.at)
        assertEquals(10, event(600_000, at = 30).keepingTimeOf(still).at)
        assertEquals("a seek counts", 40, event(900_000, at = 40).keepingTimeOf(still).at)
        assertEquals("so does finishing", 50, event(600_000, at = 50, watched = true).keepingTimeOf(still).at)
    }

    @Test
    fun somethingDeletedOnThisDeviceAfterTheServerPlayStaysDeleted() = runTest {
        val deleted = mapOf(("prog" to 1L) to 300L, ("his" to 1L) to 300L, ("his" to 2L) to 50L)
        val (progress, history) = planPull(
            listOf(pulled(MediaType.MOVIE, 1, at = 200), pulled(MediaType.MOVIE, 2, at = 100)),
            storedProgress = emptyMap(), storedHistory = emptyMap(), savesHistory = { true },
        ) { kind, _, id, at -> (deleted[kind to id] ?: Long.MIN_VALUE) >= at }
        assertEquals(listOf(2L), progress.map { it.itemId })
        assertEquals(listOf(2L), history.map { it.second })
    }

    @Test
    fun theShowRowCarriesItsNewestEpisodeOnceAndHistoryOffWritesNone() = runTest {
        val rows = listOf(
            pulled(MediaType.EPISODE, 10, at = 300, series = 7),
            pulled(MediaType.EPISODE, 11, at = 500, series = 7),
            pulled(MediaType.EPISODE, 12, at = 400, series = 7),
        )
        val (_, history) = planPull(rows, emptyMap(), emptyMap(), savesHistory = { true }) { _, _, _, _ -> false }
        assertEquals(listOf(Triple(MediaType.SERIES, 7L, 500L)), history.filter { it.first == MediaType.SERIES })
        val (progress, none) = planPull(rows, emptyMap(), emptyMap(), savesHistory = { false }) { _, _, _, _ -> false }
        assertEquals(3, progress.size)
        assertTrue(none.isEmpty())
    }

    @Test
    fun anOfflinePlayIsSentOnlyWhenNewerThanTheServersLastPlay() {
        assertTrue(offlinePlayWins(null, 100))
        assertTrue(offlinePlayWins(99, 100))
        assertFalse(offlinePlayWins(100, 100))
        assertFalse(offlinePlayWins(200, 100))
    }

    @Test
    fun anIncrementalSyncReadsAShowAgainWhenItsEpisodesMoved() {
        val counts = mapOf<String?, Int>("a" to 3, "b" to 4)
        assertFalse(episodesChanged("a", emptySet(), emptySet(), counts, storedCount = 3))
        assertTrue(episodesChanged("b", emptySet(), emptySet(), counts, storedCount = 3)) // one added
        assertTrue(episodesChanged("a", emptySet(), emptySet(), counts, storedCount = 4)) // one removed
        assertTrue(episodesChanged("c", emptySet(), emptySet(), counts, storedCount = 1)) // all removed
        assertTrue(episodesChanged("a", emptySet(), setOf("a"), counts, storedCount = 3)) // one edited
        assertTrue(episodesChanged("a", setOf("a"), emptySet(), counts, storedCount = 3)) // the show changed
    }

    @Test
    fun pagesAreReadToTheTotalAndAShortOrRepeatingLibraryFails() = runTest {
        fun item(id: Int) = JellyfinItem("$id", "Item $id", "Movie", null, null, null, null, null, null, null, null, null, null, null, null, null)
        val library = (1..5).map(::item)
        val read = collectPages { offset -> JellyfinPage(library.drop(offset).take(2), library.size) }
        assertEquals(library.map { it.id }, read.map { it.id })

        assertThrows(IOException::class.java) {
            kotlinx.coroutines.runBlocking { collectPages { offset -> JellyfinPage(library.take(2).filter { offset == 0 }, 5) } }
        }
        assertThrows(IOException::class.java) {
            kotlinx.coroutines.runBlocking { collectPages { JellyfinPage(library.take(2), 5) } }
        }
    }

    @Test
    fun aShowsChildrenAreMatchedOnItsSeriesIdInAnyCase() {
        fun child(id: String, series: String) =
            JellyfinItem(id, id, "Episode", null, null, null, null, null, null, null, 1, 1, series, null, null, null)
        val items = listOf(child("1", "ABC"), child("2", "abc"), child("3", "abd"))
        assertEquals(listOf("1", "2"), items.forJellyfinShow("abc").map { it.id })
    }
}
