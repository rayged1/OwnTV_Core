package tv.own.owntv.core.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioLyricsTest {
    @Test
    fun lrcSortsRepeatedTimestampsAndAppliesOffset() {
        val lyrics = AudioLyrics.parse(
            "[ar:artist]\n[offset:-250]\n[00:04.25][00:01.5]Repeated\n[00:02.03]Middle",
            LyricsSource.FILE,
        )!!
        assertEquals(listOf(1250L, 1780L, 4000L), lyrics.lines.map(LyricLine::timestampMs))
        assertEquals(listOf("Repeated", "Middle", "Repeated"), lyrics.lines.map(LyricLine::text))
        assertEquals(1, lyrics.currentLine(3100))
        assertEquals(-1, lyrics.currentLine(400))
    }

    @Test
    fun plainLyricsAndEmptyTagsHaveDistinctResults() {
        val lyrics = AudioLyrics.parse("[ar:artist]\nFirst\nSecond", LyricsSource.LRCLIB)!!
        assertEquals(listOf(LyricLine("First"), LyricLine("Second")), lyrics.lines)
        assertNull(AudioLyrics.parse("[ar:artist]\n", LyricsSource.FILE))
    }

    @Test
    fun embeddedId3UnsyncedLyricsAreFound() {
        val payload = byteArrayOf(3) + "eng".encodeToByteArray() + byteArrayOf(0) + "Words".encodeToByteArray()
        val frame = "USLT".encodeToByteArray() + byteArrayOf(0, 0, 0, payload.size.toByte(), 0, 0) + payload
        val tag = "ID3".encodeToByteArray() + byteArrayOf(3, 0, 0, 0, 0, 0, frame.size.toByte()) + frame
        assertEquals(listOf(LyricLine("Words")), EmbeddedLyrics.read(tag)?.lines)
        assertNull(EmbeddedLyrics.read(tag.copyOf(tag.size - 2)))
    }
}
