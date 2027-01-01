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
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.timeshift.HlsMaster
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.PMT_PID
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.VIDEO_PID
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.packet
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.patPayload
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.pmtPayload
import java.io.ByteArrayOutputStream
import java.io.IOException

/** What is saved of an HLS channel across drops, restarts and odd playlists. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class HlsSourceTest {

    /** Answers by path; a null answer is a 404. The n-th request for a path gets the n-th answer, then the last. */
    private inner class Provider(vararg answers: Pair<String, List<Any?>>) {
        private val answers = answers.toMap()
        val asked = mutableListOf<String>()

        private val client = OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath.trimStart('/')
            val given = this.answers[path].orEmpty()
            val answer = given.getOrNull(minOf(asked.count { it == path }, given.size - 1))
            asked += path
            if (answer is IOException) throw answer
            val body = when (answer) {
                is String -> answer.toByteArray().toResponseBody()
                is ByteArray -> answer.toResponseBody()
                is Broken -> answer.body()
                else -> ByteArray(0).toResponseBody()
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(if (answer == null) 404 else 200).message("").body(body).build()
        }.build()

        fun call(url: String): Response = client.newCall(Request.Builder().url(url).build()).execute()
    }

    /** [bytes], and then the connection is gone. */
    private class Broken(val bytes: String) {
        fun body(): ResponseBody = object : ResponseBody() {
            override fun contentType(): MediaType? = null
            override fun contentLength() = -1L
            override fun source(): BufferedSource = object : Source {
                var given = false
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (given) throw IOException("reset")
                    given = true
                    sink.writeUtf8(bytes)
                    return bytes.length.toLong()
                }
                override fun timeout() = Timeout.NONE
                override fun close() = Unit
            }.buffer()
        }
    }

    private class Saved : HlsSink {
        val main = ByteArrayOutputStream()
        val sound = ByteArrayOutputStream()
        val headers = mutableListOf<String>()
        var gaps = 0
        var segments = 0
        val order = mutableListOf<String>()
        /** Something was written since the last end. */
        var open = false
        override suspend fun proceed() = true
        override fun gap() { gaps++ }
        override fun header(track: HlsTrack, init: ByteArray) { headers += "$track:${String(init)}" }
        override fun resumes(track: HlsTrack) = true
        override fun begin(track: HlsTrack, segment: HlsMediaPlaylist.Segment, resumed: Boolean) { segments++; order += segment.uri }
        override fun write(track: HlsTrack, bytes: ByteArray, offset: Int, length: Int) {
            open = true
            (if (track == HlsTrack.MAIN) main else sound).write(bytes, offset, length)
        }
        override fun end(track: HlsTrack, segment: HlsMediaPlaylist.Segment, complete: Boolean) { open = false }
        override fun finished() { open = false }
        val text get() = main.toString("UTF-8")
    }

    private fun list(first: Int, vararg uris: String, end: Boolean = false, map: String? = null) = buildString {
        append("#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:$first\n")
        map?.let { append("#EXT-X-MAP:URI=\"$it\"\n") }
        uris.forEach { append("#EXTINF:4,\n$it\n") }
        if (end) append("#EXT-X-ENDLIST\n")
    }

    private fun segments(vararg names: String) = names.map { it to listOf<Any?>("$it;") }.toTypedArray()

    /** One connection; how it ended. */
    private suspend fun TestScope.connect(
        provider: Provider, position: HlsPosition, sink: HlsSink, edgeOnly: Boolean = false, archive: Boolean = false,
    ): Exception? {
        val source = HlsSource(
            call = provider::call, position = position,
            choose = { master, previous -> HlsMaster.chooseForRecording(master, null, previous) },
            edgeOnly = edgeOnly, archive = archive, soundFile = true, clock = { currentTime }, log = {},
        )
        return try {
            val url = "http://provider.test/live.m3u8"
            source.open(url, String(provider.call(url).use { it.body.bytes() }))
            source.run(sink)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e
        }
    }

    @Test
    fun `an archive retry fills only refusals after the last written segment`() = runTest {
        val provider = Provider(
            "live.m3u8" to listOf(list(1, "a", "b", "c", "d", end = true)),
            *segments("a", "c"), "b" to listOf(null, "b;"), "d" to listOf(null, "d;"),
        )
        val position = HlsPosition()
        val saved = Saved()
        assertEquals(null, connect(provider, position, saved, archive = true))
        assertEquals("a;c;", saved.text)
        assertEquals(null, connect(provider, position, saved, archive = true))
        assertEquals("a;c;d;", saved.text)
        assertEquals(1, provider.asked.count { it == "b" })
        assertEquals(2, provider.asked.count { it == "d" })
    }

    @Test
    fun `a live channel starts at its last three segments, a finished one at its first`() = runTest {
        val all = segments("a", "b", "c", "d", "e")
        val live = Saved()
        connect(Provider("live.m3u8" to listOf(list(1, "a", "b", "c", "d", "e"), null), *all), HlsPosition(), live)
        assertEquals("c;d;e;", live.text)

        val finished = Saved()
        val end = connect(Provider("live.m3u8" to listOf(list(1, "a", "b", "c", "d", "e", end = true)), *all), HlsPosition(), finished)
        assertEquals(null, end)
        assertEquals("a;b;c;d;e;", finished.text)

        val archive = Saved()
        connect(Provider("live.m3u8" to listOf(list(1, "a", "b", "c", "d", "e"), null), *all), HlsPosition(), archive, archive = true)
        assertEquals("a;b;c;d;e;", archive.text)
    }

    @Test
    fun `a failed poll neither repeats nor loses a segment`() = runTest {
        val provider = Provider(
            "live.m3u8" to listOf(list(1, "a", "b", "c"), null, list(1, "a", "b", "c", "d", "e"), null),
            *segments("a", "b", "c", "d", "e"),
        )
        val position = HlsPosition()
        val saved = Saved()
        assertTrue(connect(provider, position, saved) is HlsDropped)
        connect(provider, position, saved)
        assertEquals("a;b;c;d;e;", saved.text)
        assertEquals(0, saved.gaps)
    }

    @Test
    fun `a segment that broke off goes on where it stopped`() = runTest {
        val half = "b".repeat(3_000)
        val provider = Provider(
            "live.m3u8" to listOf(list(1, "a", "b"), list(1, "a", "b"), null),
            "a" to listOf("a;"), "b" to listOf(Broken(half), "${half}BBB;"),
        )
        val position = HlsPosition()
        val saved = Saved()
        connect(provider, position, saved)
        assertEquals("a;$half", saved.text)
        connect(provider, position, saved)
        assertEquals("a;${half}BBB;", saved.text)
    }

    @Test
    fun `a window that has scrolled past is taken from where it is now`() = runTest {
        val provider = Provider(
            "live.m3u8" to listOf(list(1, "a", "b"), list(7, "g", "h"), null), *segments("a", "b", "g", "h"),
        )
        val saved = Saved()
        connect(provider, HlsPosition(), saved)
        assertEquals("a;b;g;h;", saved.text)
        assertEquals(1, saved.gaps)
    }

    @Test
    fun `an encoder that counts from zero again is joined at once`() = runTest {
        val provider = Provider(
            "live.m3u8" to listOf(list(5000, "a", "b", "c"), list(0, "x", "y"), null), *segments("a", "b", "c", "x", "y"),
        )
        val saved = Saved()
        connect(provider, HlsPosition(), saved)
        assertEquals("a;b;c;x;y;", saved.text)
    }

    @Test
    fun `a list from a lagging server is not taken for a restart`() = runTest {
        val provider = Provider(
            "live.m3u8" to listOf(list(5, "a", "b", "c"), list(4, "z", "a", "b"), list(6, "b", "c", "d"), null),
            *segments("a", "b", "c", "d", "z"),
        )
        val saved = Saved()
        connect(provider, HlsPosition(), saved)
        assertEquals("a;b;c;d;", saved.text)
    }

    @Test
    fun `a count that went back only a little is joined after a wait`() = runTest {
        val provider = Provider(
            "live.m3u8" to listOf(list(3, "a", "b", "c"), list(2, "x", "y")), *segments("a", "b", "c", "x", "y"),
        )
        val saved = Saved()
        assertTrue(connect(provider, HlsPosition(), saved) is HlsDropped)
        assertEquals("a;b;c;x;y;", saved.text)
    }

    @Test
    fun `a list that gives nothing new any more counts as a drop`() = runTest {
        val provider = Provider("live.m3u8" to listOf(list(1, "a", "b")), *segments("a", "b"))
        val saved = Saved()
        assertTrue(connect(provider, HlsPosition(), saved) is HlsDropped)
        assertTrue("gave up after ${currentTime}ms", currentTime in 15_000..20_000)
        assertEquals("a;b;", saved.text)
    }

    @Test
    fun `a rewind buffer woken after minutes joins the live edge, a recording takes all it missed`() = runTest {
        fun provider() = Provider(
            "live.m3u8" to listOf(list(1, "a"), null, list(1, "a", "b", "c", "d", "e", "f"), null),
            *segments("a", "b", "c", "d", "e", "f"),
        )
        for ((edgeOnly, expected) in listOf(true to "a;d;e;f;", false to "a;b;c;d;e;f;")) {
            val position = HlsPosition()
            val saved = Saved()
            val provider = provider()
            repeat(2) { connect(provider, position, saved, edgeOnly) }
            assertEquals(expected, saved.text)
        }
    }

    @Test
    fun `a signed address with odd characters is asked for, not skipped`() = runTest {
        val provider = Provider("live.m3u8" to listOf(list(1, "a?t=x|y^z w", end = true)), *segments("a"))
        val saved = Saved()
        connect(provider, HlsPosition(), saved)
        assertEquals("a;", saved.text)
    }

    @Test
    fun `a segment that is a playlist is never saved`() = runTest {
        val provider = Provider("live.m3u8" to listOf(list(1, "a", end = true)), "a" to listOf("#EXTM3U\n#EXTINF:4,\nx"))
        val saved = Saved()
        assertTrue(connect(provider, HlsPosition(), saved) is HlsDropped)
        assertEquals("", saved.text)
    }

    @Test
    fun `an endless answer in place of a playlist is refused by its size`() {
        val declared = object : ResponseBody() {
            override fun contentType(): MediaType? = null
            override fun contentLength() = MAX_PLAYLIST_BYTES + 1
            override fun source(): BufferedSource = Buffer()
        }
        val response = Response.Builder().request(Request.Builder().url("http://provider.test/").build())
            .protocol(Protocol.HTTP_1_1).code(200).message("").body(declared).build()
        assertThrows(HlsDropped::class.java) { response.wholeBody(MAX_PLAYLIST_BYTES, "playlist") }
    }

    // --- Fragmented MP4 and separate sound ---

    @Test
    fun `the init segment comes first, and again only when its address changed`() = runTest {
        val provider = Provider(
            "live.m3u8" to listOf(list(1, "a", map = "i1?sig=1"), list(1, "a", "b", map = "i1?sig=2"), list(3, "c", map = "i2"), null),
            "i1" to listOf("one"), "i2" to listOf("two"), *segments("a", "b", "c"),
        )
        val saved = Saved()
        connect(provider, HlsPosition(), saved)
        assertEquals(listOf("MAIN:one", "MAIN:two"), saved.headers)
        assertEquals("a;b;c;", saved.text)
        assertEquals(1, provider.asked.count { it == "i1" })
    }

    private val master = "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"x\",URI=\"sound.m3u8\"\n" +
        "#EXT-X-STREAM-INF:BANDWIDTH=1,AUDIO=\"a\"\nvideo.m3u8\n"

    @Test
    fun `fragmented picture and sound are delivered as two tracks from the same segment on`() = runTest {
        val provider = Provider(
            "live.m3u8" to listOf(master),
            "video.m3u8" to listOf(list(1, "v1", "v2", "v3", "v4", end = false, map = "vi"), null),
            "sound.m3u8" to listOf(list(1, "s1", "s2", "s3", "s4", "s5", map = "si")),
            "vi" to listOf("vi"), "si" to listOf("si"), *segments("v1", "v2", "v3", "v4", "s1", "s2", "s3", "s4", "s5"),
        )
        val saved = Saved()
        connect(provider, HlsPosition(), saved)
        assertEquals("v2;v3;v4;", saved.text)
        assertEquals("s2;s3;s4;s5;", saved.sound.toString("UTF-8"))
        assertEquals(listOf("MAIN:vi", "SOUND:si"), saved.headers)
        assertEquals("side by side", listOf("v2", "s2", "v3", "s3", "v4", "s4", "s5"), saved.order)
    }

    /** The drive takes no larger file in the middle of a programme that is listed whole. */
    @Test
    fun `the sound goes into the same pair as its picture`() = runTest {
        val names = (1..6).map { "v$it" }.toTypedArray()
        val sounds = (1..6).map { "s$it" }.toTypedArray()
        val provider = Provider(
            "live.m3u8" to listOf(master), "video.m3u8" to listOf(list(1, *names, end = true, map = "vi")),
            "sound.m3u8" to listOf(list(1, *sounds, end = true, map = "si")),
            "vi" to listOf("V"), "si" to listOf("S"), *segments(*names, *sounds),
        )
        val dir = java.nio.file.Files.createTempDirectory("pair").toFile()
        val pair = HlsPair({ java.io.File(dir, "$it") }, limitBytes = 7)
        connect(provider, HlsPosition(), object : HlsSink {
            override suspend fun proceed() = true
            override fun header(track: HlsTrack, init: ByteArray) = pair.header(track.ordinal, init)
            override fun resumes(track: HlsTrack) = pair.resumes(track.ordinal)
            override fun begin(track: HlsTrack, segment: HlsMediaPlaylist.Segment, resumed: Boolean) = pair.begin(track.ordinal, resumed)
            override fun write(track: HlsTrack, bytes: ByteArray, offset: Int, length: Int) = pair.write(track.ordinal, bytes, offset, length)
            override fun end(track: HlsTrack, segment: HlsMediaPlaylist.Segment, complete: Boolean) = pair.close()
        })
        val files = (0..5).map { java.io.File(dir, "$it").readText() }
        dir.deleteRecursively()
        assertEquals(listOf("Vv1;v2;", "Ss1;s2;", "Vv3;v4;", "Ss3;s4;", "Vv5;v6;", "Ss5;s6;"), files)
    }

    /** The table with a right checksum: the joiner ignores a damaged one, as players do. */
    private fun ByteArray.checked(): ByteArray {
        var crc = -1
        for (i in 1 until size - 4) for (bit in 7 downTo 0) {
            val top = (crc ushr 31) xor ((this[i].toInt() shr bit) and 1)
            crc = (crc shl 1) xor (if (top == 1) 0x04C11DB7 else 0)
        }
        for (i in 0..3) this[size - 4 + i] = (crc ushr (24 - 8 * i)).toByte()
        return this
    }

    private fun picture(ms: Long): ByteArray {
        val t = ms * 90
        return intArrayOf(
            0, 0, 1, 0xE0, 0, 0, 0x80, 0x80, 5, 0x21 or ((t shr 29) and 0x0E).toInt(), (t shr 22).toInt(),
            ((t shr 14) and 0xFE).toInt() or 1, (t shr 7).toInt(), ((t shl 1) and 0xFE).toInt() or 1,
        ).map(Int::toByte).toByteArray()
    }

    private fun tsSegment(startMs: Long): ByteArray = ByteArrayOutputStream().apply {
        write(packet(pid = 0, pusi = true, payload = patPayload().checked()))
        write(packet(pid = PMT_PID, pusi = true, payload = pmtPayload().checked()))
        for (ms in startMs until startMs + 2_000 step 500) {
            write(packet(pid = VIDEO_PID, pusi = true, rai = ms == startMs, pcrMs = ms, payload = picture(ms)))
        }
    }.toByteArray()

    /** Silent AAC frames as packed audio. */
    private fun aac(frames: Int = 10): ByteArray = ByteArrayOutputStream().apply {
        repeat(frames) {
            val size = 7 + 20
            write(byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x4C, 0x80.toByte(), (size shr 3).toByte(), ((size and 7) shl 5 or 0x1F).toByte(), 0xFC.toByte()))
            write(ByteArray(20))
        }
    }.toByteArray()

    @Test
    fun `separate sound is joined into the transport stream`() = runTest {
        val provider = Provider(
            "live.m3u8" to listOf(master),
            "video.m3u8" to listOf(list(1, "v1", "v2", end = true)), "sound.m3u8" to listOf(list(1, "s1", "s2", end = true)),
            "v1" to listOf(tsSegment(0)), "v2" to listOf(tsSegment(2_000)), "s1" to listOf(aac()), "s2" to listOf(aac(200)),
        )
        val saved = Saved()
        assertEquals(null, connect(provider, HlsPosition(), saved))
        val bytes = saved.main.toByteArray()
        assertEquals(0, bytes.size % 188)
        val pids = bytes.indices.step(188).map { ((bytes[it + 1].toInt() and 0x1F) shl 8) or (bytes[it + 2].toInt() and 0xFF) }
        assertEquals(8, pids.count { it == VIDEO_PID })
        assertTrue("sound packets are there: $pids", pids.any { it !in setOf(0, PMT_PID, VIDEO_PID) })
        assertFalse("the sound held back to the end is closed too", saved.open)
    }

    @Test
    fun `a sound that cannot be read is a failure, never a silent copy`() = runTest {
        fun provider(sound: Any?) = Provider(
            "live.m3u8" to listOf(master),
            "video.m3u8" to listOf(list(1, "v1")), "sound.m3u8" to listOf(list(1, "s1")),
            "v1" to listOf(tsSegment(0)), "s1" to listOf(sound),
        )
        val unknown = Saved()
        val refused = connect(provider("not a sound at all"), HlsPosition(), unknown)
        assertEquals(HlsUnsupported.Reason.SOUND, (refused as? HlsUnsupported)?.reason)
        assertEquals(0, unknown.main.size())
        val missing = Saved()
        assertTrue(connect(provider(null), HlsPosition(), missing) is HlsDropped)
        assertEquals(0, missing.main.size())
    }

    @Test
    fun `a sound list that starts later does not hold the recording up`() = runTest {
        val provider = Provider(
            "live.m3u8" to listOf(master),
            "video.m3u8" to listOf(list(1, "v1", "v2", end = true)), "sound.m3u8" to listOf(list(2, "s2", end = true)),
            "v2" to listOf(tsSegment(2_000)), "s2" to listOf(aac()),
        )
        val saved = Saved()
        assertEquals(null, connect(provider, HlsPosition(), saved))
        assertFalse("v1" in provider.asked)
        assertTrue(saved.main.size() > 0)
    }

    @Test
    fun `sample encryption is refused for good`() = runTest {
        val provider = Provider("live.m3u8" to listOf("#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"k\"\n#EXTINF:4,\na"))
        val end = connect(provider, HlsPosition(), Saved())
        assertEquals(HlsUnsupported.Reason.ENCRYPTED, (end as? HlsUnsupported)?.reason)
    }
}
