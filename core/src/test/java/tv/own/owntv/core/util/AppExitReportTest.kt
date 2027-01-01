package tv.own.owntv.core.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream

class AppExitReportTest {

    private fun varint(value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var v = value
        while (v and 0x7FL.inv() != 0L) { out.write(((v and 0x7F) or 0x80).toInt()); v = v ushr 7 }
        out.write(v.toInt())
        return out.toByteArray()
    }
    private fun number(field: Int, value: Long) = varint((field shl 3).toLong()) + varint(value)
    private fun bytes(field: Int, value: ByteArray) = varint(((field shl 3) or 2).toLong()) + varint(value.size.toLong()) + value
    private fun text(field: Int, value: String) = bytes(field, value.toByteArray())

    private fun frame(offset: Long, function: String, file: String) =
        bytes(4, number(1, offset) + number(2, -1L) + text(4, function) + text(6, file))
    private fun thread(id: Long, name: String, frames: ByteArray) =
        bytes(16, number(1, id) + bytes(2, number(1, id) + text(2, name) + frames))

    @Test
    fun `a native crash names signal, message and the crashing thread's functions`() {
        val file = number(5, 100) + number(6, 4242) +
            bytes(10, number(1, 6) + text(2, "SIGABRT") + text(4, "SI_TKILL")) +
            text(14, "surface is gone") +
            thread(100, "main", frame(1, "poll", "/system/lib/libc.so")) +
            thread(4242, "mpv/vo", frame(0x1a2b, "vo_destroy", "/data/app/x/lib/arm/libmpv.so"))
        assertEquals(
            "signal: SIGABRT SI_TKILL\nabort: surface is gone\nthread: mpv/vo\n#0 1a2b libmpv.so vo_destroy",
            AppExitReport.nativeCrashOf(file),
        )
    }

    @Test
    fun `a stream address in the abort message is masked`() {
        val file = number(6, 1) + text(14, "cannot open http://host/live/user/secret/1.ts") + thread(1, "main", frame(1, "poll", "libc.so"))
        assertFalse(AppExitReport.nativeCrashOf(file)!!.contains("secret"))
    }

    @Test
    fun `the log section of a crash file never reaches the report`() {
        val file = number(6, 1) + text(18, "http://host/user/secret/1.ts") + thread(1, "main", frame(1, "poll", "libc.so"))
        assertFalse(AppExitReport.nativeCrashOf(file)!!.contains("secret"))
    }

    @Test
    fun `an empty crash file gives nothing`() = assertNull(AppExitReport.nativeCrashOf(ByteArray(0)))

    @Test
    fun `a hang shows the main thread only`() {
        val file = "----- pid 1 -----\n\n\"Signal Catcher\" daemon\n  at a.b(C)\n\n\"main\" prio=5 tid=1 Blocked\n  at x.y(Z)\n\n\"other\" prio=5\n  at q.r(S)"
        assertEquals("\"main\" prio=5 tid=1 Blocked\nat x.y(Z)", AppExitReport.mainThreadOf(file.lineSequence()))
    }

    @Test
    fun `reasons have names`() {
        assertEquals("CRASH_NATIVE", AppExitReport.reasonName(5))
        assertEquals("REASON_99", AppExitReport.reasonName(99))
    }
}
