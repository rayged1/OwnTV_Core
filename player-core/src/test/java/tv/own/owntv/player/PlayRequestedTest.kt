package tv.own.owntv.player

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayRequestedTest {
    private val isPlaying = MutableStateFlow(false)

    @Volatile private var requested = true

    private fun watch(block: suspend (Channel<Boolean>) -> Unit) = runBlocking {
        val seen = Channel<Boolean>(Channel.UNLIMITED)
        val job = launch { playRequestedUpdates(isPlaying, pollMs = 5) { requested }.collect { seen.send(it) } }
        withTimeout(5_000) { block(seen) }
        job.cancel()
    }

    @Test
    fun `a stream still loading counts as asked to play`() = watch { seen ->
        assertTrue(seen.receive())
    }

    @Test
    fun `a pause while loading shows although isPlaying never moved`() = watch { seen ->
        assertTrue(seen.receive())
        requested = false
        assertFalse(seen.receive())
        requested = true
        assertTrue(seen.receive())
    }

    @Test
    fun `a pause of a playing stream shows`() {
        isPlaying.value = true
        watch { seen ->
            assertTrue(seen.receive())
            requested = false
            isPlaying.value = false
            assertFalse(seen.receive())
        }
    }
}
