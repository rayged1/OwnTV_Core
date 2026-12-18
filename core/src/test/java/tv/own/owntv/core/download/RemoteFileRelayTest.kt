package tv.own.owntv.core.download

import java.net.Socket
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class RemoteFileRelayTest {
    private val payload = "0123456789".toByteArray()

    private fun get(relay: RemoteFileRelay, range: String? = null, head: Boolean = false, wrong: Boolean = false): String {
        val uri = URI(relay.url)
        return Socket(uri.host, uri.port).use { socket ->
            socket.soTimeout = 3000
            val verb = if (head) "HEAD" else "GET"
            val path = if (wrong) "/wrong" else uri.path
            val header = range?.let { "Range: bytes=$it\r\n" }.orEmpty()
            socket.getOutputStream().write("$verb $path HTTP/1.1\r\n$header\r\n".toByteArray())
            socket.getInputStream().bufferedReader().readText()
        }
    }

    @Test fun boundedRequestsAndTeardown() {
        val reads = AtomicInteger()
        val relay = RemoteFileRelay { request ->
            request.respond(payload.size.toLong()) { buffer, start, count ->
                reads.incrementAndGet()
                payload.copyInto(buffer, 0, start.toInt(), start.toInt() + count)
                count
            }
        }
        relay.use {
            assertTrue(get(it, wrong = true).startsWith("HTTP/1.1 404"))
            val head = get(it, head = true)
            assertTrue(head.contains("Content-Length: 10"))
            assertTrue(head.endsWith("\r\n\r\n"))
            for (bad in listOf("10-", "9-1", "-0", "0-1,4-5", "x-y", "9223372036854775808-")) {
                val response = get(it, bad)
                assertTrue(response.startsWith("HTTP/1.1 416"))
                assertTrue(response.contains("Content-Range: bytes */10"))
            }
            assertEquals(0, reads.get())
            val full = get(it)
            assertTrue(full.startsWith("HTTP/1.1 200"))
            assertTrue(full.contains("Accept-Ranges: bytes"))
            assertTrue(full.endsWith("0123456789"))
            val part = get(it, "2-4")
            assertTrue(part.startsWith("HTTP/1.1 206"))
            assertTrue(part.contains("Content-Range: bytes 2-4/10"))
            assertTrue(part.contains("Content-Length: 3"))
            assertTrue(part.endsWith("234"))
            assertTrue(get(it, "7-").endsWith("789"))
            assertTrue(get(it, "-4").endsWith("6789"))
        }
        // A closed relay no longer serves its file. Its port is free again, and on a busy machine another
        // listener can be given it at once; that one answers its own address, never this file.
        val readsBeforeClose = reads.get()
        val after = runCatching { get(relay) }.getOrNull()
        assertFalse(after.orEmpty().startsWith("HTTP/1.1 200"))
        assertEquals(readsBeforeClose, reads.get())
    }

    @Test fun unavailableFileReportsOnceUntilRecovery() {
        val notices = AtomicInteger()
        val unavailable = java.util.concurrent.atomic.AtomicBoolean(true)
        RemoteFileRelay(onUnavailable = { notices.incrementAndGet() }) { request ->
            if (unavailable.get()) throw java.io.IOException()
            request.respond(0) { _, _, _ -> error("empty") }
        }.use { relay ->
            assertTrue(get(relay, wrong = true).startsWith("HTTP/1.1 404"))
            assertEquals(0, notices.get())
            repeat(2) { assertTrue(get(relay).startsWith("HTTP/1.1 503")) }
            assertEquals(1, notices.get())
            unavailable.set(false)
            assertTrue(get(relay).startsWith("HTTP/1.1 200"))
            unavailable.set(true)
            assertTrue(get(relay).startsWith("HTTP/1.1 503"))
            assertEquals(2, notices.get())
        }
    }

    @Test fun aFileGoneFromTheServerAnswers404AndIsNotAnOutage() {
        val gone = AtomicInteger()
        val notices = AtomicInteger()
        RemoteFileRelay(onUnavailable = { notices.incrementAndGet() }, onGone = { gone.incrementAndGet() }) {
            throw RemoteFileRelay.Gone()
        }.use { relay ->
            assertTrue(get(relay).startsWith("HTTP/1.1 404"))
            assertEquals(1, gone.get())
            assertEquals(0, notices.get())
        }
    }

    @Test fun emptyFileAndLargeOffsets() {
        assertNull(RemoteFileRelay.bounds("bytes=0-", 0))
        assertEquals(5_000_000_000L..5_000_000_099L, RemoteFileRelay.bounds("bytes=-100", 5_000_000_100L))
    }

    @Test fun smbRootValidation() {
        val root = SmbAddress.parse("smb3://nas/Media/Series")
        assertTrue(root.encrypted)
        assertEquals("Series\\Track 1.mp3", root.path(listOf("Track 1.mp3")))
        for (invalid in listOf("smb://nas", "smb://u:p@nas/share", "smb://nas/share/../x", "smb://nas/share/%2F", "smb://nas/share/dir%5Cfile")) {
            assertTrue(runCatching { SmbAddress.parse(invalid) }.isFailure)
        }
    }

    @Test fun savedWebDavJobStillDecodes() {
        val old = ServerDownloadTarget("id", listOf("Shows"), "a.mp4", "Series")
        assertEquals(old, ServerDownloadTarget.read(old.store()))
    }
}
