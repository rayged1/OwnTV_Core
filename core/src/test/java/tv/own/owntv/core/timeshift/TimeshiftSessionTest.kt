package tv.own.owntv.core.timeshift

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** The buffer on disk: pieces, the wall clock, gaps, dropping, and readers that follow the edge. */
class TimeshiftSessionTest {

    private val dir: File = Files.createTempDirectory("timeshift-test").toFile()
    private val now = AtomicLong(1_000_000L)
    private val session = TimeshiftSession("tok", "ch", File(dir, "s"), clock = { now.get() })

    @After
    fun cleanUp() {
        session.close()
        runCatching { dir.deleteRecursively() }
    }

    @Test
    fun `only new bytes end a running download stall`() {
        session.downloading = true
        session.beginPiece()
        session.write(byteArrayOf(1), 0, 1)
        session.flush()
        now.addAndGet(500)
        assertEquals(0L, session.stalledForMs())
        session.reconnecting = true
        assertEquals(500L, session.stalledForMs())
        now.addAndGet(45_500)
        session.flush()
        assertEquals(46_000L, session.stalledForMs())
        session.endPiece(1000)
        session.markGap()
        now.addAndGet(14_000)
        assertEquals(60_000L, session.stalledForMs())
        piece(byteArrayOf(2), 1000)
        assertEquals(0L, session.stalledForMs())
        session.downloading = false
        assertNull(session.stalledForMs())
    }

    private fun piece(bytes: ByteArray, durationMs: Long) {
        session.beginPiece()
        session.write(bytes, 0, bytes.size)
        session.flush()
        session.endPiece(durationMs)
    }

    @Test
    fun `a reader that walks over a gap is told how much the hole swallowed`() {
        piece(byteArrayOf(1, 2), 2_000)
        session.markGap()
        now.set(1_030_000L) // 28 s of feed went missing
        piece(byteArrayOf(3, 4), 2_000)

        val reported = mutableListOf<Long>()
        session.onGapCrossed = { reported += it }
        val got = mutableListOf<Byte>()
        val buf = ByteArray(1)
        session.open(0).use { input ->
            val deadline = System.currentTimeMillis() + 5_000
            while (got.size < 4 && System.currentTimeMillis() < deadline) {
                val n = input.read(buf, 0, 1)
                if (n > 0) got += buf[0] else Thread.sleep(10)
            }
        }
        assertEquals(listOf<Byte>(1, 2, 3, 4), got)
        assertEquals(listOf(28_000L), reported)
    }

    @Test
    fun `a reader that starts after a gap has nothing to report`() {
        piece(byteArrayOf(1, 2), 2_000)
        session.markGap()
        now.set(1_030_000L)
        piece(byteArrayOf(3, 4), 2_000)

        val reported = mutableListOf<Long>()
        session.onGapCrossed = { reported += it }
        val buf = ByteArray(1)
        session.open(null).use { input -> // the live edge: it begins on the far side of the hole
            while (input.read(buf, 0, 1) > 0) break
        }
        assertTrue("a fresh reader on the live edge did not cross anything", reported.isEmpty())
    }

    @Test
    fun `pieces follow each other on the wall clock, re-anchored after a gap`() {
        piece(byteArrayOf(1), 2_000)
        now.addAndGet(500) // a burst: the second piece arrives early, but starts where the first ended
        piece(byteArrayOf(2), 2_000)
        session.markGap()
        now.set(1_060_000L) // a minute later
        piece(byteArrayOf(3), 2_000)

        assertEquals(1_000_000L, session.oldestWallMs())
        assertEquals(0L, session.pieceAt(1_001_999L))
        assertEquals(1L, session.pieceAt(1_002_000L))
        assertEquals(listOf(1_004_000L until 1_060_000L), session.gaps())
        assertEquals(1L, session.pieceAt(1_003_000L))
        assertEquals(0L, session.pieceAt(0L)) // before the oldest: the oldest
    }

    @Test
    fun `a reader gets every piece in order, then waits at the live edge for more`() {
        piece(byteArrayOf(1, 2), 2_000)
        session.beginPiece()
        session.write(byteArrayOf(3), 0, 1)
        session.flush()
        val reader = session.open(0)
        val buf = ByteArray(16)
        val got = mutableListOf<Byte>()
        while (got.size < 3) {
            val n = reader.read(buf, 0, buf.size)
            (0 until n).forEach { got += buf[it] }
        }
        assertEquals(listOf<Byte>(1, 2, 3), got)
        assertEquals(1, session.readerCount)

        // The next bytes arrive while the reader is blocked.
        val writer = thread {
            Thread.sleep(100)
            session.write(byteArrayOf(4), 0, 1)
            session.flush()
        }
        val n = reader.read(buf, 0, buf.size)
        writer.join()
        assertEquals(1, n)
        assertEquals(4.toByte(), buf[0])
        reader.close()
        assertEquals(0, session.readerCount)
    }

    @Test
    fun `after a gap a live reader waits for the next piece instead of replaying the old one`() {
        piece(byteArrayOf(1), 2_000)
        session.markGap()
        now.set(1_060_000L) // the player comes back a minute later
        val reader = session.open(null)
        assertEquals(1_060_000L, session.readingFromWallMs)

        val writer = thread {
            Thread.sleep(100)
            session.beginPiece()
            session.write(byteArrayOf(2), 0, 1)
            session.flush()
        }
        val buf = ByteArray(4)
        val n = reader.read(buf, 0, buf.size)
        writer.join()
        assertEquals(1, n)
        assertEquals(2.toByte(), buf[0])
        reader.close()
    }

    @Test
    fun `a reader of a dropped piece starts at the oldest, and fragmented MP4 gets its init first`() {
        session.setContainer(TimeshiftSession.Container.FMP4, byteArrayOf(9, 9))
        repeat(6) { piece(byteArrayOf(it.toByte()), 60_000) }
        // Window of 2 min over six 1-minute pieces, plenty of space: three go (the newest three stay).
        assertEquals(3, session.trim(windowMs = 120_000, usableBytes = Long.MAX_VALUE))
        val reader = session.open(0)
        val buf = ByteArray(3)
        var read = 0
        while (read < 3) read += reader.read(buf, read, 3 - read)
        assertArrayEquals(byteArrayOf(9, 9, 3), buf)
        reader.close()
    }

    @Test
    fun `a reader never starts on a piece a dropped connection tore`() {
        piece(byteArrayOf(1), 2_000) // piece 0, whole
        session.beginPiece() // piece 1 …
        session.write(byteArrayOf(2, 3), 0, 2)
        session.flush()
        session.endTornPiece() // … cut by the drop: its tail is half a packet
        val reader = session.open(1) // a rewind lands on the torn piece
        val writer = thread {
            Thread.sleep(50)
            piece(byteArrayOf(4), 2_000) // piece 2, after the hole
        }
        val buf = ByteArray(1)
        val n = reader.read(buf, 0, 1)
        writer.join()
        assertEquals(1, n)
        assertEquals("the stream starts after the torn piece", 4.toByte(), buf[0])
        reader.close()
    }

    @Test
    fun `the picture's wall time does not move when the window head moves`() {
        fun add(n: Int) = repeat(n) {
            piece(byteArrayOf(1), 2_000)
            now.addAndGet(2_000)
        }
        add(45)
        // The served document lists the whole ring, so its head is the ring's first piece.
        assertEquals(0L, session.playlistSegments(null, HlsPlaylist.WINDOW).first().index)
        val picture = session.wallAt(null, 10_000)!!
        assertEquals(session.wallStartOf(5)!!, picture)

        // The ring trims two pieces: the head walks forward 4 s, so that same picture now sits 4 s in.
        // Its wall time must not move — a figure anchored to the open instead stood still for a whole
        // session (2026-12-20: 148 metered silences over a picture that never stalled).
        session.trim(windowMs = 86_000L)
        assertEquals(2L, session.playlistSegments(null, HlsPlaylist.WINDOW).first().index)
        assertEquals(picture, session.wallAt(null, 10_000 - 4_000))

        // Past the last listed segment (a player that has not refreshed yet), keep counting from the edge.
        val edge = session.liveEdgeWallMs()!!
        assertEquals(edge + 1_000, session.wallAt(null, 43L * 2_000 + 1_000))
    }

    @Test
    fun `closing ends every reader and deletes the folder`() {
        piece(byteArrayOf(1), 2_000)
        val reader = session.open(1) // not written yet: blocks
        val result = AtomicLong(0)
        val t = thread { result.set(reader.read(ByteArray(4), 0, 4).toLong()) }
        Thread.sleep(100)
        session.close()
        t.join(2_000)
        assertEquals(-1L, result.get())
        assertTrue(!File(dir, "s").exists())
        assertNull(session.pieceAt(Long.MAX_VALUE))
    }
}
