package tv.own.owntv.player

import android.view.Surface
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.test.utils.robolectric.ShadowMediaCodecConfig
import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import tv.own.owntv.core.network.StreamingHttpClient
import tv.own.owntv.core.player.PlayerBudget
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/** Play and Pause on a film that is still loading, on a real ExoPlayer. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FilmPauseTest {
    @get:Rule val codecs: ShadowMediaCodecConfig = ShadowMediaCodecConfig.withAllDefaultSupportedCodecs()

    private val threads = Executors.newCachedThreadPool()
    private lateinit var server: HttpServer
    private lateinit var engine: ExoSubtitleEngine

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = threads
            createContext("/") { Thread.sleep(60_000) } // never answers: the film buffers
            start()
        }
        val app = RuntimeEnvironment.getApplication()
        engine = ExoSubtitleEngine(app, StreamingHttpClient(OkHttpClient()), PlayerBudget.of(app), Silent, AudioDelayClock())
        engine.start("http://127.0.0.1:${server.address.port}/film.mkv", 0, null as Surface?, null, -1)
        shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        engine.release()
        server.stop(0)
        threads.shutdownNow()
    }

    @Test
    fun aFilmThatBuffersIsPausedAndStartedAgain() {
        assertTrue("loading counts as asked to play", engine.playRequested)
        engine.togglePlayPause()
        assertTrue("one press pauses it", engine.isPaused)
        assertFalse(engine.playRequested)
        engine.togglePlayPause()
        assertFalse("the next one starts it", engine.isPaused)
    }

    private object Silent : ExoSubtitleEngine.Callbacks {
        override fun onPlayingChanged(playing: Boolean) = Unit
        override fun onBuffering(buffering: Boolean) = Unit
        override fun onVideoSize(width: Int, height: Int, pixelRatio: Float) = Unit
        override fun onPositionDuration(positionMs: Long, durationMs: Long, bufferedMs: Long) = Unit
        override fun onFirstFrame() = Unit
        override fun onCues(cues: List<Cue>) = Unit
        override fun onAudioTracks(tracks: List<TrackOption>) = Unit
        override fun onTextTracks(tracks: List<TrackOption>) = Unit
        override fun onVideoFps(fps: Float) = Unit
        override fun onError(failure: PlaybackFailure) = Unit
        override fun onEnded() = Unit
    }
}
