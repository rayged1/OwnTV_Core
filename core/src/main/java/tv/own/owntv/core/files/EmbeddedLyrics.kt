package tv.own.owntv.core.files

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset

internal object EmbeddedLyrics {
    fun read(bytes: ByteArray): AudioLyrics? = runCatching {
        when {
            bytes.startsWith("ID3") -> id3(bytes)
            bytes.startsWith("fLaC") -> flac(bytes)
            bytes.startsWith("OggS") -> ogg(bytes)
            else -> null
        }
    }.getOrNull()

    private fun id3(bytes: ByteArray): AudioLyrics? {
        if (bytes.size < 10) return null
        val version = bytes[3].toInt()
        if (version !in 3..4) return null
        val flags = bytes[5].toInt()
        val end = minOf(bytes.size, 10 + length(bytes, 6, 4, 7))
        var offset = 10
        if (flags and 0x40 != 0 && offset + 4 <= end) {
            offset += if (version == 4) length(bytes, offset, 4, 7) else 4 + length(bytes, offset, 4, 8)
        }
        var plain: AudioLyrics? = null
        while (offset >= 10 && offset + 10 <= end) {
            val id = bytes.decodeToString(offset, offset + 4)
            val size = length(bytes, offset + 4, 4, if (version == 4) 7 else 8)
            val start = offset + 10
            if (size <= 0 || size > end - start) break
            val frameFlags = bytes[offset + 9].toInt()
            val supported = if (version == 3) frameFlags and 0xE0 == 0 else frameFlags and 0x4D == 0
            if (supported && (id == "USLT" || id == "SYLT")) {
                var frame = bytes.copyOfRange(start, start + size)
                if (flags and 0x80 != 0 || version == 4 && frameFlags and 0x02 != 0) frame = deunsync(frame)
                if (id == "SYLT") timed(frame)?.let { return it }
                else plain = plain ?: plain(frame)
            }
            offset = start + size
        }
        return plain
    }

    private fun deunsync(bytes: ByteArray): ByteArray {
        var output = 0
        for (i in bytes.indices) {
            if (i > 0 && bytes[i] == 0.toByte() && bytes[i - 1] == 0xFF.toByte()) continue
            bytes[output++] = bytes[i]
        }
        return bytes.copyOf(output)
    }

    private fun plain(bytes: ByteArray): AudioLyrics? {
        val encoding = bytes.firstOrNull()?.let { Encoding.of(it.toInt()) } ?: return null
        val start = encoding.end(bytes, 4)?.plus(encoding.width) ?: return null
        return AudioLyrics.parse(encoding.text(bytes, start, bytes.size).trimEnd('\u0000'), LyricsSource.FILE)
    }

    private fun timed(bytes: ByteArray): AudioLyrics? {
        if (bytes.size < 7 || bytes[4].toInt() != 2) return null
        val encoding = Encoding.of(bytes[0].toInt()) ?: return null
        var start = encoding.end(bytes, 6)?.plus(encoding.width) ?: return null
        val lines = mutableListOf<LyricLine>()
        while (start < bytes.size) {
            val end = encoding.end(bytes, start) ?: break
            val time = end + encoding.width
            if (time + 4 > bytes.size) break
            val text = encoding.text(bytes, start, end).trim()
            if (text.isNotEmpty()) lines += LyricLine(text, length(bytes, time, 4, 8).toLong() and 0xFFFFFFFFL)
            start = time + 4
        }
        return lines.takeIf { it.isNotEmpty() }?.let { AudioLyrics(it.sortedBy(LyricLine::timestampMs), LyricsSource.FILE) }
    }

    private data class Encoding(val charset: Charset, val width: Int) {
        fun end(bytes: ByteArray, start: Int): Int? =
            (start..bytes.size - width step width).firstOrNull { at -> (0 until width).all { bytes[at + it] == 0.toByte() } }

        fun text(bytes: ByteArray, start: Int, end: Int): String = String(bytes, start, end - start, charset)

        companion object {
            fun of(value: Int): Encoding? = when (value) {
                0 -> Encoding(Charsets.ISO_8859_1, 1)
                1 -> Encoding(Charsets.UTF_16, 2)
                2 -> Encoding(Charsets.UTF_16BE, 2)
                3 -> Encoding(Charsets.UTF_8, 1)
                else -> null
            }
        }
    }

    private fun flac(bytes: ByteArray): AudioLyrics? {
        var offset = 4
        while (offset + 4 <= bytes.size) {
            val flags = bytes[offset].toInt()
            val size = length(bytes, offset + 1, 3, 8)
            val start = offset + 4
            if (size > bytes.size - start) return null
            if (flags and 127 == 4) return comments(bytes, start, size)
            if (flags and 128 != 0) break
            offset = start + size
        }
        return null
    }

    private fun ogg(bytes: ByteArray): AudioLyrics? {
        val packet = java.io.ByteArrayOutputStream()
        var page = 0
        while (page + 27 <= bytes.size && bytes.startsWith("OggS", page)) {
            val segments = bytes[page + 26].toInt() and 255
            var data = page + 27 + segments
            if (data > bytes.size) break
            for (segment in 0 until segments) {
                val length = bytes[page + 27 + segment].toInt() and 255
                if (length > bytes.size - data) return null
                packet.write(bytes, data, length)
                data += length
                if (length == 255) continue
                val contents = packet.toByteArray()
                packet.reset()
                val prefix = when {
                    contents.startsWith("OpusTags") -> 8
                    contents.startsWith("\u0003vorbis") -> 7
                    else -> continue
                }
                return comments(contents, prefix, contents.size - prefix)
            }
            page = data
        }
        return null
    }

    private fun comments(bytes: ByteArray, start: Int, size: Int): AudioLyrics? {
        val data = ByteBuffer.wrap(bytes, start, size).order(ByteOrder.LITTLE_ENDIAN)
        val vendor = data.int
        if (vendor < 0 || vendor > data.remaining() - 4) return null
        data.position(data.position() + vendor)
        val count = data.int
        if (count < 0 || count > data.remaining() / 4) return null
        repeat(count) {
            val length = data.int
            if (length < 0 || length > data.remaining()) return null
            val tag = bytes.decodeToString(data.position(), data.position() + length)
            data.position(data.position() + length)
            if (tag.substringBefore('=').equals("LYRICS", true)) {
                AudioLyrics.parse(tag.substringAfter('=', ""), LyricsSource.FILE)?.let { return it }
            }
        }
        return null
    }

    private fun length(bytes: ByteArray, start: Int, count: Int, bits: Int): Int {
        var result = 0
        repeat(count) { result = (result shl bits) or (bytes[start + it].toInt() and ((1 shl bits) - 1)) }
        return result
    }

    private fun ByteArray.startsWith(value: String, start: Int = 0): Boolean =
        size >= start + value.length && value.indices.all { this[start + it] == value[it].code.toByte() }
}
