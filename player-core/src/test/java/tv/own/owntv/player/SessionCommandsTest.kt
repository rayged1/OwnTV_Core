package tv.own.owntv.player

import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** The media card's Play/Pause button, and the count an app reads before it resumes what it paused itself. */
@RunWith(RobolectricTestRunner::class)
class SessionCommandsTest {
    private val session = PlaybackSession(RuntimeEnvironment.getApplication())
    private val engine = FakeEngine()

    @After
    fun tearDown() = session.attach(null)

    @Test
    fun `a press on the card plays, pauses and is counted each time`() {
        session.attach(engine)
        session.togglePlayPause()
        assertFalse(engine.isPlaying.value)
        session.togglePlayPause()
        assertTrue(engine.isPlaying.value)
        assertEquals(2, session.userCommands)
    }

    @Test
    fun `a pause by the app itself is not counted`() {
        session.attach(engine)
        engine.togglePlayPause()
        assertEquals(0, session.userCommands)
    }

    private class FakeEngine : PlaybackEngine {
        override val isPlaying = MutableStateFlow(true)
        override val buffering = MutableStateFlow(false)
        override val error = MutableStateFlow<PlaybackFailure?>(null)
        override val videoRes = MutableStateFlow<String?>(null)
        override val volume = MutableStateFlow(100)
        override val zoomMode = MutableStateFlow(ZoomMode.FIT)
        override val audioCount = MutableStateFlow(0)
        override val subCount = MutableStateFlow(0)
        override val currentMeta = MutableStateFlow(MediaMeta(title = "Channel"))
        override val isLiveContent = true
        override fun togglePlayPause() { isPlaying.value = !isPlaying.value }
        override fun setZoomMode(mode: ZoomMode) = Unit
        override fun adjustVolume(delta: Int) = Unit
        override fun toggleMute() = Unit
        override fun retry() = Unit
        override fun selectAudio(id: Int) = Unit
        override fun selectSubtitle(id: Int) = Unit
        override fun disableSubtitles() = Unit
        override fun audioTracks(): List<TrackOption> = emptyList()
        override fun textTracks(): List<TrackOption> = emptyList()
    }
}
