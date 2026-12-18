package tv.own.owntv.core.timeshift

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.PMT_PID
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.VIDEO_PID
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.packet
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.patPayload
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.pmtPayload
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** HLS under `METHOD=AES-128` is saved as clear MPEG-TS, never as ciphertext no engine can open. */
class TimeshiftDownloaderAesTest {

    private val dir: File = Files.createTempDirectory("timeshift-aes").toFile()
    private val session = TimeshiftSession("tok", "ch", File(dir, "s"))
    private val key = ByteArray(16) { (it * 7 + 3).toByte() }

    @After
    fun cleanUp() {
        session.close()
        runCatching { dir.deleteRecursively() }
    }

    private val playlist = """
        #EXTM3U
        #EXT-X-VERSION:3
        #EXT-X-TARGETDURATION:2
        #EXT-X-MEDIA-SEQUENCE:5
        #EXT-X-KEY:METHOD=AES-128,URI="key.bin"
        #EXTINF:2.0,
        seg5.ts
        #EXTINF:2.0,
        seg6.ts
        #EXT-X-ENDLIST
    """.trimIndent()

    /** Two seconds of TS with a keyframe in front, starting at [startMs] of PCR. */
    private fun clearSegment(startMs: Long): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(packet(pid = 0, pusi = true, payload = patPayload()))
        out.write(packet(pid = PMT_PID, pusi = true, payload = pmtPayload()))
        for (i in 0 until 4) out.write(packet(pid = VIDEO_PID, pusi = true, rai = i == 0, pcrMs = startMs + i * 500L))
        return out.toByteArray()
    }

    /** No IV on the key line: the IV is the media sequence number, as the spec says. */
    private fun encrypt(clear: ByteArray, sequence: Long): ByteArray {
        val iv = ByteBuffer.allocate(16).putLong(0L).putLong(sequence).array()
        return Cipher.getInstance("AES/CBC/PKCS5Padding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            doFinal(clear)
        }
    }

    private fun client(servedKey: ByteArray) = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
        val path = chain.request().url.encodedPath
        val body = when {
            path.endsWith("live.m3u8") -> playlist.toByteArray()
            path.endsWith("key.bin") -> servedKey
            path.endsWith("seg5.ts") -> encrypt(clearSegment(0), 5)
            path.endsWith("seg6.ts") -> encrypt(clearSegment(2_000), 6)
            else -> return@Interceptor Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(404).message("Not Found").body(ByteArray(0).toResponseBody()).build()
        }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
            .code(200).message("OK").body(body.toResponseBody()).build()
    }).build()

    private fun download(servedKey: ByteArray): TimeshiftDownloader.Result? {
        val downloader = TimeshiftDownloader(
            client(servedKey),
            session,
            TimeshiftDownloader.Target(url = { "http://provider.test/live.m3u8" }, userAgent = "test", headers = emptyMap(), maxVideoHeight = null),
            windowMs = { 600_000L },
        )
        // A saved copy reconnects after the playlist ends, so a working one runs until stopped.
        return runBlocking { withTimeoutOrNull(3_000) { downloader.run() } }
    }

    @Test
    fun `an AES-128 channel is saved decrypted`() {
        val result = download(key)
        assertTrue("still saving, not refused: $result", result == null)
        assertFalse(session.isEmpty)
        val saved = File(dir, "s").walk().filter { it.isFile && it.length() > 0 }.toList()
        assertTrue(saved.isNotEmpty())
        assertTrue("saved pieces are MPEG-TS", saved.all { it.readBytes()[0] == 0x47.toByte() })
    }

    @Test
    fun `a key address that answers with an endless body is refused without reading it`() {
        // No Content-Length, and no end: read whole, this never returns.
        val endless = object : okhttp3.ResponseBody() {
            override fun contentType(): okhttp3.MediaType? = null
            override fun contentLength(): Long = -1
            override fun source(): okio.BufferedSource = object : okio.Source {
                override fun read(sink: okio.Buffer, byteCount: Long): Long {
                    val n = minOf(byteCount, 8_192L)
                    sink.write(ByteArray(n.toInt()))
                    return n
                }
                override fun timeout() = okio.Timeout.NONE
                override fun close() {}
            }.buffer()
        }
        val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val path = chain.request().url.encodedPath
            val body = when {
                path.endsWith("live.m3u8") -> playlist.toByteArray().toResponseBody()
                path.endsWith("key.bin") -> endless
                else -> encrypt(clearSegment(0), 5).toResponseBody()
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body).build()
        }).build()
        val downloader = TimeshiftDownloader(
            client,
            session,
            TimeshiftDownloader.Target(url = { "http://provider.test/live.m3u8" }, userAgent = "test", headers = emptyMap(), maxVideoHeight = null),
            windowMs = { 600_000L },
        )
        val result = runBlocking { withTimeoutOrNull(3_000) { downloader.run() } }
        assertTrue("refused: $result", result is TimeshiftDownloader.Result.Refused)
    }

    @Test
    fun `a key that is not a key leaves the channel to play directly`() {
        val result = download("<html>denied</html>".toByteArray())
        assertTrue("refused: $result", result is TimeshiftDownloader.Result.Refused)
        assertTrue(session.isEmpty)
    }
}
