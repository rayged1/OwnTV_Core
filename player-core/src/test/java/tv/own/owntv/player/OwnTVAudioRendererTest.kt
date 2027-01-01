package tv.own.owntv.player

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.Clock
import androidx.media3.common.util.ThrowingRunnable
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.nio.ByteBuffer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OwnTVAudioRendererTest {

    private val pcm16 = AudioFormat.ENCODING_PCM_16BIT
    private val mask51 = AudioFormat.CHANNEL_OUT_5POINT1
    private val mask71 = AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
    private fun frame(channels: Int) = 1536 * 2 * channels

    @Test
    fun `eight channels called six are found out`() {
        assertEquals(8, DolbyChannels.actual(frame(8), stated = 6, mask = mask71, encoding = pcm16))
    }

    @Test
    fun `a decoder that is right, or not proven wrong, is believed`() {
        assertNull(DolbyChannels.actual(frame(6), stated = 6, mask = mask51, encoding = pcm16))
        assertNull(DolbyChannels.actual(frame(8), stated = 8, mask = mask71, encoding = pcm16))
        assertNull("no mask", DolbyChannels.actual(frame(8), stated = 6, mask = 0, encoding = pcm16))
        assertNull("mixed down, old mask left standing", DolbyChannels.actual(frame(2), stated = 2, mask = mask51, encoding = pcm16))
        assertNull("six channels, wrong mask", DolbyChannels.actual(frame(6), stated = 6, mask = mask71, encoding = pcm16))
        assertNull(DolbyChannels.actual(frame(8), stated = 6, mask = mask71, encoding = AudioFormat.ENCODING_PCM_FLOAT))
    }

    @Test
    fun `several frames in one buffer are judged the same way`() {
        assertEquals(8, DolbyChannels.actual(2 * frame(8), stated = 6, mask = mask71, encoding = pcm16))
        assertNull("three frames of eight are four of six", DolbyChannels.actual(3 * frame(8), stated = 6, mask = mask71, encoding = pcm16))
        assertNull("four stereo frames are one of eight", DolbyChannels.actual(frame(8), stated = 2, mask = mask71, encoding = pcm16))
        assertNull("three stereo frames are one of six", DolbyChannels.actual(3 * frame(2), stated = 2, mask = mask51, encoding = pcm16))
    }

    @Test(timeout = 60_000)
    fun `the sink gets the real count before the first sound`() {
        assertEquals(listOf("configure 6", "configure 8", "sound"), play(statedChannels = 6, mask = mask71, bytes = frame(8)))
    }

    @Test(timeout = 60_000)
    fun `a decoder that states its channels correctly is left alone`() {
        assertEquals(listOf("configure 6", "sound"), play(statedChannels = 6, mask = mask51, bytes = frame(6)))
    }

    /** One AC-3 5.1 frame through a decoder answering [bytes] of PCM: what the sink was told, in order. */
    private fun play(statedChannels: Int, mask: Int, bytes: Int): List<String> {
        val seen = mutableListOf<String>()
        val sink = fake<AudioSink> { name, args ->
            when (name) {
                "supportsFormat" -> (args[0] as Format).sampleMimeType == MimeTypes.AUDIO_RAW
                "getFormatSupport" ->
                    if ((args[0] as Format).sampleMimeType == MimeTypes.AUDIO_RAW) AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
                    else AudioSink.SINK_FORMAT_UNSUPPORTED
                "configure" -> { seen += "configure ${(args[0] as AudioSink.AudioSinkConfig).format.channelCount}"; null }
                "handleBuffer" -> { seen += "sound"; true }
                "getPlaybackParameters" -> PlaybackParameters.DEFAULT
                else -> null
            }
        }
        val output = MediaFormat.createAudioFormat(MimeTypes.AUDIO_RAW, 48_000, statedChannels).apply {
            setInteger(MediaFormat.KEY_CHANNEL_MASK, mask)
            setInteger(MediaFormat.KEY_PCM_ENCODING, pcm16)
        }
        var step = 0
        var fed = false
        val codec = fake<MediaCodecAdapter> { name, args ->
            when (name) {
                "dequeueInputBufferIndex" -> if (fed) MediaCodec.INFO_TRY_AGAIN_LATER else 0
                "getInputBuffer" -> ByteBuffer.allocateDirect(4096)
                "getOutputBuffer" -> ByteBuffer.allocateDirect(bytes)
                "getOutputFormat" -> output
                "useBuffer" -> { (args[0] as ThrowingRunnable<*>).run(); null }
                "queueInputBuffer" -> { fed = true; null }
                "dequeueOutputBufferIndex" -> if (!fed) MediaCodec.INFO_TRY_AGAIN_LATER else when (step++) {
                    0 -> MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
                    1 -> { (args[0] as MediaCodec.BufferInfo).set(0, bytes, 0, 0); 0 }
                    else -> MediaCodec.INFO_TRY_AGAIN_LATER
                }
                else -> null
            }
        }
        val info = MediaCodecInfo.newInstance(
            "test.ac3.decoder", MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_AC3, null, true, false, true, false, false,
        )
        val renderer = OwnTVAudioRenderer(
            RuntimeEnvironment.getApplication(),
            object : MediaCodecAdapter.Factory {
                override fun createAdapter(configuration: MediaCodecAdapter.Configuration) = codec
            },
            MediaCodecSelector { _, _, _ -> listOf(info) },
            false, null, null, sink,
        )
        val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AC3).setChannelCount(6).setSampleRate(48_000).build()
        renderer.init(0, PlayerId.UNSET, Clock.DEFAULT)
        renderer.enable(
            RendererConfiguration.DEFAULT, arrayOf(format), OneFrame(format), 0L, false, true, 0L, 0L,
            MediaSource.MediaPeriodId(Any()),
        )
        renderer.start()
        repeat(5) { renderer.render(it * 10_000L, it * 10_000L) }
        return seen
    }

    private class OneFrame(private val format: Format) : SampleStream {
        private var reads = 0
        override fun isReady() = true
        override fun maybeThrowError() = Unit
        override fun skipData(positionUs: Long) = 0
        override fun readData(formatHolder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
            if (reads == 0 || readFlags and SampleStream.FLAG_REQUIRE_FORMAT != 0) {
                formatHolder.format = format
                reads = 1
                return C.RESULT_FORMAT_READ
            }
            if (reads > 1) return C.RESULT_NOTHING_READ
            if (readFlags and SampleStream.FLAG_PEEK == 0) reads = 2
            buffer.addFlag(C.BUFFER_FLAG_KEY_FRAME)
            buffer.timeUs = 0
            if (readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0) {
                buffer.ensureSpaceForWrite(1)
                buffer.data!!.put(0)
            }
            return C.RESULT_BUFFER_READ
        }
    }

    /** [answer] by method name; null stands for nothing, zero or false. */
    private inline fun <reified T> fake(crossinline answer: (String, Array<out Any?>) -> Any?): T = Proxy.newProxyInstance(
        T::class.java.classLoader, arrayOf(T::class.java),
    ) { proxy, method, args ->
        answer(method.name, args ?: emptyArray()) ?: when (method.name) {
            "hashCode" -> System.identityHashCode(proxy)
            else -> when (method.returnType) {
                Boolean::class.javaPrimitiveType -> false
                Int::class.javaPrimitiveType -> 0
                Long::class.javaPrimitiveType -> 0L
                else -> null
            }
        }
    } as T
}
