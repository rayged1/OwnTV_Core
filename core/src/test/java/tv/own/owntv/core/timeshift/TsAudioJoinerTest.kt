package tv.own.owntv.core.timeshift

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class TsAudioJoinerTest {

    private val out = ByteArrayOutputStream()
    private val joiner = TsAudioJoiner { b, o, n ->
        assertEquals("whole packets only", 0, n % 188)
        assertEquals(0x47, b[o].toInt())
        out.write(b, o, n)
    }

    // --- Building sources ---------------------------------------------------------------------------

    private fun packet(pid: Int, payload: ByteArray, start: Boolean = true, pcr: Long? = null): ByteArray {
        val p = ByteArray(188) { 0xFF.toByte() }
        p[0] = 0x47
        p[1] = ((if (start) 0x40 else 0) or (pid shr 8)).toByte()
        p[2] = pid.toByte()
        val from = 188 - payload.size
        if (from == 4) {
            p[3] = 0x10
        } else {
            p[3] = 0x30
            p[4] = (from - 5).toByte()
            if (from > 5) p[5] = if (pcr != null) 0x10 else 0
            if (pcr != null) {
                p[6] = (pcr shr 25).toByte(); p[7] = (pcr shr 17).toByte(); p[8] = (pcr shr 9).toByte()
                p[9] = (pcr shr 1).toByte(); p[10] = (((pcr and 1) shl 7) or 0x7E).toByte(); p[11] = 0
            }
        }
        payload.copyInto(p, from)
        return p
    }

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private fun section(table: Int, id: Int, body: ByteArray): ByteArray {
        val length = body.size + 9
        val s = bytes(table, 0xB0 or (length shr 8), length, id shr 8, id, 0xC1, 0, 0) + body
        val crc = referenceCrc(s)
        return s + bytes(crc ushr 24, crc ushr 16, crc ushr 8, crc)
    }

    /** Bit by bit from the standard's shift register, independent of the code under test. */
    private fun referenceCrc(b: ByteArray): Int {
        var r = 0xFFFFFFFFL
        for (byte in b) for (bit in 7 downTo 0) {
            val top = (r shr 31) and 1
            r = (r shl 1) and 0xFFFFFFFFL
            if (top != ((byte.toLong() shr bit) and 1)) r = r xor 0x04C11DB7L
        }
        return r.toInt()
    }

    private fun tablePacket(pid: Int, section: ByteArray): ByteArray =
        packet(pid, byteArrayOf(0) + section + ByteArray(183 - section.size) { 0xFF.toByte() })

    private class Es(val type: Int, val pid: Int, val descriptors: ByteArray = ByteArray(0))

    private fun tables(pcrPid: Int, vararg streams: Es): ByteArray {
        var body = bytes(0xE0 or (pcrPid shr 8), pcrPid, 0xF0, 0)
        for (s in streams) body += bytes(s.type, 0xE0 or (s.pid shr 8), s.pid, 0xF0, s.descriptors.size) + s.descriptors
        return tablePacket(0, section(0, 1, bytes(0, 1, 0xE1, 0x00))) + tablePacket(PMT, section(2, 1, body))
    }

    private fun stamp(t: Long) = bytes(
        0x21 or ((t shr 29) and 0x0E).toInt(), (t shr 22).toInt(), ((t shr 14) and 0xFE).toInt() or 1,
        (t shr 7).toInt(), ((t shl 1) and 0xFE).toInt() or 1,
    )

    private fun pes(id: Int, time: Long, data: ByteArray, sized: Boolean): ByteArray {
        val length = if (sized) data.size + 8 else 0
        return bytes(0, 0, 1, id, length shr 8, length, 0x80, 0x80, 5) + stamp(time and MASK) + data
    }

    /** [frames] pictures at 25 a second, three packets each. */
    private fun video(start: Long, frames: Int, tables: ByteArray = tables(VIDEO, Es(0x1B, VIDEO)), pid: Int = VIDEO): ByteArray {
        val o = ByteArrayOutputStream()
        o.write(tables)
        repeat(frames) { i ->
            val t = (start + i * 3600L) and MASK
            o.write(packet(pid, pes(0xE0, t, ByteArray(100) { 7 }, sized = false), pcr = t))
            repeat(2) { o.write(packet(pid, ByteArray(184) { 9 }, start = false)) }
        }
        return o.toByteArray()
    }

    private fun id3(time: Long): ByteArray {
        val data = "com.apple.streaming.transportStreamTimestamp\u0000".toByteArray() + ByteArray(8) { (time shr (56 - 8 * it)).toByte() }
        return "ID3".toByteArray() + bytes(4, 0, 0, 0, 0, 0, data.size + 10) + "PRIV".toByteArray() + bytes(0, 0, 0, data.size, 0, 0) + data
    }

    /** AAC at 48 kHz: 1920 ticks a frame. */
    private fun adts(frames: Int, size: Int = 200, rateIndex: Int = 3): ByteArray {
        val f = ByteArray(size) { 0x55 }
        bytes(0xFF, 0xF1, 0x40 or (rateIndex shl 2), 0x80 or (size shr 11), size shr 3, ((size and 7) shl 5) or 0x1F, 0xFC).copyInto(f)
        return repeated(f, frames)
    }

    private fun repeated(f: ByteArray, n: Int) = ByteArrayOutputStream().also { o -> repeat(n) { o.write(f) } }.toByteArray()

    // --- Reading the result -------------------------------------------------------------------------

    private class Packet(val pid: Int, val start: Boolean, val counter: Int, val payload: ByteArray, val raw: ByteArray)
    private class Sound(val time: Long, val streamId: Int, val data: ByteArray)

    private fun packets(b: ByteArray = out.toByteArray()) = (b.indices step 188).map { p ->
        val pid = ((b[p + 1].toInt() and 0x1F) shl 8) or (b[p + 2].toInt() and 0xFF)
        val control = b[p + 3].toInt() and 0xFF
        val from = if (control and 0x20 != 0) p + 5 + (b[p + 4].toInt() and 0xFF) else p + 4
        val payload = if (control and 0x10 != 0) b.copyOfRange(from, p + 188) else ByteArray(0)
        Packet(pid, b[p + 1].toInt() and 0x40 != 0, control and 0x0F, payload, b.copyOfRange(p, p + 188))
    }

    /** Type, PID and descriptors of each stream in every PMT written; checks each table's CRC. */
    private fun pmts(): List<List<Triple<Int, Int, String>>> = packets().filter { it.pid == PMT }.map { p ->
        val length = ((p.payload[2].toInt() and 0x0F) shl 8) or (p.payload[3].toInt() and 0xFF)
        val s = p.payload.copyOfRange(1, 4 + length)
        assertEquals("CRC", 0, referenceCrc(s))
        val streams = ArrayList<Triple<Int, Int, String>>()
        var i = 12 + (s[11].toInt() and 0xFF)
        while (i < s.size - 4) {
            val n = s[i + 4].toInt() and 0xFF
            streams += Triple(s[i].toInt() and 0xFF, ((s[i + 1].toInt() and 0x1F) shl 8) or (s[i + 2].toInt() and 0xFF), String(s, i + 5, n, Charsets.ISO_8859_1))
            i += 5 + n
        }
        streams
    }

    private fun audioPid() = pmts().last().last().second

    private fun sound(pid: Int = audioPid()): List<Sound> {
        val all = ArrayList<ByteArrayOutputStream>()
        packets().filter { it.pid == pid }.forEach {
            if (it.start) all += ByteArrayOutputStream()
            all.last().write(it.payload)
        }
        return all.map { it.toByteArray() }.map { b ->
            assertEquals("PES length", b.size, 6 + ((b[4].toInt() and 0xFF) shl 8 or (b[5].toInt() and 0xFF)))
            val t = ((b[9].toLong() and 0x0E) shl 29) or ((b[10].toLong() and 0xFF) shl 22) or ((b[11].toLong() and 0xFE) shl 14) or
                ((b[12].toLong() and 0xFF) shl 7) or ((b[13].toLong() and 0xFE) shr 1)
            Sound(t, b[3].toInt() and 0xFF, b.copyOfRange(14, b.size))
        }
    }

    private fun segment(n: Long, video: ByteArray, audio: ByteArray?, discontinuity: Boolean = false): Boolean {
        val ok = joiner.startSegment(n, audio, discontinuity)
        // Awkward chunks, as a network gives them.
        var p = 0
        while (p < video.size) {
            val take = minOf(1_001, video.size - p)
            joiner.video(video, p, take)
            p += take
        }
        joiner.endSegment()
        return ok
    }

    private fun assertCounters(vararg pids: Int) = pids.forEach { pid ->
        val counters = packets().filter { it.pid == pid }.map { it.counter }
        assertEquals("pid $pid", counters.indices.map { (counters.first() + it) and 0x0F }, counters)
    }

    // --- Tests --------------------------------------------------------------------------------------

    @Test
    fun `packed AAC is joined with its own times, whole frames and unbroken counters`() {
        val first = id3(90_000) + adts(50)
        val second = id3(90_000 + 96_000) + adts(50)
        assertTrue(segment(7, video(90_000, 27), first))
        assertTrue(segment(8, video(90_000 + 27 * 3600, 27), second))
        joiner.finish()

        assertEquals(listOf(Triple(0x1B, VIDEO, ""), Triple(0x0F, audioPid(), "")), pmts().first())
        assertEquals(1, pmts().distinct().size)
        val sound = sound()
        assertArrayEquals(adts(100), sound.fold(ByteArray(0)) { a, s -> a + s.data })
        var frames = 0
        sound.forEach {
            assertEquals(90_000L + frames * 1920, it.time)
            assertEquals(0xC0, it.streamId)
            frames += it.data.size / 200
        }
        assertCounters(0, PMT, audioPid())
    }

    @Test
    fun `the video's packets come out unchanged and in order`() {
        val source = video(90_000, 25)
        segment(1, source, id3(90_000) + adts(48))
        joiner.finish()
        val expected = packets(source).filter { it.pid == VIDEO }.fold(ByteArray(0)) { a, p -> a + p.raw }
        assertArrayEquals(expected, packets().filter { it.pid == VIDEO }.fold(ByteArray(0)) { a, p -> a + p.raw })
    }

    @Test
    fun `sound lies next to the picture of the same time`() {
        segment(1, video(90_000, 150), id3(90_000) + adts(281))
        val pid = audioPid()
        val times = sound().map { it.time }
        // Every PES of sound sits within two pictures of its own time.
        var now = 90_000L - 3600
        var index = 0
        packets().filter { it.start && (it.pid == VIDEO || it.pid == pid) }.forEach { p ->
            if (p.pid == VIDEO) now += 3600
            else assertTrue("sound ${times[index]} at picture $now", times[index++] - now in -1L..7200L)
        }
    }

    @Test
    fun `a missing audio segment is a hole and later sound keeps its time`() {
        segment(1, video(90_000, 25), id3(90_000) + adts(47))
        assertFalse(segment(2, video(180_000, 25), null))
        segment(3, video(270_000, 25), id3(270_000) + adts(47))
        joiner.finish()
        val times = sound().map { it.time }
        assertTrue(times.none { it in 181_000L until 270_000L })
        assertTrue(270_000L in times)
        assertCounters(audioPid())
    }

    @Test
    fun `without a tag sound starts with the first picture, runs on, and is aligned again after a hole`() {
        segment(1, video(90_000, 25), adts(50))
        segment(2, video(180_000, 25), adts(40))
        segment(3, video(270_000, 25), null)
        segment(4, video(360_000, 25), adts(40))
        joiner.finish()
        val times = sound().map { it.time }
        assertEquals(90_000L, times.first())
        assertTrue("goes on where the first segment's 50 frames ended", 90_000L + 50 * 1920 in times)
        assertFalse(180_000L in times)
        assertTrue(360_000L in times)
    }

    @Test
    fun `a sequence jump and a discontinuity align untagged sound again`() {
        segment(1, video(90_000, 25), adts(40))
        segment(5, video(500_000, 25), adts(40))
        segment(6, video(20_000, 25), adts(40), discontinuity = true)
        joiner.finish()
        val times = sound().map { it.time }
        assertTrue(500_000L in times)
        assertTrue(20_000L in times)
        assertCounters(audioPid())
    }

    @Test
    fun `an impossible tag is not believed`() {
        segment(1, video(900_000_000, 25), id3(0) + adts(40))
        joiner.finish()
        assertEquals(900_000_000L, sound().first().time)
    }

    @Test
    fun `times run over the end of the 33-bit clock`() {
        val start = (1L shl 33) - 45_000
        segment(1, video(start, 25), id3(start) + adts(47))
        segment(2, video(start + 90_000, 25), id3((start + 90_240) and MASK) + adts(47))
        joiner.finish()
        var frames = 0
        sound().forEach {
            assertEquals((start + frames * 1920L) and MASK, it.time)
            frames += it.data.size / 200
        }
        assertEquals(94, frames)
    }

    @Test
    fun `44100 Hz frames are counted without drift`() {
        segment(1, video(90_000, 250), id3(90_000) + adts(430, rateIndex = 4))
        joiner.finish()
        var frames = 0
        sound().forEach {
            assertEquals(90_000L + frames * 1024L * 90_000 / 44_100, it.time)
            frames += it.data.size / 200
        }
        assertEquals(430, frames)
    }

    @Test
    fun `AC-3 and E-AC-3 are described as what they are`() {
        // 48 kHz, 192 kbit/s: 768 bytes, 32 ms.
        val ac3 = ByteArray(768) { 0x11 }.also { bytes(0x0B, 0x77, 0, 0, 0x14, 0x40).copyInto(it) }
        segment(1, video(90_000, 25), id3(90_000) + repeated(ac3, 31))
        joiner.finish()
        assertEquals(0x81, pmts().last().last().first)
        assertEquals("\u0005\u0004AC-3", pmts().last().last().third)
        assertEquals(31, sound().sumOf { it.data.size } / 768)
        assertTrue(sound().all { it.streamId == 0xBD && (it.time - 90_000) % 2880 == 0L })

        // A first substream and a dependent one with further channels: one frame of time.
        out.reset()
        val main = ByteArray(400) { 0x11 }.also { bytes(0x0B, 0x77, 0x00, 199, 0x3F, 0x80).copyInto(it) }
        val more = ByteArray(200) { 0x11 }.also { bytes(0x0B, 0x77, 0x40, 99, 0x3F, 0x80).copyInto(it) }
        segment(2, video(180_000, 25), id3(180_000) + repeated(main + more, 31))
        joiner.finish()
        assertEquals(0x87, pmts().last().last().first)
        assertEquals("a changed format gets a new table version and one audio stream", 2, pmts().last().size)
        var frames = 0
        sound().forEach {
            assertEquals(180_000L + frames * 2880, it.time)
            assertEquals(0, it.data.size % 600)
            frames += it.data.size / 600
        }
        assertEquals(31, frames)
    }

    @Test
    fun `MP3 is joined`() {
        // MPEG-1 layer 3, 128 kbit/s, 48 kHz: 384 bytes, 24 ms.
        val mp3 = ByteArray(384) { 0x11 }.also { bytes(0xFF, 0xFB, 0x94, 0x00).copyInto(it) }
        segment(1, video(90_000, 25), id3(90_000) + repeated(mp3, 40))
        joiner.finish()
        assertEquals(0x03, pmts().last().last().first)
        var frames = 0
        sound().forEach {
            assertEquals(90_000L + frames * 2160, it.time)
            frames += it.data.size / 384
        }
        assertEquals(40, frames)
    }

    /** Audio in MPEG-TS on the PID the video uses too, one PES of four frames in several packets. */
    private fun audioTs(start: Long, count: Int): ByteArray {
        val o = ByteArrayOutputStream()
        o.write(tables(VIDEO, Es(0x0F, VIDEO, bytes(0x0A, 4, 'd'.code, 'e'.code, 'u'.code, 0))))
        repeat(count) { i ->
            val p = pes(0xC0, start + i * 7680, adts(4), sized = true)
            for (from in p.indices step 184) o.write(packet(VIDEO, p.copyOfRange(from, minOf(from + 184, p.size)), start = from == 0))
        }
        return o.toByteArray()
    }

    @Test
    fun `audio in MPEG-TS moves to a PID of its own with its times and description`() {
        segment(1, video(90_000, 25), audioTs(90_500, 12))
        joiner.finish()
        assertTrue(audioPid() != VIDEO)
        assertEquals("\u000A\u0004deu\u0000", pmts().last().last().third)
        assertEquals(List(12) { 90_500L + it * 7680 }, sound().map { it.time })
        assertArrayEquals(adts(48), sound().fold(ByteArray(0)) { a, s -> a + s.data })
        assertCounters(audioPid())
    }

    @Test
    fun `an audio packet cut by the end of a segment goes on in the next`() {
        val audio = audioTs(90_000, 24)
        val cut = 188 * (2 + 5 * 12 + 2) // in the middle of the thirteenth
        segment(1, video(90_000, 25), audio.copyOf(cut))
        segment(2, video(180_000, 25), audio.copyOfRange(cut, audio.size))
        joiner.finish()
        assertEquals(List(24) { 90_000L + it * 7680 }, sound().map { it.time })
    }

    @Test
    fun `sound already in the video goes, its clock and the subtitles stay`() {
        val tables = tables(AUDIO, Es(0x1B, VIDEO), Es(0x0F, AUDIO), Es(0x06, SUBS, bytes(0x59, 1, 0)))
        val o = ByteArrayOutputStream()
        o.write(video(90_000, 5, tables))
        o.write(packet(AUDIO, pes(0xC0, 90_000, adts(1, 100), sized = true), pcr = 88_000))
        o.write(packet(AUDIO, ByteArray(184), start = false))
        o.write(packet(SUBS, pes(0xBD, 90_000, ByteArray(20), sized = true)))
        segment(1, o.toByteArray(), id3(90_000) + adts(10))
        joiner.finish()
        assertEquals(listOf(VIDEO, SUBS, audioPid()), pmts().last().map { it.second })
        assertFalse(audioPid() == AUDIO)
        val clock = packets().single { it.pid == AUDIO }
        assertEquals("the clock, without a payload", 0, clock.payload.size)
        assertEquals(88_000L / 2, ((clock.raw[6].toLong() and 0xFF) shl 24) or ((clock.raw[7].toLong() and 0xFF) shl 16) or ((clock.raw[8].toLong() and 0xFF) shl 8) or (clock.raw[9].toLong() and 0xFF))
        assertEquals(1, packets().count { it.pid == SUBS })
    }

    @Test
    fun `the audio PID moves when the video takes it`() {
        segment(1, video(90_000, 5), id3(90_000) + adts(10))
        val taken = audioPid()
        segment(2, video(108_000, 5, tables(taken, Es(0x1B, taken)), pid = taken), id3(108_000) + adts(10))
        joiner.finish()
        assertEquals(taken, pmts().last().first().second)
        assertTrue(audioPid() != taken)
    }

    @Test
    fun `what is not sound or not MPEG-TS is reported`() {
        val fmp4 = bytes(0, 0, 0, 24) + "ftypiso5".toByteArray() + ByteArray(5_000)
        assertFalse(segment(1, video(90_000, 25), fmp4))
        assertTrue(joiner.videoIsTs)
        assertEquals("the picture is written all the same", 75, packets().count { it.pid == VIDEO })
        val other = TsAudioJoiner { _, _, _ -> error("nothing to write") }
        assertTrue(other.startSegment(1, adts(10)))
        other.video(fmp4, 0, fmp4.size)
        other.finish()
        assertFalse(other.videoIsTs)
    }

    @Test
    fun `the result can be cut for the rewind buffer`() {
        val pieces = mutableListOf(ByteArrayOutputStream())
        val cutter = TsCutter()
        val sink = object : TsCutter.Sink {
            override fun write(bytes: ByteArray, offset: Int, length: Int) = pieces.last().write(bytes, offset, length)
            override fun cut(durationMs: Long) { pieces += ByteArrayOutputStream() }
        }
        repeat(8) { segment(it.toLong(), video(90_000L + it * 90_000, 25), id3(90_000L + it * 90_000) + adts(47)) }
        val all = out.toByteArray()
        cutter.feed(all, 0, all.size, sink)
        assertTrue(cutter.synced)
        assertTrue(pieces.size > 1)
        pieces.forEach { assertEquals(listOf(0, PMT), packets(it.toByteArray()).take(2).map { p -> p.pid }) }
    }

    private companion object {
        const val PMT = 0x100
        const val VIDEO = 0x101
        const val AUDIO = 0x102
        const val SUBS = 0x103
        const val MASK = (1L shl 33) - 1
    }
}
