package tv.own.owntv.player

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.jdtech.mpv.MPVLib
import java.io.File
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLServerSocket
import kotlin.concurrent.thread
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeTlsTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext

    @Test(timeout = 20000) fun shutdownReleasesCoreWaitingForHttpResponse() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val mpv = requireNotNull(MPVLib.create(app))
        val commands = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            java.net.ServerSocket(0, 1, loopback).use { server ->
                server.soTimeout = 5000
                commands.submit {
                    mpv.setOptionString("idle", "yes")
                    mpv.setOptionString("network-timeout", "30")
                    mpv.init()
                    mpv.command(arrayOf("loadfile", "http://127.0.0.1:${server.localPort}/waiting", "replace"))
                }
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    assertTrue(socket.getInputStream().bufferedReader().readLine().startsWith("GET "))
                    // No response from the peer. The player must end before its network timeout.
                    mpv.requestShutdown()
                    commands.submit { mpv.destroy() }.get(6, TimeUnit.SECONDS)
                }
            }
        } finally {
            commands.shutdown()
        }
        val fresh = requireNotNull(MPVLib.create(app))
        fresh.init()
        fresh.destroy()
    }

    @Test fun unknownIssuerRejectedAndTrustedIssuerPlays() {
        val root = HeldCertificate.Builder().certificateAuthority(0).commonName("OwnTV test").build()
        val leaf = HeldCertificate.Builder().signedBy(root).addSubjectAlternativeName("127.0.0.1").build()
        val tls = HandshakeCertificates.Builder().heldCertificate(leaf, root.certificate).build()
        val server = tls.sslContext().serverSocketFactory.createServerSocket(0, 4,
            InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val wav = ByteBuffer.allocate(16044).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(16036).put("WAVEfmt ".toByteArray()).putInt(16)
            putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16)
            put("data".toByteArray()).putInt(16000)
        }.array()
        val worker = thread(isDaemon = true) {
            while (!server.isClosed) runCatching {
                server.accept().use { socket ->
                    socket.soTimeout = 4000
                    val input = socket.getInputStream().bufferedReader()
                    while (!input.readLine().isNullOrEmpty()) Unit
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\nContent-Length: ${wav.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(wav)
                    }
                }
            }
        }
        val roots = MpvCertificates.file(app)
        val trusted = File.createTempFile("test", ".pem", app.cacheDir)
        try {
            trusted.writeText(roots.readText() + "\n" + root.certificatePem())
            val url = "https://127.0.0.1:${server.localPort}/sample.wav"
            assertFalse(loaded(url, roots))
            assertTrue(loaded(url, trusted))
        } finally {
            server.close()
            worker.join(5000)
            trusted.delete()
        }
    }

    private fun loaded(url: String, roots: File): Boolean {
        val mpv = requireNotNull(MPVLib.create(app))
        val done = CountDownLatch(1)
        var loaded = false
        mpv.addObserver(object : MPVLib.EventObserver {
            override fun eventProperty(property: String) {}
            override fun eventProperty(property: String, value: Long) {}
            override fun eventProperty(property: String, value: Double) {}
            override fun eventProperty(property: String, value: Boolean) {}
            override fun eventProperty(property: String, value: String) {}
            override fun event(eventId: Int) {}
            override fun fileEvent(source: Any, eventId: Int, entry: Long, reason: Int, error: Int) {
                if (eventId == MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED) loaded = true
                if (loaded || eventId == MPVLib.MpvEvent.MPV_EVENT_END_FILE) done.countDown()
            }
        })
        try {
            for ((name, value) in mapOf("vo" to "null", "ao" to "null", "idle" to "yes",
                "tls-ca-file" to roots.absolutePath, "tls-verify" to "yes")) {
                assertTrue(name, mpv.setOptionString(name, value) >= 0)
            }
            mpv.init()
            mpv.command(arrayOf("loadfile", url, "replace"))
            assertTrue("native file event", done.await(12, TimeUnit.SECONDS))
            return loaded
        } finally {
            mpv.destroy()
        }
    }
}
