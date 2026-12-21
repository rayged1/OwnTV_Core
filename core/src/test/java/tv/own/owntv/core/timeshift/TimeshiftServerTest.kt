package tv.own.owntv.core.timeshift

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import kotlin.concurrent.thread

/** The players read the buffer over loopback HTTP, from any piece, and only with the token. */
class TimeshiftServerTest {

    private val dir: File = Files.createTempDirectory("timeshift-server").toFile()
    private val session = TimeshiftSession("secret-token", "ch", File(dir, "s"))

    @After
    fun cleanUp() {
        TimeshiftServer.unregister(session)
        session.close()
        runCatching { dir.deleteRecursively() }
    }

    private fun piece(vararg bytes: Byte) {
        session.beginPiece()
        session.write(bytes, 0, bytes.size)
        session.flush()
        session.endPiece(2_000)
    }

    @Test
    fun `streams the buffer from the asked piece, as MPEG-TS`() {
        piece(1, 2); piece(3, 4); piece(5)
        TimeshiftServer.register(session)
        val url = TimeshiftServer.urlFor(session, 1)
        assertTrue(TimeshiftServer.isLocal(url))
        assertTrue(url.endsWith("/secret-token/1.ts"))
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.readTimeout = 2_000
        assertEquals(200, conn.responseCode)
        assertEquals("video/mp2t", conn.contentType)
        val input = conn.inputStream
        val got = ByteArray(3)
        var n = 0
        while (n < 3) n += input.read(got, n, 3 - n)
        assertArrayEquals(byteArrayOf(3, 4, 5), got)
        conn.disconnect()
    }

    @Test
    fun `a connection that never sends a request is closed, not held for ever`() {
        TimeshiftServer.register(session)
        val port = java.net.URI(TimeshiftServer.urlFor(session, 0)).port
        val before = TimeshiftServer.requestTimeoutMs
        TimeshiftServer.requestTimeoutMs = 200
        try {
            java.net.Socket("127.0.0.1", port).use { s ->
                s.soTimeout = 5_000 // longer than the server's wait: only the server can end this read
                val startedAt = System.nanoTime()
                assertEquals("closed by the server", -1, s.getInputStream().read())
                assertTrue((System.nanoTime() - startedAt) / 1_000_000 < 3_000)
            }
        } finally {
            TimeshiftServer.requestTimeoutMs = before
        }
    }

    @Test
    fun `an unknown token is a 404`() {
        TimeshiftServer.register(session)
        val good = TimeshiftServer.urlFor(session, 0)
        val conn = URL(good.replace("secret-token", "guess")).openConnection() as HttpURLConnection
        assertEquals(404, conn.responseCode)
    }

    @Test
    fun `a cold copy's playlist request waits for the first piece to close instead of answering 503`() {
        TimeshiftServer.register(session)
        val url = TimeshiftServer.playlistUrlFor(session, null)
        // The first piece closes 300 ms after the request is already waiting: a held request answers
        // with a playlist that lists it, and the player never saw a byte stream.
        val closer = thread(isDaemon = true) {
            Thread.sleep(300)
            piece(1, 2, 3)
        }
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.readTimeout = 5_000
        conn.connectTimeout = 5_000
        val startedAt = System.nanoTime()
        assertEquals(200, conn.responseCode)
        val body = conn.inputStream.bufferedReader().use { it.readText() }
        assertTrue("the request was held, not answered at once", (System.nanoTime() - startedAt) / 1_000_000 >= 250)
        assertTrue("a playlist listing the closed piece: $body", body.contains("#EXTM3U") && body.contains("0.ts"))
        conn.disconnect()
        closer.join(1_000)
    }

    @Test
    fun `a playlist request on a copy that closes nothing in the hold still answers 503`() {
        TimeshiftServer.register(session)
        val before = TimeshiftServer.playlistHoldMs
        TimeshiftServer.playlistHoldMs = 300
        try {
            val conn = URL(TimeshiftServer.playlistUrlFor(session, null)).openConnection() as HttpURLConnection
            conn.readTimeout = 5_000
            assertEquals(503, conn.responseCode)
            conn.disconnect()
        } finally {
            TimeshiftServer.playlistHoldMs = before
        }
    }
}
