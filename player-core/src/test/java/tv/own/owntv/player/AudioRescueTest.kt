package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Test
import tv.own.owntv.player.AudioRescue.Step

class AudioRescueTest {
    private val rescue = AudioRescue()

    @Test
    fun `a surround output falls back to stereo once, then the picture is kept`() {
        assertEquals(Step.STEREO_REBUILD, rescue.next(alreadyStereo = false, soundedForMs = 0))
        // The latch is on now, and the output still does not start.
        repeat(3) { assertEquals(Step.KEEP_PICTURE, rescue.next(alreadyStereo = true, soundedForMs = 0)) }
    }

    @Test
    fun `an output that is stereo already is rebuilt once without the latch`() {
        assertEquals(Step.REBUILD, rescue.next(alreadyStereo = true, soundedForMs = 0))
        assertEquals(Step.KEEP_PICTURE, rescue.next(alreadyStereo = true, soundedForMs = 0))
    }

    @Test
    fun `sound that only flickers between underruns does not earn another rebuild`() {
        rescue.next(alreadyStereo = true, soundedForMs = 0)
        assertEquals(Step.KEEP_PICTURE, rescue.next(alreadyStereo = true, soundedForMs = 12_000))
    }

    @Test
    fun `sound that held is a rebuild that worked, so a later fault gets its own`() {
        rescue.next(alreadyStereo = true, soundedForMs = 0)
        assertEquals(Step.REBUILD, rescue.next(alreadyStereo = true, soundedForMs = AudioRescue.SOUND_HELD_MS))
        assertEquals(Step.KEEP_PICTURE, rescue.next(alreadyStereo = true, soundedForMs = 0))
    }

    @Test
    fun `another channel starts afresh`() {
        rescue.next(alreadyStereo = false, soundedForMs = 0)
        rescue.reset()
        assertEquals(Step.STEREO_REBUILD, rescue.next(alreadyStereo = false, soundedForMs = 0))
    }
}
