package tv.own.owntv.core.download

import java.io.StringReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.kxml2.io.KXmlParser
import org.xmlpull.v1.XmlPullParser

class WebDavListingTest {
    private fun read(body: String): Pair<List<DownloadServer.Listed>, Long?> {
        val parser = KXmlParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(StringReader(body))
        return DownloadServer.readListing(parser)
    }

    @Test
    fun `a folder listing gives each entry its kind, size and date, whatever the namespace prefix`() {
        val (entries, space) = read(
            """<?xml version="1.0"?>
            <D:multistatus xmlns:D="DAV:">
              <D:response><D:href>/dav/Media/</D:href><D:propstat><D:prop>
                <D:resourcetype><D:collection/></D:resourcetype>
                <D:quota-available-bytes>5000</D:quota-available-bytes>
              </D:prop></D:propstat></D:response>
              <D:response><D:href>/dav/Media/Films/</D:href><D:propstat><D:prop>
                <D:resourcetype><D:collection/></D:resourcetype>
                <D:getlastmodified>Sun, 06 Dec 2026 10:00:00 GMT</D:getlastmodified>
              </D:prop></D:propstat></D:response>
              <D:response><D:href>/dav/Media/Holiday%202024.mkv</D:href><D:propstat><D:prop>
                <D:resourcetype/>
                <D:getcontentlength>1234567</D:getcontentlength>
                <D:getlastmodified>Mon, 07 Dec 2026 08:30:00 GMT</D:getlastmodified>
              </D:prop></D:propstat></D:response>
            </D:multistatus>""",
        )
        assertEquals(5000L, space)
        assertEquals(3, entries.size)
        assertEquals(DownloadServer.Listed("/dav/Media/Films/", true, null, 1_796_551_200_000L), entries[1])
        assertEquals(DownloadServer.Listed("/dav/Media/Holiday%202024.mkv", false, 1_234_567L, 1_796_632_200_000L), entries[2])
    }

    @Test
    fun `a missing or unreadable size or date is left out rather than guessed`() {
        val (entries, space) = read(
            """<multistatus xmlns="DAV:"><response><href>/a.mp4</href><propstat><prop>
                <resourcetype/><getcontentlength>-1</getcontentlength><getlastmodified>yesterday</getlastmodified>
            </prop></propstat></response></multistatus>""",
        )
        assertNull(space)
        assertEquals(listOf(DownloadServer.Listed("/a.mp4", false, null, null)), entries)
    }
}
