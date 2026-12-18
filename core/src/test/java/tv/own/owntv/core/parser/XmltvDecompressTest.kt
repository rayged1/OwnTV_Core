package tv.own.owntv.core.parser

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

class XmltvDecompressTest {

    private fun resource(name: String): ByteArray =
        requireNotNull(javaClass.classLoader?.getResourceAsStream("epg/$name")) { "missing epg/$name" }.use { it.readBytes() }

    private fun unpack(bytes: ByteArray): ByteArray = XmltvParser.maybeDecompress(ByteArrayInputStream(bytes)).use { it.readBytes() }

    private val plain by lazy { resource("guide-plain.xml") }

    @Test
    fun `an XZ guide made by the xz tool is unpacked`() {
        assertArrayEquals(plain, unpack(resource("guide.xml.xz")))
    }

    @Test
    fun `a gzip guide is still unpacked`() {
        val gz = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(plain) } }.toByteArray()
        assertArrayEquals(plain, unpack(gz))
    }

    @Test
    fun `a plain guide and inputs shorter than any magic pass through unchanged`() {
        assertArrayEquals(plain, unpack(plain))
        assertArrayEquals(byteArrayOf(0x3C), unpack(byteArrayOf(0x3C)))
        assertEquals(0, unpack(ByteArray(0)).size)
        // The first five bytes of the XZ magic are not XZ.
        val partial = byteArrayOf(0xFD.toByte(), 0x37, 0x7A, 0x58, 0x5A)
        assertArrayEquals(partial, unpack(partial))
    }
}
