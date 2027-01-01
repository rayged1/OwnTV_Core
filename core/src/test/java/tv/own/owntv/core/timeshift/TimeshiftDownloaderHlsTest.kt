package tv.own.owntv.core.timeshift

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/** Fragmented MP4 HLS and DASH in the rewind buffer: a drop must neither repeat nor lose a fragment. */
class TimeshiftDownloaderHlsTest {

    private val dir: File = Files.createTempDirectory("timeshift-hls").toFile()
    private val session = TimeshiftSession("tok", "ch", File(dir, "s"))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val asked = CopyOnWriteArrayList<String>()

    @After
    fun cleanUp() {
        scope.cancel()
        session.close()
        runCatching { dir.deleteRecursively() }
    }

    @Volatile private var closed = 0
    @Volatile private var playlistOpen = false

    private fun body(text: String, path: String): ResponseBody {
        val source = object : ForwardingSource(Buffer().writeUtf8(text)) {
            override fun close() { if (path == "live.m3u8") closed++ }
        }.buffer()
        return source.asResponseBody(null, -1L)
    }

    @Test
    fun `a dropped playlist retains the stream duration of the last TS burst`() = runBlocking {
        val packets = with(TsCutterTest) {
            packet(0, true, payload = patPayload()) + packet(PMT_PID, true, payload = pmtPayload()) +
                packet(VIDEO_PID, true, true, 1000L) + packet(VIDEO_PID, true, false, 2500L)
        }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            val failed = path in asked
            asked += path
            val data = if (path.endsWith(".ts")) Buffer().write(packets) else
                Buffer().writeUtf8("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2,\na.ts\n")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("")
                .code(if (failed) 503 else 200).body(data.asResponseBody(null, data.size)).build()
        }.build()
        val downloader = TimeshiftDownloader(
            client = client, session = session,
            request = TimeshiftDownloader.Target({ "http://provider.test/live.m3u8" }, "test", emptyMap(), null),
            windowMs = { 600_000L }, clock = { 1000L },
        )
        val job = scope.launch { downloader.run() }
        kotlinx.coroutines.withTimeout(10_000) {
            while (asked.size < 3 || session.hasOpenPiece) kotlinx.coroutines.delay(20)
        }
        job.cancelAndJoin()
        assertEquals(1_500L, session.liveEdgeWallMs()!! - session.oldestWallMs()!!)
    }

    private fun list(vararg names: String) = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:1\n" +
        "#EXT-X-MAP:URI=\"init.mp4\"\n" + names.joinToString("") { "#EXTINF:1,\n$it\n" }

    @Test
    fun `after a failed poll the fragments go on with the next one`() = runBlocking {
        val lists = listOf(list("a", "b"), null, list("a", "b", "c", "d"))
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath.trimStart('/')
            val answer = if (path == "live.m3u8") lists[minOf(asked.count { it == path }, 2)] else path
            asked += path
            if (path == "init.mp4") playlistOpen = playlistOpen or (closed < asked.count { it == "live.m3u8" })
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("")
                .code(if (answer == null) 503 else 200).body(body(answer.orEmpty(), path)).build()
        }.build()
        val downloader = TimeshiftDownloader(
            client = client,
            session = session,
            request = TimeshiftDownloader.Target({ "http://provider.test/live.m3u8" }, "test", emptyMap(), null),
            windowMs = { 600_000L },
        )
        val job = scope.launch { downloader.run() }
        val until = System.currentTimeMillis() + 20_000
        while ("d" !in asked && System.currentTimeMillis() < until) Thread.sleep(50)
        Thread.sleep(200)
        job.cancelAndJoin()
        assertTrue("$asked", "d" in asked)
        assertFalse("the playlist's connection is free before anything else is fetched", playlistOpen)
        assertEquals(listOf("a", "b", "c", "d"), asked.filter { it.length == 1 })
    }

    /** Listed by time only: the window has moved on between the two connections, and no address says a number. */
    @Test
    fun `after a failed poll a DASH channel goes on with the next segment`() = runBlocking {
        fun manifest(vararg times: Int) = """
            <MPD type="dynamic" minimumUpdatePeriod="PT1S"><Period><AdaptationSet mimeType="video/mp4">
              <SegmentTemplate media="t${'$'}Time${'$'}" initialization="init.mp4" timescale="1000">
                <SegmentTimeline>${times.joinToString("") { "<S t=\"$it\" d=\"1000\"/>" }}</SegmentTimeline>
              </SegmentTemplate>
              <Representation id="v" bandwidth="1" codecs="avc1.4d401f,mp4a.40.2"/>
            </AdaptationSet></Period></MPD>
        """.trimIndent()
        val manifests = listOf(manifest(1000, 2000), null, manifest(2000, 3000, 4000))
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath.trimStart('/')
            val answer = if (path == "live.mpd") manifests[minOf(asked.count { it == path }, 2)] else path
            asked += path
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("")
                .code(if (answer == null) 503 else 200).body(body(answer.orEmpty(), path)).build()
        }.build()
        val downloader = TimeshiftDownloader(
            client = client,
            session = session,
            request = TimeshiftDownloader.Target({ "http://provider.test/live.mpd" }, "test", emptyMap(), null),
            windowMs = { 600_000L },
        )
        val job = scope.launch { downloader.run() }
        val until = System.currentTimeMillis() + 20_000
        while ("t4000" !in asked && System.currentTimeMillis() < until) Thread.sleep(50)
        Thread.sleep(200)
        job.cancelAndJoin()
        // It joined at the newest segment there was.
        assertEquals(listOf("t2000", "t3000", "t4000"), asked.filter { it.startsWith("t") })
    }
}
