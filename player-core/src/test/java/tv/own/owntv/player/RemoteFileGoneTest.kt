package tv.own.owntv.player

import dev.jdtech.mpv.MPVLib.MpvEndFileReason
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tv.own.owntv.core.files.LocalFile
import tv.own.owntv.core.files.LocalFileKind

/** A film from the user's own web server whose file was moved away mid-play: a clear error, not a retry chain. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RemoteFileGoneTest {
    @Volatile private var fileThere = true
    private val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
    private val url = "http://127.0.0.1:${server.localPort}/dav/films/Film.mkv"
    private lateinit var h: MpvHarness

    @Before fun setUp() {
        // The server's answer to the player's one question: is the file still there?
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                socket.use {
                    val input = it.getInputStream().bufferedReader()
                    while (input.readLine().orEmpty().isNotEmpty()) Unit
                    val status = if (fileThere) "200 OK" else "404 Not Found"
                    it.getOutputStream().write("HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                }
            }
        }
        h = MpvHarness()
        val file = LocalFile(url, "Film.mkv", LocalFileKind.VIDEO)
        h.player.playEpisodes(listOf(PlaylistItem(url, MediaMeta(localFile = file))), startIndex = 0)
        h.settle()
        h.opened(positionSecs = 600, durationSecs = 7200)
    }

    @After fun tearDown() = server.close()

    /** Lets the player's question reach the server and its answer come back to the main thread. */
    private fun answered() = repeat(10) { h.advance(50) }

    @Test fun aFileMovedAwayStopsWithItsOwnErrorAndRetryReopensIt() {
        fileThere = false
        val loads = h.core.loads.size
        h.core.endFile(MpvEndFileReason.EOF)
        answered()
        assertEquals(PlaybackFailure.FileGone, h.player.error.value)
        assertTrue("mpv is stopped", h.core.stops > 0)
        assertEquals("the error names the engine that was playing", "MPV", h.player.engineChip.value)
        h.advance(OwnTVPlayer.CORE_RESET_SETTLE_MS + 1_000)
        assertEquals("no reload of a file that is not there", loads, h.core.loads.size)

        fileThere = true
        h.player.retry()
        h.settle()
        assertEquals(loads + 1, h.core.loads.size)
        assertNull(h.player.error.value)
        assertEquals("a retry on mpv is labelled mpv", "MPV", h.player.engineChip.value)
    }

    @Test fun aFileMovedAwayShowsNoUnrelatedEngineLine() {
        h.core.log("mkv: Cluster found at 135078641.") // an old demuxer warning from earlier in the film
        h.settle()
        fileThere = false
        h.core.endFile(MpvEndFileReason.EOF)
        answered()
        assertEquals(PlaybackFailure.FileGone, h.player.error.value)
        val until = System.currentTimeMillis() + 2_000
        while (h.player.errorInfo.value == null && System.currentTimeMillis() < until) h.settle()
        assertNull("the message already says what happened", h.player.errorInfo.value?.raw)
    }

    @Test fun aFileStillThereKeepsTheOldReconnect() {
        val loads = h.core.loads.size
        h.core.endFile(MpvEndFileReason.EOF)
        answered()
        h.advance(OwnTVPlayer.CORE_RESET_SETTLE_MS + 1_000)
        assertNull(h.player.error.value)
        assertEquals("the film reloads from its position, as before", loads + 1, h.core.loads.size)
    }
}
