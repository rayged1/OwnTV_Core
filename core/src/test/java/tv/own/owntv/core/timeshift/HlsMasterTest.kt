package tv.own.owntv.core.timeshift

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Which HLS variant, and which separate sound, a rewind buffer and a recording save. */
class HlsMasterTest {

    private val master = """
        #EXTM3U
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",URI="audio/en.m3u8"
        #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
        low.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.64001f,mp4a.40.2"
        mid.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080
        high.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=9000000,RESOLUTION=1920x1080,AUDIO="aud"
        separate.m3u8
    """.trimIndent()

    @Test
    fun `the best variant with its own sound, within the quality limit`() {
        assertEquals("high.m3u8", HlsMaster.chooseForRewind(master, maxHeight = null)?.variant?.uri)
        assertEquals("mid.m3u8", HlsMaster.chooseForRewind(master, maxHeight = 720)?.variant?.uri)
        // Nothing within the limit: the smallest.
        assertEquals("low.m3u8", HlsMaster.chooseForRewind(master, maxHeight = 240)?.variant?.uri)
    }

    /** Every quality points at the same five sounds, each a playlist of its own. */
    private val separate = """
        #EXTM3U
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="Deutsch",LANGUAGE="de",DEFAULT=NO,URI="de.m3u8"
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="English",LANGUAGE="en-GB",DEFAULT=YES,URI="en.m3u8"
        #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="s",NAME="x",URI="s.m3u8"
        #EXT-X-STREAM-INF:BANDWIDTH=1000000,RESOLUTION=640x360,AUDIO="a"
        low.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,AUDIO="a"
        high.m3u8
    """.trimIndent()

    private fun recorded(text: String, language: String? = null, previous: HlsMaster.Choice? = null) =
        HlsMaster.chooseForRecording(text, language, previous)

    @Test
    fun `a rewind buffer takes a single separate sound, and refuses where that would hide a choice`() {
        assertNull(HlsMaster.chooseForRewind(separate, null))
        val single = separate.lines().filterNot { "Deutsch" in it }.joinToString("\n")
        val choice = HlsMaster.chooseForRewind(single, 720)
        assertEquals("low.m3u8", choice?.variant?.uri)
        assertEquals("en.m3u8", choice?.sound?.uri)
    }

    @Test
    fun `a recording takes the preferred language, then the default, then the first sound`() {
        assertEquals("high.m3u8", recorded(separate)?.variant?.uri)
        assertEquals("de.m3u8", recorded(separate, "deu")?.sound?.uri)
        assertEquals("en.m3u8", recorded(separate, "eng")?.sound?.uri)
        assertEquals("en.m3u8", recorded(separate, "fra")?.sound?.uri)
        assertEquals("en.m3u8", recorded(separate, "")?.sound?.uri)
        assertEquals("de.m3u8", recorded(separate.replace("DEFAULT=YES", "DEFAULT=NO"))?.sound?.uri)
    }

    @Test
    fun `a sound is found under either of its language's two three-letter codes`() {
        for ((listed, wanted) in listOf("ger" to "deu", "GER" to "deu", "deu" to "ger", "fre" to "fra")) {
            val other = separate.replace("LANGUAGE=\"de\"", "LANGUAGE=\"$listed\"")
            assertNotEquals("the master lists it", separate, other)
            assertEquals(listed, "de.m3u8", recorded(other, wanted)?.sound?.uri)
        }
    }

    @Test
    fun `built-in sound wins unless it costs quality`() {
        assertEquals("separate.m3u8", recorded(master.replace("6000000,RESOLUTION=1920x1080", "6000000,RESOLUTION=1280x720"))?.variant?.uri)
        val own = recorded(master)
        assertEquals("high.m3u8", own?.variant?.uri)
        assertNull(own?.sound)
        // A sound-only quality is no replacement for the picture.
        val radio = "$separate\n#EXT-X-STREAM-INF:BANDWIDTH=64000,CODECS=\"mp4a.40.2\"\nradio.m3u8"
        assertEquals("high.m3u8", recorded(radio)?.variant?.uri)
    }

    @Test
    fun `a sound without an address is inside the variant`() {
        val inside = separate.replace(",URI=\"en.m3u8\"", "")
        assertEquals("high.m3u8", recorded(inside)?.variant?.uri)
        assertNull(recorded(inside)?.sound)
    }

    @Test
    fun `a recording keeps its quality and sound while the master lists them`() {
        val before = recorded(separate, "deu")
        val signedAgain = separate.replace(".m3u8", ".m3u8?token=2")
            .plus("\n#EXT-X-STREAM-INF:BANDWIDTH=9000000,RESOLUTION=3840x2160,AUDIO=\"a\"\nuhd.m3u8")
        val after = recorded(signedAgain, "eng", before)
        assertEquals("high.m3u8?token=2", after?.variant?.uri)
        assertEquals("de.m3u8?token=2", after?.sound?.uri)
        val gone = separate.replace("BANDWIDTH=5000000", "BANDWIDTH=4000000")
        assertEquals("high.m3u8", recorded(gone, "eng", before)?.variant?.uri)
    }

    @Test
    fun `without bandwidths the first listed is taken`() {
        val bare = "#EXTM3U\n#EXT-X-STREAM-INF:PROGRAM-ID=1\nlow.m3u8\n#EXT-X-STREAM-INF:PROGRAM-ID=1\nhigh.m3u8"
        assertEquals("low.m3u8", recorded(bare)?.variant?.uri)
    }

    @Test
    fun `quoted attributes may hold commas`() {
        assertEquals("init.mp4?x=1,2", HlsMaster.attribute("BYTERANGE=1,URI=\"init.mp4?x=1,2\"", "URI"))
    }
}
