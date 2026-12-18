package tv.own.owntv.core.files

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.util.LruCache
import androidx.core.net.toUri
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs

object AudioWaveform {
    private const val BINS = 96
    private const val HOUR_US = 3_600_000_000L
    private const val DECODE_BUDGET_MS = 60_000L
    private val cache = LruCache<LocalFile, List<Float>>(24)
    private val decoderLock = Mutex()

    /** Decode off the player thread, keeping only peak loudness per time bucket. */
    suspend fun load(context: Context, file: LocalFile): List<Float> = withContext(Dispatchers.IO) {
        // A server file would be read whole a second time, and without its sign-in: its bar stays plain.
        if (file.remote) return@withContext emptyList()
        decoderLock.withLock {
            cache.get(file)?.let { return@withLock it }
            val waveform = try {
                decode(context, file) { ensureActive() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
            cache.put(file, waveform)
            waveform
        }
    }

    private fun decode(context: Context, file: LocalFile, checkActive: () -> Unit): List<Float> {
        val extractor = MediaExtractor()
        try {
            if (file.location.startsWith('/')) extractor.setDataSource(file.location)
            else extractor.setDataSource(context, file.location.toUri(), null)
            val index = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return emptyList()
            val format = extractor.getTrackFormat(index)
            val duration = format.getLong(MediaFormat.KEY_DURATION)
            if (duration !in 1..HOUR_US) return emptyList()
            extractor.selectTrack(index)
            val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME) ?: return emptyList())
            try {
                decoder.configure(format, null, null, 0)
                decoder.start()
                return readPcm(decoder, extractor, duration, checkActive)
            } finally {
                decoder.release()
            }
        } finally {
            extractor.release()
        }
    }

    private fun readPcm(
        decoder: MediaCodec, extractor: MediaExtractor, duration: Long, checkActive: () -> Unit,
    ): List<Float> {
        val peaks = FloatArray(BINS)
        val info = MediaCodec.BufferInfo()
        var endOfInput = false
        var pcmFormat = AudioFormat.ENCODING_PCM_16BIT
        val deadline = SystemClock.elapsedRealtime() + DECODE_BUDGET_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            checkActive()
            if (!endOfInput) {
                val input = decoder.dequeueInputBuffer(3_000)
                if (input >= 0) {
                    val buffer = decoder.getInputBuffer(input) ?: return emptyList()
                    val size = extractor.readSampleData(buffer, 0)
                    endOfInput = size < 0
                    decoder.queueInputBuffer(input, 0, size.coerceAtLeast(0), extractor.sampleTime.coerceAtLeast(0),
                        if (endOfInput) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    if (!endOfInput) extractor.advance()
                }
            }
            val index = decoder.dequeueOutputBuffer(info, 3_000)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = decoder.outputFormat
                if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmFormat = format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            }
            if (index < 0) continue
            decoder.getOutputBuffer(index)?.let { pcm ->
                pcm.order(ByteOrder.nativeOrder())
                pcm.limit(info.offset + info.size).position(info.offset)
                val bin = (info.presentationTimeUs * BINS / duration).toInt().coerceIn(peaks.indices)
                when (pcmFormat) {
                    AudioFormat.ENCODING_PCM_FLOAT ->
                        while (pcm.remaining() >= 4) peaks[bin] = maxOf(peaks[bin], abs(pcm.float).coerceIn(0f, 1f))
                    AudioFormat.ENCODING_PCM_16BIT ->
                        while (pcm.remaining() >= 2) peaks[bin] = maxOf(peaks[bin], abs(pcm.short.toInt()) / 32768f)
                }
            }
            decoder.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                return if (peaks.any { it > 0f }) peaks.toList() else emptyList()
            }
        }
        return emptyList()
    }
}
