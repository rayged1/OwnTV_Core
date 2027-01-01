package tv.own.owntv.player

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.AnalyticsListener
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@UnstableApi
class AudioWatchdogTest {

    private val t = AnalyticsListener.EventTime(0, Timeline.EMPTY, 0, null, 0, Timeline.EMPTY, 0, null, 0, 0)

    @Test
    fun `only four underruns in settled playback raise an output fault`() {
        val w = AudioWatchdog()
        fun at(ms: Long) = AnalyticsListener.EventTime(ms, Timeline.EMPTY, 0, null, 0, Timeline.EMPTY, 0, null, 0, 0)
        fun gaps(ms: Long) {
            val event = at(ms)
            repeat(4) { w.onAudioUnderrun(event, 4096, 100, 10) }
        }
        gaps(0)
        assertTrue(w.poll(false) == null)
        w.onIsPlayingChanged(t, true)
        gaps(500)
        assertTrue(w.poll(true) == null)
        w.onIsPlayingChanged(at(1000), false)
        gaps(1500)
        assertTrue(w.poll(false) == null)
        w.onIsPlayingChanged(at(2000), true)
        gaps(2500)
        assertTrue(w.poll(true) == null)
        gaps(3500)
        assertTrue(w.poll(true) != null)
    }

    private fun audio(mime: String, channels: Int) =
        Format.Builder().setSampleMimeType(mime).setChannelCount(channels).setSampleRate(48_000).build()

    @Test
    fun `a decoder reported before its format is still a decoded stream`() {
        val w = AudioWatchdog()
        w.onAudioDecoderInitialized(t, "c2.android.aac.decoder", 0, 42)
        w.onAudioInputFormatChanged(t, audio(MimeTypes.AUDIO_AAC, 2), null)
        w.onAudioPositionAdvancing(t, 0)
        assertFalse("decoded in-app, not passthrough", w.passthrough)
        assertTrue(w.outputWasStereoPcm)
    }

    @Test
    fun `stereo AAC is stereo PCM even without a decoder event, and never read as passthrough`() {
        // Measured: a live AAC-LATM channel whose output never started latched the session to stereo.
        val w = AudioWatchdog()
        w.onAudioInputFormatChanged(t, audio(MimeTypes.AUDIO_AAC, 2), null)
        assertTrue(w.outputWasStereoPcm)
        w.onAudioPositionAdvancing(t, 0)
        assertFalse(w.passthrough)
    }

    @Test
    fun `no decoder at all is passthrough and not stereo PCM`() {
        val w = AudioWatchdog()
        w.onAudioInputFormatChanged(t, audio(MimeTypes.AUDIO_E_AC3, 6), null)
        w.onAudioPositionAdvancing(t, 0)
        assertTrue(w.passthrough)
        assertFalse(w.outputWasStereoPcm)
    }

    @Test
    fun `decoded multichannel is not stereo PCM, so the latch still applies`() {
        val w = AudioWatchdog()
        w.onAudioInputFormatChanged(t, audio(MimeTypes.AUDIO_AAC, 6), null)
        w.onAudioDecoderInitialized(t, "c2.android.aac.decoder", 0, 42)
        assertFalse(w.outputWasStereoPcm)
    }

    @Test
    fun `a released decoder no longer counts, so a following passthrough track is seen`() {
        val w = AudioWatchdog()
        w.onAudioDecoderInitialized(t, "c2.android.aac.decoder", 0, 42)
        w.onAudioInputFormatChanged(t, audio(MimeTypes.AUDIO_AAC, 2), null)
        w.onAudioDecoderReleased(t, "c2.android.aac.decoder")
        w.onAudioInputFormatChanged(t, audio(MimeTypes.AUDIO_AC3, 6), null)
        w.onAudioPositionAdvancing(t, 0)
        assertTrue(w.passthrough)
        assertFalse(w.outputWasStereoPcm)
    }

    @Test
    fun `four underruns on a player that is being fed are a sink failure`() {
        var now = 1_000L
        fun at(ms: Long) = AnalyticsListener.EventTime(ms, Timeline.EMPTY, 0, null, 0, Timeline.EMPTY, 0, null, 0, 0)
        val w = AudioWatchdog { now }
        w.onIsPlayingChanged(at(0), true)
        w.onPlaybackStateChanged(t, Player.STATE_READY)
        repeat(4) {
            w.onAudioUnderrun(at(now), 1024, 32, 20)
            now += 500
        }
        assertNotNull("a stable player that underruns four times is the sink's failure", w.poll(isPlaying = true))
    }

    @Test
    fun `underruns during buffering and just after it are the stream's, not the sink's`() {
        // Measured on the S22 2026-12-20: six "audio output underran 4x in 10s" rebuilds landed 2-3.5 s
        // after a buffering recovery while the feed was draining.
        var now = 1_000L
        val w = AudioWatchdog { now }
        w.onPlaybackStateChanged(t, Player.STATE_READY)
        w.onPlaybackStateChanged(t, Player.STATE_BUFFERING)
        repeat(6) {
            w.onAudioUnderrun(t, 1024, 32, 700)
            now += 300
        }
        w.onPlaybackStateChanged(t, Player.STATE_READY)
        repeat(3) {
            now += 1_000
            w.onAudioUnderrun(t, 1024, 32, 40)
        }
        assertNull("a starving stream must not rebuild the player", w.poll(isPlaying = true))
    }

    @Test
    fun `the sink is judged again once the player has been stable for the settle window`() {
        var now = 1_000L
        fun at(ms: Long) = AnalyticsListener.EventTime(ms, Timeline.EMPTY, 0, null, 0, Timeline.EMPTY, 0, null, 0, 0)
        val w = AudioWatchdog { now }
        w.onIsPlayingChanged(at(0), true)
        w.onPlaybackStateChanged(t, Player.STATE_BUFFERING)
        now += 2_000
        w.onPlaybackStateChanged(t, Player.STATE_READY)
        now += AudioOutputPolicy.UNDERRUN_SETTLE_MS + 1
        repeat(4) {
            w.onAudioUnderrun(at(now), 1024, 32, 20)
            now += 500
        }
        assertNotNull("after a stable stretch, four underruns count again", w.poll(isPlaying = true))
    }
}
