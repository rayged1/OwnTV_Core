package tv.own.owntv.core.recording

import tv.own.owntv.core.download.DownloadReasons
import tv.own.owntv.core.model.DownloadReason
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * Picture and sound of a channel that sends both as fragmented MP4 of their own: most DASH, and HLS with
 * separate sound. Neither can be written into the other's file while it arrives, so each gets a temp file
 * and the two are joined when the recording ends. [temp] names them ([RecordingJoin.temp]).
 *
 * A second pair follows when one will not do: another init segment, a drive that takes no larger file, or a
 * pair left by an earlier run, whose last fragments may be cut off. Every pair becomes one playable file.
 */
internal class HlsPair(private val temp: (index: Int) -> File, private val limitBytes: Long?) {
    private val headers = arrayOfNulls<ByteArray>(2)
    private val started = BooleanArray(2)
    private var pair = freePair(0)
    private var out: OutputStream? = null

    private fun freePair(from: Int) = generateSequence(from) { it + 1 }.first { !file(it, 0).exists() && !file(it, 1).exists() }

    private fun file(pair: Int, track: Int) = temp(pair * 2 + track)

    /** Room left where the temp files lie, which need not be the recording's own volume. */
    fun usableSpace(): Long = file(0, 0).parentFile?.usableSpace ?: 0L

    val bytes: Long get() = (0..pair).sumOf { file(it, 0).length() + file(it, 1).length() }

    fun header(track: Int, bytes: ByteArray) {
        val before = headers[track]
        if (before?.contentEquals(bytes) == true) return
        headers[track] = bytes
        if (before != null && started[track]) return next()
        // Only a header so far: the other half changed first and began this pair. One change is one pair.
        if (before != null) file(pair, track).delete()
        write(track, bytes, 0, bytes.size)
        close()
    }

    fun resumes(track: Int): Boolean = started[track]

    fun begin(track: Int, resumed: Boolean) {
        if (!resumed && track == 0 && limitBytes != null && file(pair, 0).length() >= limitBytes) next()
        started[track] = true
    }

    fun write(track: Int, bytes: ByteArray, offset: Int, length: Int) {
        try {
            val stream = out ?: FileOutputStream(file(pair, track), true).also { out = it }
            stream.write(bytes, offset, length)
        } catch (e: IOException) {
            // The drive takes no larger file: the segment is fetched again, into the next pair.
            if (DownloadReasons.ofError(e) == DownloadReason.FILE_TOO_LARGE) next()
            throw WriteFailure(e)
        }
    }

    fun close() {
        out?.close()
        out = null
    }

    private fun next() {
        close()
        // An earlier join may have removed only some pairs.
        pair = freePair(pair + 1)
        started.fill(false)
        headers.forEachIndexed { track, header ->
            if (header == null) return@forEachIndexed
            write(track, header, 0, header.size)
            close()
        }
    }
}
