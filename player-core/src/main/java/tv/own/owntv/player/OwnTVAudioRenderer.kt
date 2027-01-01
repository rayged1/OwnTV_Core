package tv.own.owntv.player

import android.content.Context
import android.media.AudioFormat
import android.media.MediaFormat
import android.os.Handler
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import java.nio.ByteBuffer

/**
 * Media3's audio renderer, with the channel count of a Dolby decoder that states the wrong one put right.
 *
 * `c2.realtek.audio.dolby.ac3.decoder` hands out 8-channel PCM for a 5.1 stream while its output format
 * says `channel-count=6` (beside a 7.1 `channel-mask`). Played as six channels every frame lasts 8/6 of its
 * real time: the sound is slow and garbled, and the picture, which follows the sound's clock, runs at 75 %.
 */
@UnstableApi
internal class OwnTVAudioRenderer(
    context: Context,
    codecAdapterFactory: MediaCodecAdapter.Factory,
    mediaCodecSelector: MediaCodecSelector,
    enableDecoderFallback: Boolean,
    eventHandler: Handler?,
    eventListener: AudioRendererEventListener?,
    audioSink: AudioSink,
) : MediaCodecAudioRenderer(
    context, codecAdapterFactory, mediaCodecSelector, enableDecoderFallback, eventHandler, eventListener, audioSink,
) {
    /** The decoder's output format, until the first sound in it has shown how many channels there are. */
    private var unproven: MediaFormat? = null

    override fun onOutputFormatChanged(format: Format, mediaFormat: MediaFormat?) {
        unproven = mediaFormat?.takeIf { isDolby(format) }
        super.onOutputFormatChanged(format, mediaFormat)
    }

    override fun processOutputBuffer(
        positionUs: Long,
        elapsedRealtimeUs: Long,
        codec: MediaCodecAdapter?,
        buffer: ByteBuffer?,
        bufferIndex: Int,
        bufferFlags: Int,
        sampleCount: Int,
        bufferPresentationTimeUs: Long,
        isDecodeOnlyBuffer: Boolean,
        isLastBuffer: Boolean,
        format: Format,
    ): Boolean {
        val stated = unproven
        if (stated != null && buffer != null && buffer.hasRemaining()) {
            unproven = null
            val channels = DolbyChannels.actual(
                bytes = buffer.remaining(),
                stated = stated.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
                mask = stated.intOr(MediaFormat.KEY_CHANNEL_MASK, 0),
                encoding = stated.intOr(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT),
            )
            if (channels != null) {
                android.util.Log.w(
                    "AudioOutputPolicy",
                    "audio decoder says ${stated.getInteger(MediaFormat.KEY_CHANNEL_COUNT)} channels but delivers $channels — playing $channels",
                )
                stated.setInteger(MediaFormat.KEY_CHANNEL_COUNT, channels)
                // Nothing of this format has reached the sink yet, so it is simply configured again.
                super.onOutputFormatChanged(format, stated)
            }
        }
        return super.processOutputBuffer(
            positionUs, elapsedRealtimeUs, codec, buffer, bufferIndex, bufferFlags, sampleCount,
            bufferPresentationTimeUs, isDecodeOnlyBuffer, isLastBuffer, format,
        )
    }

    private fun isDolby(format: Format): Boolean = when (format.sampleMimeType) {
        MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> true
        else -> false
    }

    private fun MediaFormat.intOr(key: String, default: Int): Int = if (containsKey(key)) getInteger(key) else default
}

/** How many channels a Dolby decoder's PCM really has, from the size of one decoded frame. */
internal object DolbyChannels {
    /** Every AC-3 frame, and every ordinary E-AC-3 one, is this many samples per channel. */
    private const val FRAME_SAMPLES = 1536

    /**
     * The real channel count when the decoder contradicts itself, else null (believe what it [stated]).
     * Both proofs are needed: a [mask] with more channels than stated, and a buffer of whole frames of that many
     * that is not one of whole frames of the stated count. A decoder that mixes 5.1 down and leaves the 5.1 mask standing passes only the first.
     */
    fun actual(bytes: Int, stated: Int, mask: Int, encoding: Int): Int? {
        val masked = Integer.bitCount(mask)
        if (masked <= stated || encoding != AudioFormat.ENCODING_PCM_16BIT) return null
        fun wholeFrames(channels: Int) = bytes > 0 && bytes % (FRAME_SAMPLES * 2 * channels) == 0
        return masked.takeIf { wholeFrames(masked) && !wholeFrames(stated) }
    }
}
