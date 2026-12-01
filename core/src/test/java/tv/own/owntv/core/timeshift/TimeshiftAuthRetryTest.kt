package tv.own.owntv.core.timeshift

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * A provider that refuses the address with 403 — a Stalker token that died, or an account already at
 * its simultaneous-connection limit.
 *
 * The downloader must ask for a fresh address (the link is single-use), must not count the refusal as
 * a dropped connection or cut a gap in the buffer, must wait longer each time rather than hammering
 * the limit it just hit, and must stop after [TimeshiftRules.MAX_AUTH_REFRESHES] instead of retrying
 * forever.
 */
class TimeshiftAuthRetryTest {

    private val dir: File = Files.createTempDirectory("timeshift-auth").toFile()
    private val provider = ServerSocket(0)
    private val asked = AtomicInteger(0)
    @Volatile private var providerOpen = true
    private val refusalsLeft = AtomicInteger(0)

    /** The provider's answer: refuse this many connections, then play. */
    private fun serve(refusals: Int) {
        refusalsLeft.set(refusals)
        thread(isDaemon = true) {
            while (providerOpen) {
                val socket = runCatching { provider.accept() }.getOrNull() ?: break
                asked.incrementAndGet()
                thread(isDaemon = true) {
                    runCatching {
                        socket.use { s ->
                            val input = s.getInputStream().bufferedReader()
                            while (input.readLine()?.isNotEmpty() == true) {}
                            val out = s.getOutputStream()
                            val refuse = refusalsLeft.getAndUpdate { if (it > 0) it - 1 else 0 } > 0
                            if (refuse) {
                                out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                out.flush()
                                return@use
                            }
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n".toByteArray())
                            out.write(TsCutterTest.packet(0, true, payload = TsCutterTest.patPayload()))
                            out.write(TsCutterTest.packet(TsCutterTest.PMT_PID, true, payload = TsCutterTest.pmtPayload()))
                            var i = 0L
                            while (providerOpen) {
                                out.write(TsCutterTest.packet(TsCutterTest.VIDEO_PID, true, rai = i % 10 == 0L, pcrMs = i * 100))
                                out.flush()
                                i++
                                Thread.sleep(2)
                            }
                        }
                    }
                }
            }
        }
    }

    private val pauses = Collections.synchronizedList(mutableListOf<Long>())
    private val logs = Collections.synchronizedList(mutableListOf<String>())

    private fun downloader(session: TimeshiftSession) = TimeshiftDownloader(
        client = OkHttpClient(),
        session = session,
        request = TimeshiftDownloader.Target(
            url = { "http://127.0.0.1:${provider.localPort}/live.ts" },
            userAgent = "test",
            headers = emptyMap(),
            maxVideoHeight = null,
        ),
        windowMs = { 15 * 60_000L },
        log = { logs += it },
        sleep = { pauses += it }, // the spacing is recorded, not spent
    )

    private fun session() = TimeshiftSession(token = "t", channelKey = "ch", dir = dir)

    @After
    fun cleanUp() {
        providerOpen = false
        runCatching { provider.close() }
        runCatching { dir.deleteRecursively() }
    }

    @Test
    fun `a refusal is asked again with a fresh address, spaced and bounded, then given up`() = runBlocking {
        serve(refusals = Int.MAX_VALUE)
        val result = downloader(session()).run()

        assertTrue("refused before anything was saved", result is TimeshiftDownloader.Result.Refused)
        // One original ask plus one per refresh — never an unbounded loop.
        assertEquals(TimeshiftRules.MAX_AUTH_REFRESHES + 1, asked.get())
        assertEquals(listOf(5_000L, 10_000L, 15_000L), pauses.toList())
        assertTrue("the reason names the refusal", (result as TimeshiftDownloader.Result.Refused).why.contains("403"))
    }

    @Test
    fun `one refusal costs neither a gap nor a dropped connection`() = runBlocking {
        serve(refusals = 1)
        val session = session()
        val job = launch(start = CoroutineStart.UNDISPATCHED) { downloader(session).run() }

        val until = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < until && session.livePieceIndex() == null) Thread.sleep(50)
        job.cancel()

        assertTrue("the picture came back on the second address", session.livePieceIndex() != null)
        assertTrue("it waited once", pauses.toList() == listOf(5_000L))
        assertTrue("the refusal left no hole in the buffer", session.gaps().isEmpty())
        assertTrue("and nothing was declared dropped", logs.none { it.contains("connection dropped") })
        assertFalse(logs.isEmpty())
    }
}