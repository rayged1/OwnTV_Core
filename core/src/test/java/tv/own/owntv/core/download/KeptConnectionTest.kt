package tv.own.owntv.core.download

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class KeptConnectionTest {
    private class Fake : Closeable {
        @Volatile var alive = true
        @Volatile var closed = false
        override fun close() { closed = true; alive = false }
    }

    private val opened = mutableListOf<Fake>()
    private val kept = KeptConnection<String, Fake>(
        open = { Fake().also { synchronized(opened) { opened += it } } },
        alive = { it.alive },
    )

    @Test fun everyRequestReusesOneConnection() {
        repeat(5) { kept.use("server", sent = { false }) { } }
        assertEquals(1, opened.size)
    }

    @Test fun aDeadConnectionIsReplacedOnTheNextRequest() {
        kept.use("server", sent = { false }) { }
        opened[0].alive = false
        kept.use("server", sent = { false }) { }
        assertEquals(2, opened.size)
        assertTrue(opened[0].closed)
    }

    @Test fun aReusedConnectionThatDiesUnderARequestGetsOneFreshTry() {
        kept.use("server", sent = { false }) { }
        val calls = AtomicInteger()
        val answer = kept.use("server", sent = { false }) { c ->
            if (calls.incrementAndGet() == 1) { c.alive = false; throw IOException("reset") }
            "read"
        }
        assertEquals("read", answer)
        assertEquals(2, opened.size)
    }

    @Test fun noRetryOnceTheAnswerHasStarted() {
        kept.use("server", sent = { false }) { }
        val calls = AtomicInteger()
        try {
            kept.use("server", sent = { true }) { c -> calls.incrementAndGet(); c.alive = false; throw IOException("reset") }
            fail()
        } catch (_: IOException) {
        }
        assertEquals(1, calls.get())
    }

    @Test fun aFailureOnALiveConnectionKeepsIt() {
        kept.use("server", sent = { false }) { }
        try {
            kept.use("server", sent = { false }) { throw IOException("player aborted the range") }
            fail()
        } catch (_: IOException) {
        }
        kept.use("server", sent = { false }) { }
        assertEquals(1, opened.size)
        assertFalse(opened[0].closed)
    }

    @Test fun aFreshConnectionThatFailsIsNotRetried() {
        val calls = AtomicInteger()
        try {
            kept.use("server", sent = { false }) { c -> calls.incrementAndGet(); c.alive = false; throw IOException("reset") }
            fail()
        } catch (_: IOException) {
        }
        assertEquals(1, calls.get())
    }

    @Test fun anotherServerOpensItsOwnConnection() {
        kept.use("one", sent = { false }) { }
        kept.use("two", sent = { false }) { }
        assertEquals(2, opened.size)
        assertTrue(opened[0].closed)
    }

    @Test fun closeClosesTheConnectionAndRefusesLaterRequests() {
        kept.use("server", sent = { false }) { }
        kept.close()
        assertTrue(opened[0].closed)
        try {
            kept.use("server", sent = { false }) { }
            fail()
        } catch (_: IOException) {
        }
    }

    @Test fun requestsArrivingTogetherShareOneConnect() {
        val start = CountDownLatch(1)
        val threads = List(4) {
            Thread { start.await(); kept.use("server", sent = { false }) { } }.apply { start() }
        }
        start.countDown()
        threads.forEach { it.join(5_000) }
        assertEquals(1, opened.size)
    }
}
