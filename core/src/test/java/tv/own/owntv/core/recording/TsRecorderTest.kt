package tv.own.owntv.core.recording

import android.content.ContextWrapper
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.storage.MediaTarget
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.PMT_PID
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.VIDEO_PID
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.packet
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.patPayload
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.pmtPayload
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.Files

/** The files of a recording: what each connection adds to them, and when another one begins. */
class TsRecorderTest {

    private val dir = Files.createTempDirectory("recorder").toFile()
    private val file = File(dir, "News.ts")
    private val context = ContextWrapper(null)

    @After
    fun cleanUp() { dir.deleteRecursively() }

    private fun output(limit: Long? = null, open: (MediaTarget) -> OutputStream = { it.openOutput(append = true) }) =
        RecordingOutput(MediaTarget.Path(file), RecordingParts(context, MediaTarget.Path(file)), limit, open)

    /** Half-second pictures from [from] to [until] ms, a keyframe every two seconds, tables in front. */
    private fun ts(from: Long, until: Long): ByteArray = ByteArrayOutputStream().apply {
        write(packet(pid = 0, pusi = true, payload = patPayload()))
        write(packet(pid = PMT_PID, pusi = true, payload = pmtPayload()))
        for (ms in from until until step 500) write(packet(pid = VIDEO_PID, pusi = true, rai = ms % 2_000 == 0L, pcrMs = ms))
    }.toByteArray()

    /** Of the whole packets; a file that was left for the next one may end in half of one. */
    private fun clocks(bytes: ByteArray): List<Long> = (0..bytes.size - 188 step 188).mapNotNull { p ->
        if (bytes[p + 3].toInt() and 0x20 == 0) return@mapNotNull null
        (((bytes[p + 6].toLong() and 0xFF) shl 25) or ((bytes[p + 7].toLong() and 0xFF) shl 17) or
            ((bytes[p + 8].toLong() and 0xFF) shl 9) or ((bytes[p + 9].toLong() and 0xFF) shl 1) or
            ((bytes[p + 10].toLong() and 0xFF) shr 7)) / 90
    }

    private fun record(memory: TsJoin, output: RecordingOutput, bytes: ByteArray, chunk: Int = 1_000) {
        val recorder = TsRecorder(memory, output, { 0L })
        bytes.toList().chunked(chunk).forEach { recorder.feed(it.toByteArray(), it.size) }
        output.close()
    }

    @Test
    fun `the first connection is written byte for byte, whatever leads it`() {
        val bytes = ByteArray(77) { 9 } + ts(0, 10_000)
        record(TsJoin(), output(), bytes)
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test
    fun `what the provider sends again after a drop is not written twice`() {
        val memory = TsJoin()
        val output = output()
        record(memory, output, ts(0, 40_000))
        assertEquals(39_500L, memory.clockMs)
        record(memory, output, ts(15_000, 50_000))
        val clocks = clocks(file.readBytes())
        assertEquals(clocks.sorted().distinct(), clocks)
        assertEquals((0L until 50_000L step 500).toList(), clocks)
    }

    private fun again(memory: TsJoin, output: RecordingOutput, bytes: ByteArray, laterMs: Long) {
        val recorder = TsRecorder(memory, output, { 0L }, archiveLaterMs = laterMs)
        bytes.toList().chunked(1_000).forEach { recorder.feed(it.toByteArray(), it.size) }
        output.close()
    }

    /** An archive always begins at the start of the programme, however much of it is here. */
    @Test
    fun `an archive that begins again after minutes is not written twice`() {
        val memory = TsJoin()
        val output = output()
        again(memory, output, ts(50_000, 650_000), laterMs = 0)
        again(memory, output, ts(50_000, 700_000), laterMs = 0)
        // Asked for from later on, and served from the start all the same.
        again(memory, output, ts(50_000, 750_000), laterMs = 600_000)
        assertEquals((50_000L until 750_000L step 500).toList(), clocks(file.readBytes()))
        assertEquals(699_500L, memory.savedMs)
    }

    @Test
    fun `an archive asked for from later on goes on, also when its clock starts anew`() {
        val memory = TsJoin()
        val output = output()
        again(memory, output, ts(0, 600_000), laterMs = 0)
        again(memory, output, ts(540_000, 650_000), laterMs = 540_000)
        assertEquals((0L until 650_000L step 500).toList(), clocks(file.readBytes()))
        again(memory, output, ts(0, 100_000), laterMs = 600_000)
        assertEquals("ten minutes and what came since", 699_500L, memory.savedMs)
    }

    @Test
    fun `a stream that is not TS is written as it is on every connection`() {
        val memory = TsJoin()
        val output = output()
        // Sync bytes at random places, as any other stream has them.
        val other = java.util.Random(7).let { random -> ByteArray(300_000).also(random::nextBytes) }
        record(memory, output, other, chunk = 8_192)
        assertNull(memory.clockMs)
        record(memory, output, other, chunk = 8_192)
        assertArrayEquals(other + other, file.readBytes())
    }

    @Test
    fun `a channel that stops being TS is still recorded`() {
        val memory = TsJoin()
        val output = output()
        val before = ts(0, 10_000)
        record(memory, output, before)
        val other = ByteArray(700_000) { 1 }
        record(memory, output, other, chunk = 64 * 1024)
        assertArrayEquals(before + other, file.readBytes())
    }

    @Test
    fun `at the limit it goes on in a second file that begins with the tables and a keyframe`() {
        val bytes = ts(0, 20_000)
        val output = output(limit = 5_000)
        record(TsJoin(), output, bytes)
        val parts = listOf(file, File(dir, "News (2).ts"), File(dir, "News (3).ts")).filter(File::exists)
        assertTrue(parts.size >= 2)
        // Nothing is missing; only the first packet of the keyframe may be in both files.
        val clocks = parts.flatMap { clocks(it.readBytes()) }
        assertEquals((0L until 20_000L step 500).toList(), clocks.distinct())
        assertEquals(clocks.sorted(), clocks)
        assertTrue(clocks.size < 40 + parts.size)
        parts.drop(1).forEach { part ->
            assertEquals(0L, clocks(part.readBytes()).first() % 2_000)
            assertArrayEquals(bytes.copyOf(376), part.readBytes().copyOf(376))
        }
        assertEquals(parts.sumOf(File::length), output.totalBytes)
        // A later run goes on in the last file.
        assertEquals(output.totalBytes, output(limit = 5_000).totalBytes)
        assertEquals(parts.drop(1).map { it.name }, RecordingParts(context, MediaTarget.Path(file)).others().map { it.displayName })
    }

    /** A drive that takes [room] bytes per file and then answers as FAT32 does. */
    private fun small(room: Int): (MediaTarget) -> OutputStream = { target ->
        val out = target.openOutput(append = true)
        object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (target.length() + len > room) throw IOException("write failed: EFBIG (File too large)")
                out.write(b, off, len)
            }
            override fun close() = out.close()
        }
    }

    @Test
    fun `a drive that refuses a larger file gets the segment whole in the next one`() {
        val output = output(open = small(room = 10))
        output.beginStream()
        output.beginSegment(resumed = false)
        output.write("aaaa".toByteArray(), 0, 4)
        output.endSegment()
        output.beginSegment(resumed = false)
        output.write("bbbb".toByteArray(), 0, 4)
        output.write("BBBB".toByteArray(), 0, 4)
        output.endSegment()
        assertEquals("bbbbBBBB", File(dir, "News (2).ts").readText())
        assertTrue(file.readText().startsWith("aaaa"))
    }

    @Test
    fun `another write error is the drive's and never the channel's`() {
        val output = output(open = { throw IOException("EROFS (Read-only file system)") })
        output.beginSegment(resumed = false)
        val error = runCatching { output.write(ByteArray(4), 0, 4) }.exceptionOrNull()
        assertTrue("$error", error is WriteFailure)
        assertFalse(File(dir, "News (2).ts").exists())
    }

    @Test
    fun `fragment clocks share an origin across tracks and a broken read`() {
        fun int(value: Int) = ByteBuffer.allocate(4).putInt(value).array()
        fun box(type: String, data: ByteArray) = int(data.size + 8) + type.toByteArray() + data
        fun track(id: Int, rate: Int) = box("trak",
            box("tkhd", ByteArray(12) + int(id)) + box("mdia", box("mdhd", ByteArray(12) + int(rate))))
        fun fragment(video: Long, audio: Int): ByteArray {
            fun times(id: Int, data: ByteArray) = box("traf",
                box("tfhd", int(0) + int(id)) + box("tfdt", data))
            return box("moof", times(1, int(1 shl 24) + ByteBuffer.allocate(8).putLong(video).array()) +
                times(2, int(0) + int(audio))) + box("mdat", ByteArray(45) { 7 })
        }
        val header = box("moov", track(1, 90_000) + track(2, 48_000))
        val first = fragment(5_400_000_000L, -1_414_966_816)
        val second = fragment(5_400_090_000L, -1_414_918_816)
        val out = output()
        out.beginFragments(header)
        out.beginSegment(false)
        out.write(first, 0, 17)
        out.endSegment(false)
        out.beginFragments(header)
        out.beginSegment(true)
        out.write(first, 17, first.size - 17)
        out.endSegment()
        out.beginFragments(header)
        out.beginSegment(false)
        second.indices.forEach { out.write(second, it, 1) }
        out.endSegment()
        assertArrayEquals(header + fragment(90_000, 48_480) + fragment(180_000, 96_480),
            File(dir, "News.mp4").readBytes())
    }

    @Test
    fun `fragments whose clock is set back go on behind what is there`() {
        fun int(value: Int) = ByteBuffer.allocate(4).putInt(value).array()
        fun box(type: String, data: ByteArray) = int(data.size + 8) + type.toByteArray() + data
        fun fragment(seconds: Int) = box("moof", box("traf", box("tfhd", int(0) + int(1)) + box("tfdt", int(0) + int(seconds * 1_000))))
        val header = box("moov", box("trak", box("tkhd", ByteArray(12) + int(1)) + box("mdia", box("mdhd", ByteArray(12) + int(1_000)))))
        val out = output()
        out.beginFragments(header)
        // 1005 is only sound that comes a little early; 5 is a clock set back.
        for (at in listOf(1_000, 1_010, 1_005, 5, 11)) {
            out.beginSegment(false)
            fragment(at).let { out.write(it, 0, it.size) }
            out.endSegment()
        }
        assertArrayEquals(header + fragment(1) + fragment(11) + fragment(6) + fragment(21) + fragment(27), File(dir, "News.mp4").readBytes())
    }

    @Test
    fun `the start of a segment that is fetched again is cut off`() {
        file.writeBytes(ByteArray(10) { it.toByte() })
        val out = output()
        out.cutBack(20)
        assertEquals("nothing to cut", 10L, out.totalBytes)
        out.cutBack(6)
        out.beginSegment(false)
        out.write(byteArrayOf(9), 0, 1)
        out.endSegment()
        assertArrayEquals(byteArrayOf(0, 1, 2, 3, 4, 5, 9), file.readBytes())
        assertEquals(7L, out.totalBytes)
    }

    @Test
    fun `fragments go into an mp4 behind their header, another header into another file`() {
        val output = output()
        output.beginFragments("init1".toByteArray())
        output.beginSegment(resumed = false)
        output.write("a".toByteArray(), 0, 1)
        output.endSegment()
        output.beginFragments("init1".toByteArray()) // read again after a reconnect
        output.beginSegment(resumed = false)
        output.write("b".toByteArray(), 0, 1)
        output.endSegment()
        output.beginFragments("init2".toByteArray())
        assertFalse(output.canResume)
        output.beginSegment(resumed = false)
        output.write("c".toByteArray(), 0, 1)
        output.endSegment()
        assertEquals("News.mp4", output.first.displayName)
        assertEquals("init1ab", File(dir, "News.mp4").readText())
        assertEquals("init2c", File(dir, "News (2).mp4").readText())
        assertFalse(file.exists())
    }

    @Test
    fun `picture and sound pairs get a new pair for another header`() {
        val pair = HlsPair(temp = { File(dir, "temp-$it.part") }, limitBytes = null)
        fun segment(track: Int, text: String) {
            pair.begin(track, resumed = false)
            pair.write(track, text.toByteArray(), 0, text.length)
            pair.close()
        }
        pair.header(0, "V".toByteArray()); segment(0, "1")
        pair.header(1, "S".toByteArray()); segment(1, "1")
        pair.header(0, "V".toByteArray()); segment(0, "2")
        pair.header(0, "W".toByteArray()); segment(0, "3")
        segment(1, "3")
        assertEquals(
            listOf(listOf("V12", "S1"), listOf("W3", "S3")),
            (0..3).map { File(dir, "temp-$it.part").readText() }.chunked(2),
        )
        // Both halves change, one after the other: that is one change, and one more pair.
        pair.header(0, "Y".toByteArray()); segment(0, "4")
        pair.header(1, "T".toByteArray()); segment(1, "4")
        assertEquals(listOf("Y4", "T4"), (4..5).map { File(dir, "temp-$it.part").readText() })
        // Left behind by an earlier run: another one starts beside them.
        HlsPair(temp = { File(dir, "temp-$it.part") }, limitBytes = null).header(0, "X".toByteArray())
        assertEquals("X", File(dir, "temp-6.part").readText())
    }
}
