package tv.own.owntv.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink

/**
 * A/V sync for the ExoPlayer engines, which have no offset setting of their own.
 *
 * ExoPlayer plays video against the audio sink's clock. [DelayedClockAudioSink] reports that clock
 * [delayMs] ahead, so every video frame is released that much earlier than its sound — which is
 * exactly mpv's positive `audio-delay` ("sound later"). The samples themselves are never touched, so
 * it works the same on bitstreamed (passthrough) Dolby/DTS as on decoded PCM.
 *
 * Changing it mid-play is safe in both directions: a larger value jumps the clock and video drops the
 * frames in between; a smaller one leaves the clock where it is (the audio renderer never lets its
 * position go backwards) until the audio catches up — the picture holds for that long.
 *
 * One instance per engine, written on the main thread and read on the playback thread, and kept across
 * that engine's player rebuilds.
 */
class AudioDelayClock(private val nowMs: () -> Long = android.os.SystemClock::elapsedRealtime) {
    @Volatile var delayMs: Int = 0

    @Volatile private var holdUntilMs = 0L

    /**
     * Stop the sound, and with it the clock the video follows, for [ms]. Unlike a pause of the player,
     * loading and decoding go on, so a decoder that fell behind has its next frames ready again; sound and
     * picture stay in step. Without sound playing there is nothing to hold and nothing happens.
     */
    fun hold(ms: Long) {
        holdUntilMs = nowMs() + ms
    }

    /** Whether a [hold] is running now. */
    internal fun holding(): Boolean = holdUntilMs != 0L && nowMs() < holdUntilMs

    /** [positionUs] as the video should see it; "no position yet" passes through untouched. */
    fun shift(positionUs: Long): Long =
        if (positionUs == AudioSink.CURRENT_POSITION_NOT_SET) positionUs else positionUs + delayMs * 1_000L
}

/** All calls come from the playback thread, which asks for the position on every pass while it plays. */
@UnstableApi
class DelayedClockAudioSink(sink: AudioSink, private val clock: AudioDelayClock) : ForwardingAudioSink(sink) {
    private var playing = false
    private var held = false

    override fun play() {
        playing = true
        held = clock.holding()
        if (!held) super.play()
    }

    override fun pause() {
        playing = false
        super.pause()
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        val hold = clock.holding()
        if (playing && hold != held) {
            held = hold
            if (hold) super.pause() else super.play()
        }
        return clock.shift(super.getCurrentPositionUs(sourceEnded))
    }
}
