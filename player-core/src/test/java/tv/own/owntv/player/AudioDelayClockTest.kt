package tv.own.owntv.player

import androidx.media3.exoplayer.audio.AudioSink
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioDelayClockTest {

    @Test
    fun `positive delay runs the video clock ahead, so sound comes later`() {
        val clock = AudioDelayClock().apply { delayMs = 250 }
        assertEquals(10_250_000L, clock.shift(10_000_000L))
    }

    @Test
    fun `negative delay holds the video clock back`() {
        val clock = AudioDelayClock().apply { delayMs = -100 }
        assertEquals(9_900_000L, clock.shift(10_000_000L))
    }

    @Test
    fun `no position yet passes through`() {
        val clock = AudioDelayClock().apply { delayMs = 500 }
        assertEquals(AudioSink.CURRENT_POSITION_NOT_SET, clock.shift(AudioSink.CURRENT_POSITION_NOT_SET))
    }

    @Test
    fun `zero delay changes nothing`() {
        assertEquals(1_234L, AudioDelayClock().shift(1_234L))
    }

    /** Records the play and pause calls that reach the real sink. */
    private val calls = mutableListOf<String>()
    private val realSink = java.lang.reflect.Proxy.newProxyInstance(
        AudioSink::class.java.classLoader, arrayOf(AudioSink::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "play", "pause" -> { calls += method.name; null }
            "getCurrentPositionUs" -> 1_000L
            else -> null
        }
    } as AudioSink

    @Test
    fun `a hold pauses the output once and starts it again when it is over`() {
        var now = 0L
        val clock = AudioDelayClock { now }
        val sink = DelayedClockAudioSink(realSink, clock)
        sink.play()
        sink.getCurrentPositionUs(false)
        clock.hold(300)
        repeat(3) { sink.getCurrentPositionUs(false) }
        assertEquals(listOf("play", "pause"), calls)
        now = 300
        repeat(3) { sink.getCurrentPositionUs(false) }
        assertEquals(listOf("play", "pause", "play"), calls)
    }

    @Test
    fun `a user's pause during a hold stays a pause`() {
        var now = 0L
        val clock = AudioDelayClock { now }
        val sink = DelayedClockAudioSink(realSink, clock)
        sink.play()
        clock.hold(300)
        sink.getCurrentPositionUs(false)
        sink.pause()
        now = 300
        sink.getCurrentPositionUs(false)
        assertEquals(listOf("play", "pause", "pause"), calls)
        sink.play()
        assertEquals("play", calls.last())
    }

    @Test
    fun `a play inside the hold waits for its end`() {
        var now = 0L
        val clock = AudioDelayClock { now }
        val sink = DelayedClockAudioSink(realSink, clock)
        clock.hold(300)
        sink.play()
        assertEquals(emptyList<String>(), calls)
        now = 300
        sink.getCurrentPositionUs(false)
        assertEquals(listOf("play"), calls)
    }
}
