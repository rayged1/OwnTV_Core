package tv.own.owntv.core.timeshift

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The document ExoPlayer seeks in. Its arithmetic is load-bearing: a declared duration shorter than the real
 * segment makes a live player wait at every boundary, and a listed piece the ring has already dropped is a 404
 * mid-playback. Both are pinned here rather than discovered on a drive.
 */
class HlsPlaylistTest {

    @Test
    fun `the header declares the longest segment, rounded up`() {
        val text = HlsPlaylist.text(listOf(
            HlsPlaylist.Segment(451, 8_000),
            HlsPlaylist.Segment(452, 8_600),   // longest: 8.6 s
            HlsPlaylist.Segment(453, 7_900),
        ))
        assertTrue(text.startsWith("#EXTM3U\n"))
        assertTrue("declares 9 for an 8.6 s segment", text.contains("#EXT-X-TARGETDURATION:9\n"))
        assertFalse("a live window has no ENDLIST", text.contains("#EXT-X-ENDLIST"))
    }

    @Test
    fun `the media sequence is the first listed piece, so a refresh never rewinds the player`() {
        val text = HlsPlaylist.text(listOf(
            HlsPlaylist.Segment(451, 8_000),
            HlsPlaylist.Segment(452, 8_000),
        ))
        assertTrue(text.contains("#EXT-X-MEDIA-SEQUENCE:451\n"))
    }

    @Test
    fun `durations are printed to the millisecond`() {
        val text = HlsPlaylist.text(listOf(HlsPlaylist.Segment(7, 8_042)))
        assertTrue(text.contains("#EXTINF:8.042,\n"))
    }

    @Test
    fun `segments are listed oldest first and point at their own pieces`() {
        val text = HlsPlaylist.text(listOf(
            HlsPlaylist.Segment(10, 8_000),
            HlsPlaylist.Segment(11, 8_000),
        ))
        val segs = text.lines().filter { it.endsWith(".ts") }
        assertEquals(listOf("10.ts", "11.ts"), segs)
    }

    @Test
    fun `a one millisecond segment still declares a target of one`() {
        val text = HlsPlaylist.text(listOf(HlsPlaylist.Segment(1, 1)))
        assertTrue(text.contains("#EXT-X-TARGETDURATION:1\n"))
    }
}
