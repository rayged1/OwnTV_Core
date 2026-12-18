package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioQueueTest {
    @Test
    fun advancesInPlaybackOrderAndStopsAtEndWithRepeatOff() {
        val order = listOf(2, 0, 1)
        assertEquals(0, audioQueueNext(order, 2, AudioRepeat.OFF))
        assertEquals(1, audioQueueNext(order, 0, AudioRepeat.OFF))
        assertNull(audioQueueNext(order, 1, AudioRepeat.OFF))
    }

    @Test
    fun repeatsWholeQueueOrCurrentTrackAndHandlesMissingItem() {
        val order = listOf(2, 0, 1)
        assertEquals(2, audioQueueNext(order, 1, AudioRepeat.ALL))
        assertEquals(0, audioQueueNext(order, 0, AudioRepeat.ONE))
        assertEquals(4, audioQueueNext(listOf(4), 4, AudioRepeat.ALL))
        assertNull(audioQueueNext(emptyList(), 0, AudioRepeat.ALL))
    }
}
