package tv.own.owntv.player

import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tv.own.owntv.core.stalker.ReconnectUrlProvider
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * mpv hit EOF a few KB into a live `.ts` open: the player reads the start of the response once to see
 * what it really is. That second request is only made when it cannot compete with mpv's own connection
 * and cannot spend a one-use link.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MpvEarlyEofTest {
    private lateinit var h: MpvHarness
    private lateinit var server: HttpServer
    private lateinit var url: String
    private val probes = AtomicInteger()

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                probes.incrementAndGet()
                val body = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }
        url = "http://127.0.0.1:${server.address.port}/live/u/p/7.ts"
        h = MpvHarness()
    }

    @After
    fun tearDown() = server.stop(0)

    private fun earlyEof() {
        h.core.log("Will reconnect at 2048 in 0 second(s), error=End of file.")
        h.settle()
    }

    /** The check reads on an IO thread: let real time pass while the main looper runs. */
    private fun waitFor(done: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!done() && System.currentTimeMillis() < until) h.settle()
    }

    @Test
    fun aConfirmedStopIsFollowedByTheCheck() {
        h.playLive(url)
        earlyEof()
        waitFor { h.core.loads.size > 1 }
        assertEquals(1, probes.get())
        assertTrue("reopened as its playlist: ${h.core.loads}", h.core.loads.last().endsWith("/7.m3u8"))
    }

    @Test
    fun aStopMpvHasNotConfirmedIsNeverRacedByTheCheck() {
        h.playLive(url)
        val held = CountDownLatch(1)
        h.core.holdStop = held
        earlyEof()
        h.advance(OwnTVPlayer.MPV_READ_TIMEOUT_MS + 500)
        assertEquals("no second connection while mpv may still hold its own", 0, probes.get())
        held.countDown()
        waitFor { h.core.loads.size > 1 }
        assertEquals(0, probes.get())
        assertEquals("reopened as it was, behind the stop", url, h.core.loads.last())
    }

    @Test
    fun aOneUseLinkIsNeverAskedTwice() {
        h.player.reconnectUrlProvider = ReconnectUrlProvider { null }
        h.playLive(url)
        val stops = h.core.stops
        earlyEof()
        h.advance(2_000)
        waitFor { probes.get() > 0 }
        assertEquals(0, probes.get())
        assertEquals("mpv's own open is left alone", stops, h.core.stops)
    }
}
