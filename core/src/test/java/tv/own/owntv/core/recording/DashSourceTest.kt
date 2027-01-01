package tv.own.owntv.core.recording

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * What is saved of a live DASH channel. The provider's two-second segments are there from the moment they
 * are complete by its own clock, which starts at [T0]; the device's clock is told apart from it.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DashSourceTest {

    private val asked = mutableListOf<String>()
    private val log = mutableListOf<String>()

    private class Saved(private val stopAfter: Int) : HlsSink {
        val main = ByteArrayOutputStream()
        val sound = ByteArrayOutputStream()
        val headers = mutableListOf<String>()
        /** The header, or the segment, in the order they came. */
        val order = mutableListOf<String>()
        var gaps = 0
        var ended = 0
        override suspend fun proceed() = ended < stopAfter
        override fun gap() { gaps++ }
        override fun header(track: HlsTrack, init: ByteArray) { headers += "$track:${String(init)}"; order += String(init) }
        override fun resumes(track: HlsTrack) = true
        override fun begin(track: HlsTrack, segment: HlsMediaPlaylist.Segment, resumed: Boolean) = Unit
        override fun write(track: HlsTrack, bytes: ByteArray, offset: Int, length: Int) =
            (if (track == HlsTrack.MAIN) main else sound).write(bytes, offset, length)
        override fun end(track: HlsTrack, segment: HlsMediaPlaylist.Segment, complete: Boolean) { if (complete) { ended++; order += segment.uri } }
        val text get() = main.toString("UTF-8")
        val numbers get() = text.split(';').filter { it.isNotEmpty() }.map { it.toInt() }
    }

    private fun httpDate(ms: Long) = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("GMT") }.format(Date(ms))

    private fun manifest(timing: String = "", type: String = "dynamic") = """
        <MPD type="$type" availabilityStartTime="1970-01-01T00:00:00Z" minimumUpdatePeriod="PT1S" timeShiftBufferDepth="PT60S"
             mediaPresentationDuration="PT8S">$timing
          <Period><AdaptationSet mimeType="video/mp4">
            <SegmentTemplate media="s-${'$'}Number${'$'}" initialization="init" timescale="1" duration="2" startNumber="1"/>
            <Representation id="v" bandwidth="1" codecs="avc1.4d401f,mp4a.40.2"/>
          </AdaptationSet></Period>
        </MPD>
    """.trimIndent()

    private val numbered = manifest()

    /** [answer] overrides what the numbered channel would say; null from it means "as usual". */
    private inner class Channel(
        private val scope: TestScope,
        private val manifest: () -> String = { numbered },
        private val dated: Boolean = true,
        private val answer: (path: String) -> Any? = { null },
    ) {
        val now get() = T0 + scope.currentTime
        val client: OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath.trimStart('/')
            asked += path
            val given = answer(path) ?: when {
                path == "live.mpd" -> manifest()
                path == "init" -> "I"
                path.startsWith("s-") -> path.drop(2).toLong().let { n -> if (n * 2_000 <= now) "$n;" else 404 }
                else -> 404
            }
            if (given is IOException) throw given
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("")
                .code(given as? Int ?: 200)
                .apply { if (dated) header("Date", httpDate(now)) }
                .body(when (given) { is String -> given.toResponseBody(); is ResponseBody -> given; else -> "".toResponseBody() })
                .build()
        }.build()
        fun call(url: String): Response = client.newCall(Request.Builder().url(url).build()).execute()
    }

    private suspend fun TestScope.connect(
        channel: Channel, sink: HlsSink, position: DashPosition = DashPosition(), deviceAhead: Long = 0, edgeOnly: Boolean = false,
    ): Exception? {
        val source = DashSource(
            call = channel::call, position = position,
            time = DashClock({ channel.now + deviceAhead }, uptime = { currentTime }, newCall = channel.client::newCall, userAgent = "test"),
            edgeOnly = edgeOnly, clock = { currentTime }, log = { log += it },
        )
        return try {
            val url = "http://provider.test/live.mpd"
            channel.call(url).use { source.open(url, it.body.string(), it.headers) }
            source.run(sink)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e
        }
    }

    private fun assertInOrder(numbers: List<Int>) = assertEquals((numbers.first()..numbers.last()).toList(), numbers)

    @Test
    fun `a device clock ten seconds fast loses nothing when the provider's answers are dated`() = runTest {
        val saved = Saved(stopAfter = 6)
        assertEquals(null, connect(Channel(this), saved, deviceAhead = 10_000))
        assertEquals(6, saved.numbers.size)
        assertInOrder(saved.numbers)
        assertTrue("nothing was asked for too early: $log", log.none { "refused" in it })
        assertEquals("I", saved.headers.single().substringAfter(':'))
    }

    @Test
    fun `the clock named in the manifest is used, in each of its forms`() = runTest {
        val iso = "1970-01-01T00:16:40Z"
        listOf("http-xsdate:2014", "http-iso:2014", "http-head:2014", "direct:2014").forEach { scheme ->
            val value = if (scheme.startsWith("direct")) iso else "/clock"
            val timing = "<UTCTiming schemeIdUri=\"urn:mpeg:dash:utc:$scheme\" value=\"$value\"/>"
            val clock = DashClock(
                { 5L }, uptime = { currentTime }, userAgent = "test",
                newCall = OkHttpClient.Builder().addInterceptor { chain ->
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
                        .header("Date", httpDate(1_000_000)).body(iso.toResponseBody()).build()
                }.build()::newCall,
            )
            clock.read(requireNotNull(DashManifest.parse(manifest(timing))), "http://provider.test/live.mpd")
            assertEquals(scheme, 1_000_000L, clock.now())
        }
    }

    @Test
    fun `an answer out of a cache is as old as it says`() {
        val clock = DashClock({ 5L }, uptime = { 0 }, newCall = { error("not asked") }, userAgent = "test")
        assertEquals("without any reading the device's clock counts", 5L, clock.now())
        clock.read(okhttp3.Headers.headersOf("Date", httpDate(1_000_000), "Age", "30"))
        assertEquals(1_030_000L, clock.now())
    }

    @Test
    fun `without any clock but a fast one a segment is asked for until it is there`() = runTest {
        val saved = Saved(stopAfter = 5)
        assertEquals(null, connect(Channel(this, dated = false), saved, deviceAhead = 10_000))
        assertEquals(5, saved.numbers.size)
        assertInOrder(saved.numbers)
        assertEquals(0, saved.gaps)
    }

    @Test
    fun `a segment the provider lost is passed after a short wait`() = runTest {
        val lost = T0 / 2_000 + 2
        val saved = Saved(stopAfter = 5)
        connect(Channel(this) { if (it == "s-$lost") 404 else null }, saved)
        assertEquals(1, saved.gaps)
        assertEquals((T0 / 2_000).toInt().let { listOf(it, it + 1, it + 3, it + 4, it + 5) }, saved.numbers)
        assertTrue("asked ${asked.count { it == "s-$lost" }} times", asked.count { it == "s-$lost" } in 8..10)
    }

    @Test
    fun `a segment published six seconds late stays in order`() = runTest {
        val lost = T0 / 2_000 + 2
        val saved = Saved(stopAfter = 6)
        connect(Channel(this) { if (it == "s-$lost" && currentTime < 10_000) 404 else null }, saved)
        assertEquals(0, saved.gaps)
        assertInOrder(saved.numbers)
    }

    @Test
    fun `the next segment is taken before a short window moves on`() = runTest {
        val lost = T0 / 2_000 + 1
        val saved = Saved(stopAfter = 3)
        connect(Channel(this, manifest = { numbered.replace("PT60S", "PT4S") }) {
            if (it == "s-$lost") 404 else null
        }, saved)
        assertEquals(listOf(lost - 1, lost + 1, lost + 2).map { it.toInt() }, saved.numbers)
        assertTrue(currentTime < 10_000)
    }

    @Test
    fun `a missing archive tail shares a bounded wait`() = runTest {
        val mpd = manifest(type = "static").replace("PT8S", "PT80S")
        val saved = Saved(stopAfter = 99)
        assertEquals(null, connect(Channel(this, manifest = { mpd }) {
            if (it.startsWith("s-") && it != "s-1") 404 else null
        }, saved))
        assertEquals(listOf(1), saved.numbers)
        assertTrue(currentTime <= 26_000)
    }

    @Test
    fun `a stretch of lost segments is passed after a bounded wait`() = runTest {
        val first = T0 / 2_000 + 1
        val lost = (first until first + 3).map { "s-$it" }
        val saved = Saved(stopAfter = 4)
        val channel = Channel(this) { if (it in lost) 404 else null }
        val position = DashPosition()
        // The stall limit may fall into the stretch; the next connection goes on giving up where this one was.
        var connections = 1
        while (connect(channel, saved, position) != null) assertTrue("still nothing", ++connections <= 3)
        assertEquals(listOf(first - 1, first + 3, first + 4, first + 5).map { it.toInt() }, saved.numbers)
        assertTrue("took ${currentTime}ms", currentTime < 60_000)
    }

    @Test
    fun `a failed poll neither repeats nor loses a segment`() = runTest {
        var polls = 0
        val channel = Channel(this) { if (it == "live.mpd" && ++polls == 4) 503 else null }
        val position = DashPosition()
        val saved = Saved(stopAfter = 8)
        assertTrue(connect(channel, saved, position) is HlsDropped)
        assertEquals(null, connect(channel, saved, position))
        assertEquals(8, saved.numbers.size)
        assertInOrder(saved.numbers)
    }

    /** Listed by time, the identity of a segment is a large number and the next one is not that number plus one. */
    @Test
    fun `a segment that broke off goes on where it stopped`() = runTest {
        val mpd = """
            <MPD type="dynamic"><Period><AdaptationSet mimeType="video/mp4">
              <SegmentTemplate media="t-${'$'}Time${'$'}" initialization="init" timescale="1000">
                <SegmentTimeline><S t="90000" d="2000" r="1"/></SegmentTimeline>
              </SegmentTemplate>
              <Representation id="v" bandwidth="1" codecs="avc1.4d401f,mp4a.40.2"/>
            </AdaptationSet></Period></MPD>
        """.trimIndent()
        val half = "b".repeat(3_000)
        var tries = 0
        val channel = Channel(this, manifest = { mpd }) { if (it != "t-92000") null else if (++tries == 1) broken(half) else "${half}BBB" }
        val position = DashPosition()
        val saved = Saved(stopAfter = 1)
        assertTrue(connect(channel, saved, position) is IOException)
        assertEquals(half, saved.text)
        connect(channel, saved, position)
        assertEquals("${half}BBB", saved.text)
    }

    /** Three qualities, one of them with another codec; from [T0] + 5 s on the best is not offered any more. */
    private fun qualities(scope: TestScope): Channel {
        fun quality(id: String, bandwidth: Int, codec: String) = "<Representation id=\"$id\" bandwidth=\"$bandwidth\" codecs=\"$codec,mp4a.40.2\"/>"
        val best = quality("best", 9, "avc1.640028")
        val mpd = manifest().replace("s-$", "\$RepresentationID\$-$").replace("\"init\"", "\"\$RepresentationID\$-init\"")
            .replace(Regex("<Representation .*/>")) { best + quality("other", 8, "hvc1.1.6.L120") + quality("near", 5, "avc1.4d401f") + quality("low", 1, "avc1.4d401f") }
        return Channel(scope, manifest = { if (scope.currentTime < 5_000) mpd else mpd.replace(best, "") }) { path ->
            path.takeIf { it.endsWith("-init") } ?: path.substringAfterLast('-').toLongOrNull()?.let { if (it * 2_000 <= T0 + scope.currentTime) "x" else 404 }
        }
    }

    @Test
    fun `a recording goes on with the nearest quality of the same codec`() = runTest {
        val saved = Saved(stopAfter = 6)
        assertEquals(null, connect(qualities(this), saved))
        val first = (T0 / 2_000).toInt()
        assertEquals("best-init", saved.order.first())
        val change = saved.order.indexOf("near-init")
        assertTrue("${saved.order}", change > 1)
        assertTrue(saved.order.take(change).all { it.startsWith("best-") } && saved.order.drop(change).all { it.startsWith("near-") })
        assertEquals((first until first + 6).toList(), saved.order.filterNot { "init" in it }.map { it.substringAfterLast('-').toInt() })
    }

    @Test
    fun `a rewind buffer does not change its quality in the middle`() = runTest {
        val saved = Saved(stopAfter = 6)
        val end = connect(qualities(this), saved, edgeOnly = true)
        assertTrue("$end", end is HlsDropped)
        assertEquals(1, saved.headers.size)
    }

    /** The provider's packager was started again and counts from one. */
    @Test
    fun `a numbered channel that counts anew is joined there`() = runTest {
        val anew = numbered.replace("1970-01-01T00:00:00Z", "1970-01-01T00:16:46Z").replace("s-", "n-")
        val saved = Saved(stopAfter = 8)
        val channel = Channel(this, manifest = { if (currentTime < 7_000) numbered else anew }) { path ->
            path.takeIf { it.startsWith("n-") }?.drop(2)?.toLong()?.let { if (T0 + 6_000 + it * 2_000 <= T0 + currentTime) "$it;" else 404 }
        }
        assertEquals(null, connect(channel, saved))
        val restart = saved.numbers.indexOfFirst { it < 100 }
        assertTrue("${saved.numbers}", restart in 1..5)
        assertInOrder(saved.numbers.drop(restart))
    }

    @Test
    fun `a clock that went back is not a channel that counts anew`() = runTest {
        val saved = Saved(stopAfter = 20)
        var back = 0L
        val source = Channel(this)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val answer = source.call(chain.request().url.toString())
            if (currentTime > 9_000) back = 40_000
            answer.newBuilder().header("Date", httpDate(source.now - back)).build()
        }.build()
        val dash = DashSource(
            call = { client.newCall(Request.Builder().url(it).build()).execute() }, position = DashPosition(),
            time = DashClock({ source.now }, uptime = { currentTime }, newCall = client::newCall, userAgent = "test"),
            edgeOnly = false, clock = { currentTime }, log = { log += it },
        )
        dash.open("http://provider.test/live.mpd", numbered, okhttp3.Headers.headersOf())
        val end = runCatching { dash.run(saved) }.exceptionOrNull()
        assertTrue("$end", end is HlsDropped)
        assertInOrder(saved.numbers)
    }

    @Test
    fun `picture and sound are fetched side by side, each by its own segment length`() = runTest {
        fun track(name: String, seconds: Int, codec: String) = "<AdaptationSet mimeType=\"${if (name == "v") "video" else "audio"}/mp4\">" +
            "<SegmentTemplate media=\"$name-${'$'}Number${'$'}\" initialization=\"init\" duration=\"$seconds\"/>" +
            "<Representation id=\"$name\" bandwidth=\"1\" codecs=\"$codec\"/></AdaptationSet>"
        val mpd = "<MPD type=\"static\" mediaPresentationDuration=\"PT12S\"><Period>" +
            track("v", 4, "avc1.4d401f") + track("a", 2, "mp4a.40.2") + "</Period></MPD>"
        val saved = Saved(stopAfter = 99)
        assertEquals(null, connect(Channel(this, manifest = { mpd }) { if (it.length == 3) "x" else null }, saved))
        assertEquals(listOf("v-1", "a-1", "a-2", "v-2", "a-3", "a-4", "v-3", "a-5", "a-6"), saved.order.filter { it.length == 3 })

        val late = Saved(stopAfter = 99)
        val channel = Channel(this, manifest = { mpd }) {
            when {
                it == "v-1" && currentTime < 6_000 -> 404
                it.length == 3 -> "x"
                else -> null
            }
        }
        assertEquals(null, connect(channel, late))
        assertEquals(0, late.gaps)
        assertTrue(late.order.indexOf("a-6") in 0 until late.order.indexOf("v-1"))
    }

    @Test
    fun `a rewind buffer that comes back late joins the live edge and marks the hole`() = runTest {
        val position = DashPosition()
        val saved = Saved(stopAfter = 2)
        connect(Channel(this), saved, position, edgeOnly = true)
        testScheduler.advanceTimeBy(40_000)
        val again = Saved(stopAfter = 3)
        connect(Channel(this), again, position, edgeOnly = true)
        assertEquals(1, again.gaps)
        assertTrue("${saved.numbers} then ${again.numbers}", again.numbers.first() > saved.numbers.last() + 10)
    }

    @Test
    fun `a finished programme is taken whole and then ends`() = runTest {
        val saved = Saved(stopAfter = 99)
        assertEquals(null, connect(Channel(this, manifest = { manifest(type = "static") }), saved))
        assertEquals(listOf(1, 2, 3, 4), saved.numbers)
    }

    @Test
    fun `addresses with characters a URI refuses are asked for`() = runTest {
        val odd = manifest().replace("s-${'$'}Number${'$'}", "s-${'$'}Number${'$'}?token=a|b^c d")
        val saved = Saved(stopAfter = 2)
        assertEquals(null, connect(Channel(this, manifest = { odd }), saved))
        assertEquals(2, saved.numbers.size)
    }

    @Test
    fun `a channel that serves no segments at all counts as dropped`() = runTest {
        val end = connect(Channel(this) { if (it.startsWith("s-")) 404 else null }, Saved(stopAfter = 1))
        assertTrue("$end", end is HlsDropped)
        assertTrue("took ${currentTime}ms", currentTime < 30_000)
    }

    @Test
    fun `protected channels are refused for what they are`() = runTest {
        val mpd = manifest().replace("<SegmentTemplate", "<ContentProtection schemeIdUri=\"x\"/><SegmentTemplate")
        val end = connect(Channel(this, manifest = { mpd }), Saved(stopAfter = 1))
        assertEquals(HlsUnsupported.Reason.PROTECTED, (end as? HlsUnsupported)?.reason)
    }

    private fun broken(text: String): ResponseBody = object : ResponseBody() {
        override fun contentType(): MediaType? = null
        override fun contentLength() = -1L
        override fun source() = object : Source {
            var given = false
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (given) throw IOException("reset")
                given = true
                sink.writeUtf8(text)
                return text.length.toLong()
            }
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
        }.buffer()
    }

    private companion object {
        const val T0 = 1_000_000L
    }
}
