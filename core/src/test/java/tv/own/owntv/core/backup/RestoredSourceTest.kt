package tv.own.owntv.core.backup

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.epg.EpgSource
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.repository.SourceEditor

/** Which playlist of this device a restored one is, and where it lands in the list. */
class RestoredSourceTest {

    private fun m3u(id: Long, name: String, url: String, createdAt: Long = id) =
        SourceEntity(id = id, name = name, type = SourceType.M3U, url = url, createdAt = createdAt)

    private val anna = m3u(1, "Anna", "http://h/get.php?username=anna&password=one")
    private val ben = m3u(2, "Ben", "http://h/get.php?username=benn&password=two")
    private val masked = "http://h/get.php?username=***&password=***"

    @Test
    fun `two accounts of one provider are told apart by age, then by name`() {
        assertEquals(ben, matchSourceForRestore(listOf(anna, ben), m3u(9, "Renamed", masked, createdAt = 2)))
        assertEquals(anna, matchSourceForRestore(listOf(anna, ben), m3u(9, "anna", masked, createdAt = 77)))
        assertNull(matchSourceForRestore(listOf(anna, ben), m3u(9, "Other", masked, createdAt = 77)))
        assertEquals(anna, matchSourceForRestore(listOf(anna), m3u(9, "Other", masked, createdAt = 77)))
        assertNull(matchSourceForRestore(listOf(anna), m3u(9, "Anna", "http://elsewhere/get.php?username=***&password=***")))
    }

    @Test
    fun `a whole address finds the playlist restored without its login`() {
        val restored = m3u(5, "Anna", masked, createdAt = 1)
        assertEquals(restored, matchSourceForRestore(listOf(ben, restored), anna.copy(id = 9)))
        assertNull("a whole address of another account is another playlist", matchSourceForRestore(listOf(ben), anna))
    }

    private fun placed(vararg p: Triple<Long, Int?, Long>) = p.map { (id, order, at) -> PlacedSource(id, order, at) }
    private val device = listOf(m3u(1, "a", "a"), m3u(2, "b", "b"), m3u(3, "c", "c"))

    @Test
    fun `a restore brings the order of the file and leaves the others where they are`() {
        val file = placed(Triple(3, 0, 30), Triple(7, 1, 5), Triple(1, 2, 10))
        assertEquals(listOf(3L, 2L, 1L, 7L), restoredSourceOrder(device, file, keepDeviceOrder = false))
        assertEquals("a sync only adds", listOf(1L, 2L, 3L, 7L), restoredSourceOrder(device, file, keepDeviceOrder = true))
    }

    @Test
    fun `a file without an order goes by age unless the list was ordered here`() {
        val file = placed(Triple(7, null, 2), Triple(1, null, 1))
        assertEquals(listOf(1L, 2L, 7L, 3L), restoredSourceOrder(device, file, keepDeviceOrder = false))
        assertEquals(listOf(3L, 1L, 2L, 7L), restoredSourceOrder(listOf(device[2], device[0], device[1]), file, keepDeviceOrder = false))
    }

    @Test
    fun `a guide gets its login from the playlist, never from another server's`() {
        val feed = EpgSource(id = -1, name = "G", url = "http://h/xmltv.php?username=***&password=***")
        val whole = "http://h/xmltv.php?username=anna&password=one"
        assertEquals(whole, completedFeeds(listOf(feed), emptyList(), listOf(anna)).single().url)
        assertEquals(feed.url, completedFeeds(listOf(feed), emptyList(), listOf(anna.copy(url = "http://x/get.php?username=anna&password=one"))).single().url)
        assertEquals(whole, completedFeeds(listOf(feed), listOf(feed.copy(url = whole)), emptyList()).single().url)
        assertEquals(whole, repairedFeeds(listOf(feed), listOf(feed.copy(url = whole)), emptyList()).single().url)
        assertEquals(whole, SourceEditor.withWholeGuideAddress(anna.copy(epgUrl = feed.url)).epgUrl)
    }

    @Test
    fun `a channel's own guide shift stays within what its dialog offers`() {
        val out = JSONObject(remapCustomizationValue("""{"epgShift":{"7:a":"99999","7:b":"-60"}}""", mapOf(7L to 9L)))
        assertEquals("840", out.getJSONObject("epgShift").getString("9:a"))
        assertEquals("-60", out.getJSONObject("epgShift").getString("9:b"))
    }
}
