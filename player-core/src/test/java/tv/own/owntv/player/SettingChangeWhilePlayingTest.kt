package tv.own.owntv.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.test.utils.robolectric.ShadowMediaCodecConfig
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tv.own.owntv.core.player.EnginePreference
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/** What a setting changed in the middle of a film does to the film. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SettingChangeWhilePlayingTest {
    @get:Rule val codecs: ShadowMediaCodecConfig = ShadowMediaCodecConfig.withAllDefaultSupportedCodecs()

    private lateinit var h: MpvHarness
    private val threads = Executors.newCachedThreadPool()
    private lateinit var server: HttpServer

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = threads
            createContext("/") { Thread.sleep(60_000) } // never answers: the film buffers at its place
            createContext("/broken/") { ex -> // bytes that are no film at all
                ex.sendResponseHeaders(200, 4096)
                ex.responseBody.use { it.write(ByteArray(4096)) }
            }
            start()
        }
        h = MpvHarness()
        change { h.settings.setAudioDelayMs(0); h.settings.setHwDecoding(true) } // stored settings outlive a test
    }

    @After
    fun tearDown() {
        h.player.release()
        server.stop(0)
        threads.shutdownNow()
    }

    private fun change(set: suspend () -> Unit) {
        runBlocking { set() }
        h.settle()
    }

    @Test
    fun aRememberedAudioDelayOutranksTheGlobalOne() {
        h.playFilm("http://host/film.mkv")
        h.opened()
        h.player.adjustAudioDelay(200)
        h.player.toggleRememberAudioDelay()

        change { h.settings.setAudioDelayMs(-300) }
        assertEquals(200, h.player.audioDelayMs.value)
        assertEquals(0.2, h.core.props["audio-delay"] as Double, 0.0001)

        h.player.toggleRememberAudioDelay()
        h.settle()
        assertEquals("forgetting goes to the new global value", -300, h.player.audioDelayMs.value)
    }

    @Test
    fun withoutARememberedDelayTheGlobalOneAppliesAtOnce() {
        h.playFilm("http://host/film.mkv")
        h.opened()
        change { h.settings.setAudioDelayMs(150) }
        assertEquals(0.15, h.core.props["audio-delay"] as Double, 0.0001)
    }

    @Test
    fun hardwareDecodingReopensAnExoPlayerFilmAtItsPlaceAndPaused() {
        exoFilm(startMs = 60_000)
        h.player.togglePlayPause()
        val before = h.player.surfaceResetToken.value

        change { h.settings.setHwDecoding(false) }
        h.advance(OwnTVPlayer.DECODER_RELEASE_MS + 100)
        assertEquals("one fresh surface for the new decoder", before + 1, h.player.surfaceResetToken.value)
        h.recreateSurface()
        h.advance(500)
        assertEquals("EXO", h.player.engineChip.value)
        assertEquals(60_000, h.player.position.value)
        assertTrue("still paused", !h.player.playRequested)
        assertEquals("mpv never opened it", emptyList<String>(), h.cores.flatMap { it.loads })
    }

    @Test
    fun switchingItTwiceQuicklyReopensTheFilmOnce() {
        exoFilm(startMs = 0)
        val before = h.player.surfaceResetToken.value
        change { h.settings.setHwDecoding(false) }
        change { h.settings.setHwDecoding(true) }
        h.advance(OwnTVPlayer.DECODER_RELEASE_MS + 100)
        assertEquals(before + 1, h.player.surfaceResetToken.value)
    }

    @Test
    fun aFilmExoPlayerCannotOpenGoesToMpvOnceAtItsPlace() {
        val film = "http://127.0.0.1:${server.address.port}/broken/film.mkv"
        h.player.play(film, isLive = false, startPositionMs = 60_000, vodEngineOverride = EnginePreference.EXO_FIRST)
        var waited = 0
        while (h.cores.all { it.loads.isEmpty() } && waited++ < 100) h.advance(100)
        h.recreateSurface()
        h.advance(1_000)
        assertEquals(listOf(film), h.cores.flatMap { it.loads })
        assertEquals("MPV", h.player.engineChip.value)
        assertEquals(60_000, h.player.position.value)
    }

    private fun exoFilm(startMs: Long) {
        h.player.play(
            "http://127.0.0.1:${server.address.port}/film.mkv", isLive = false, startPositionMs = startMs,
            vodEngineOverride = EnginePreference.EXO_ONLY,
        )
        h.advance(1_500)
        assertEquals("EXO", h.player.engineChip.value)
    }
}
