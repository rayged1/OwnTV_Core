package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Test

class RecordedLengthTest {
    private val hour = 3_600_000L
    private val wrapped = 95_000_000L // 26 h 23 min

    @Test fun `a recording whose clock was set back shows how long it ran`() =
        assertEquals(hour, MediaMeta(recordedLengthMs = hour).fileLengthMs(wrapped))

    @Test fun `a normal recording keeps the length of its file`() =
        assertEquals(hour + 7_000, MediaMeta(recordedLengthMs = hour).fileLengthMs(hour + 7_000))

    @Test fun `a recording that really ran for more than a day keeps the length of its file`() =
        assertEquals(wrapped, MediaMeta(recordedLengthMs = 25 * hour).fileLengthMs(wrapped))

    @Test fun `other videos keep the length of their file`() =
        assertEquals(wrapped, MediaMeta().fileLengthMs(wrapped))
}
