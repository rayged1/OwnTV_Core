package tv.own.owntv.core.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.DownloadReason
import tv.own.owntv.core.model.SourceType

/** When to add a connection, and what a failed download says. */
class DownloadTransferTest {

    @Test
    fun ramp_addsWhileEachConnectionHelps_thenStops() {
        val ramp = ConnectionRamp()
        assertTrue(ramp.shouldAdd(1, cap = 8, bytesPerSecond = 1_000_000))
        assertTrue(ramp.shouldAdd(2, cap = 8, bytesPerSecond = 1_900_000))
        // A third connection barely helped: the line is full.
        assertFalse(ramp.shouldAdd(3, cap = 8, bytesPerSecond = 1_950_000))
        assertFalse(ramp.shouldAdd(3, cap = 8, bytesPerSecond = 9_000_000))
    }

    @Test
    fun ramp_neverPassesTheAccountsFreeStreams() {
        assertFalse(ConnectionRamp().shouldAdd(1, cap = 1, bytesPerSecond = 1_000_000))
        val ramp = ConnectionRamp()
        ramp.stop()
        assertFalse(ramp.shouldAdd(1, cap = 8, bytesPerSecond = 1_000_000))
    }

    @Test
    fun reasons_mapTheProvidersAnswers() {
        assertEquals(DownloadReason.ACCOUNT_BUSY, DownloadReasons.ofHttp(458))
        assertEquals(DownloadReason.ACCOUNT_BUSY, DownloadReasons.ofHttp(509))
        assertEquals(DownloadReason.REFUSED, DownloadReasons.ofHttp(403))
        assertEquals(DownloadReason.NOT_FOUND, DownloadReasons.ofHttp(404))
        assertEquals(DownloadReason.SERVER_ERROR, DownloadReasons.ofHttp(503))
        assertEquals(DownloadReason.HTTP_ERROR, DownloadReasons.ofHttp(302))
        assertEquals(DownloadReason.NO_SPACE, DownloadReasons.ofError(java.io.IOException("write failed: ENOSPC (No space left on device)")))
        assertEquals(DownloadReason.FILE_TOO_LARGE, DownloadReasons.ofError(java.io.IOException("write failed: EFBIG (File too large)")))
        assertEquals(DownloadReason.CONNECTION_LOST, DownloadReasons.ofError(java.net.SocketTimeoutException("timeout")))
    }

    private fun source(agent: String? = null, referer: String? = null) = SourceEntity(
        name = "p", type = SourceType.M3U, url = "http://example.invalid", userAgent = agent, httpReferer = referer,
    )

    @Test
    fun headers_areTheOnesPlaybackSends() {
        assertEquals(mapOf("User-Agent" to "default"), transferHeaders(null, null, "default"))
        assertEquals(
            mapOf("User-Agent" to "playlist", "Referer" to "http://r/", "Cookie" to "a=1"),
            transferHeaders("Cookie: a=1", source("playlist", "http://r/"), "default"),
        )
        // The item's own values win over the playlist's.
        assertEquals(
            mapOf("User-Agent" to "item", "Referer" to "http://own/"),
            transferHeaders("User-Agent: item\nReferer: http://own/", source("playlist", "http://r/"), "default"),
        )
    }

    @Test
    fun request_carriesTheHeadersFromAnyByteOn() {
        val headers = mapOf("User-Agent" to "item", "Referer" to "http://own/")
        for ((from, to, range) in listOf(Triple(0L, null, "bytes=0-"), Triple(500L, null, "bytes=500-"), Triple(4L, 7L, "bytes=4-7"))) {
            val request = transferRequest("http://example.invalid/film.mkv", headers, from, to)
            assertEquals(range, request.header("Range"))
            assertEquals("item", request.header("User-Agent"))
            assertEquals("http://own/", request.header("Referer"))
        }
    }

    @Test
    fun request_leavesOutAHeaderThatCannotBeSent() {
        val request = transferRequest("http://example.invalid/f", mapOf("X-Name" to "caf\u00e9", "Referer" to "http://r/"), 0, null)
        assertEquals(null, request.header("X-Name"))
        assertEquals("http://r/", request.header("Referer"))
    }
}
