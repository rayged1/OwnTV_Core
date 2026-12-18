package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SurroundRunawayTest {
    @Test
    fun videoAtTwiceTheFileRateIsARunaway() {
        assertEquals(2.0, SurroundRunaway.factor(containerFps = 25.0, measuredFps = 50.0, deinterlaced = false)!!, 0.001)
    }

    @Test
    fun aDeinterlacerSendingEveryFieldIsNot() {
        // 1080i25 decoded in software: mpv's deinterlacer outputs one frame per field, 50 fps, with
        // audio playing at the right speed. This false alarm forced stereo and reloaded the programme.
        assertNull(SurroundRunaway.factor(containerFps = 25.0, measuredFps = 50.0, deinterlaced = true))
    }

    @Test
    fun aRunawayOnADeinterlacedStreamIsStillCaught() {
        assertEquals(2.0, SurroundRunaway.factor(containerFps = 25.0, measuredFps = 100.0, deinterlaced = true)!!, 0.001)
    }

    @Test
    fun theNormalRateIsNot() {
        assertNull(SurroundRunaway.factor(containerFps = 25.0, measuredFps = 25.0, deinterlaced = false))
        assertNull(SurroundRunaway.factor(containerFps = 23.976, measuredFps = 30.0, deinterlaced = false))
    }

    @Test
    fun anUnknownFileRateNeverCounts() {
        assertNull(SurroundRunaway.factor(containerFps = 0.0, measuredFps = 50.0, deinterlaced = false))
    }
}
