package tv.own.owntv.core.timeshift

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Parking a buffer frees the provider's connection at once. A panel that holds its reply keeps the
 * download inside a blocking read; the cancel must reach the socket then, not once that read times out.
 */
class TimeshiftDownloaderParkTest {

    private val dir: File = Files.createTempDirectory("timeshift-park").toFile()
    private val session = TimeshiftSession("tok", "ch", File(dir, "s"))
    private val provider = ServerSocket(0)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun cleanUp() {
        scope.cancel()
        provider.close()
        session.close()
        runCatching { dir.deleteRecursively() }
    }

    @Test
    fun `parking closes a connection the provider is holding within a tenth of a second`() {
        val asked = CountDownLatch(1)
        val closed = CountDownLatch(1)
        thread(isDaemon = true) {
            runCatching {
                provider.accept().use { s ->
                    val input = s.getInputStream()
                    val reader = input.bufferedReader()
                    while (reader.readLine()?.isNotEmpty() == true) {}
                    asked.countDown()
                    // Never answers. The client closing its end ends this read.
                    while (input.read() >= 0) {}
                    closed.countDown()
                }
            }
        }
        // The provider's read timeout is far longer than the test waits: only the cancel can end the call.
        val client = OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).build()
        val downloader = TimeshiftDownloader(
            client = client,
            session = session,
            request = TimeshiftDownloader.Target(
                url = { "http://127.0.0.1:${provider.localPort}/live/1.ts" },
                userAgent = "test",
                headers = emptyMap(),
                maxVideoHeight = null,
            ),
            windowMs = { 60_000L },
        )
        val job = scope.launch { downloader.run() }
        assertTrue("the provider was asked", asked.await(5, TimeUnit.SECONDS))
        Thread.sleep(100) // the call is now inside its blocking read
        val parkedAt = System.nanoTime()
        job.cancel()
        assertTrue("the connection was closed", closed.await(5, TimeUnit.SECONDS))
        val tookMs = (System.nanoTime() - parkedAt) / 1_000_000
        assertTrue("closed ${tookMs}ms after the park", tookMs <= 100)
    }
}
