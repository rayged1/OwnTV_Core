package tv.own.owntv.player

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.dao.SubtitleDao
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SubtitleSelectionEntity
import tv.own.owntv.core.database.entity.SubtitleTimingEntity
import tv.own.owntv.core.metadata.OwnTVClientId
import tv.own.owntv.core.subtitles.OpenSubtitlesAccountManager
import tv.own.owntv.core.subtitles.OpenSubtitlesAuthStore
import tv.own.owntv.core.subtitles.OpenSubtitlesClient
import tv.own.owntv.core.subtitles.SubtitleController
import tv.own.owntv.core.subtitles.SubtitleRepository
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SubtitleShiftTest {
    @get:Rule val dir = TemporaryFolder()

    private fun shift(name: String, text: String, ms: Int): String {
        val file = dir.newFile(name).apply { writeText(text) }
        return SubtitleShift.shiftedCopy(RuntimeEnvironment.getApplication(), file, ms).readText()
    }

    @Test
    fun aPickedSubtitleIsShownRememberedShiftedAndSwitchedOff() {
        val selections = mutableListOf<SubtitleSelectionEntity>()
        val timings = mutableListOf<SubtitleTimingEntity>()
        val dao = Proxy.newProxyInstance(SubtitleDao::class.java.classLoader, arrayOf(SubtitleDao::class.java)) { _, method, args ->
            when (method.name) {
                "localsByFileName", "linksForContent" -> emptyList<Any>()
                "insertCache" -> 7L
                "upsertSelection" -> { selections += args!![0] as SubtitleSelectionEntity; Unit }
                "upsertTiming" -> { timings += args!![0] as SubtitleTimingEntity; Unit }
                "insertLink" -> Unit
                else -> null
            }
        } as SubtitleDao
        val h = MpvHarness()
        val app = h.app
        val client = OpenSubtitlesClient(OkHttpClient(), OwnTVClientId(app), h.settings)
        val accounts = OpenSubtitlesAccountManager(client, OpenSubtitlesAuthStore(app))
        val controller = SubtitleController(
            SubtitleRepository(app, client, accounts, OkHttpClient(), dao), accounts, h.settings, h.player,
        )
        h.playFilm("http://panel.test/movie/u/p/10.mkv")
        h.opened()
        controller.setMovie(1, MovieEntity(sourceId = 3, name = "Film", streamUrl = "u", remoteId = "10"), tmdbId = null)
        val file = dir.newFile("film.srt").apply { writeText("1\n00:00:01,000 --> 00:00:02,000\nHello\n") }

        runBlocking { controller.applyLocal(file) }
        h.settle()
        val added = h.core.commands.single { it.first() == "sub-add" }
        assertEquals("select", added[2])
        assertEquals("movie:3:10" to 7L, selections.single().let { it.contentKey to it.cacheId })

        h.player.adjustSubtitleDelay(500)
        h.settle()
        assertEquals(0.5, h.core.props["sub-delay"])
        assertEquals("local:7" to 500, timings.single().let { it.subtitleKey to it.offsetMs })

        h.player.disableSubtitles()
        h.settle()
        assertEquals("no", h.core.props["sid"])
        h.player.adjustSubtitleDelay(100)
        h.settle()
        assertTrue("with no subtitle on there is nothing to remember a timing for", timings.size == 1)
        h.player.release()
    }

    @Test
    fun webVttTimesWithoutHoursAreShifted() {
        assertEquals(
            "00:00:21.500 --> 00:00:25.900 align:start",
            shift("a.vtt", "00:20.000 --> 00:24.400 align:start", 1_500),
        )
    }

    @Test
    fun everyHourLengthIsShiftedWhole() {
        assertEquals("01:02:04.000 --> 01:02:05.000", shift("b.vtt", "1:02:03.000 --> 1:02:04.000", 1_000))
        assertEquals("100:00:01.000 --> 100:00:02.000", shift("c.vtt", "100:00:00.000 --> 100:00:01.000", 1_000))
    }

    @Test
    fun srtKeepsItsCommaAndNeverGoesBelowZero() {
        assertEquals("1\n00:00:00,000 --> 00:00:22,400\nAt 00:20", shift("d.srt", "1\n00:00:01,000 --> 00:00:24,400\nAt 00:20", -2_000))
    }
}
