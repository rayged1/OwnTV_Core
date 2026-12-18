package tv.own.owntv.player

import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetSocketAddress

/** The cause a failed live open shows is what broke it, not mpv re-syncing once data came back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MpvFailureCauseTest {
    private lateinit var h: MpvHarness
    private lateinit var server: HttpServer
    private lateinit var url: String

    @Before
    fun setUp() {
        // Neither a stream nor a playlist: the early-EOF check fails the open at once.
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                val body = "<html>busy</html>".toByteArray()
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

    @Test
    fun anAudioResyncNeverReplacesTheCause() {
        h.playLive(url)
        h.core.log("Will reconnect at 2048 in 0 second(s), error=End of file.")
        h.core.log("Invalid audio PTS: 1.024000 -> -5.973333")
        h.core.log("Reset playback due to audio timestamp reset.")
        val until = System.currentTimeMillis() + 5_000
        while (h.player.errorInfo.value == null && System.currentTimeMillis() < until) h.settle()
        val raw = h.player.errorInfo.value?.raw.orEmpty()
        assertTrue("cause: $raw", raw.contains("End of file"))
    }
}
