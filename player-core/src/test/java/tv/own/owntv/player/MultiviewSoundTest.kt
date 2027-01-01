package tv.own.owntv.player

import android.content.Context
import android.media.AudioManager
import androidx.media3.common.util.UnstableApi
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.network.ConnectivityObserver
import tv.own.owntv.core.network.StreamingHttpClient
import tv.own.owntv.core.player.PlaybackPrefsStore
import tv.own.owntv.core.settings.SettingsRepository

/** The tile with the sound is what the media session drives; a call pauses it, a tap on a tile goes on. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MultiviewSoundTest {
    private val app = RuntimeEnvironment.getApplication()
    private val settings = SettingsRepository(app, LocaleStore.from(app))
    private val pool = LiveEnginePool {
        LivePreviewEngine(
            app, StreamingHttpClient(OkHttpClient()), PlayerDiagnostics(), settings,
            ConnectivityObserver(app), PlaybackPrefsStore(inert(), settings, inert()),
        )
    }
    private val session = PlaybackSession(app, PlaybackSession.FocusPolicy.PAUSE)

    private fun asked(tile: Int) = pool.peek(tile)!!.playRequested

    @Before
    fun setUp() {
        // Port 1 answers nobody: the tiles stay loading, which is enough to be asked to play or not.
        repeat(2) { tile -> pool.engineFor(tile).play("http://127.0.0.1:1/$tile", muted = tile != 0) }
        pool.giveSoundTo(0)
        session.attach(pool.peek(0))
    }

    @After
    fun tearDown() {
        session.attach(null)
        pool.releaseAll()
    }

    @Test
    fun `a pause from outside stops the tile with the sound and leaves the others playing`() {
        assertTrue(asked(0))
        session.togglePlayPause()
        assertFalse(asked(0))
        assertTrue(asked(1))
    }

    @Test
    fun `choosing the paused tile plays it again`() {
        session.togglePlayPause()
        pool.giveSoundTo(0)
        assertTrue(asked(0))
    }

    @Test
    fun `moving the sound leaves no tile standing still`() {
        session.togglePlayPause()
        pool.giveSoundTo(1)
        assertTrue(asked(0))
        assertTrue(asked(1))
        assertEquals(0, pool.peek(0)!!.volume.value)
    }

    @Test
    fun `a call is known on a phone and ignored on a television`() {
        val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val television = PlaybackSession(app)
        assertFalse(session.inCall)
        audio.mode = AudioManager.MODE_RINGTONE
        assertTrue(session.inCall)
        assertFalse(television.inCall)
        audio.mode = AudioManager.MODE_NORMAL
        assertFalse(session.inCall)
    }
}
