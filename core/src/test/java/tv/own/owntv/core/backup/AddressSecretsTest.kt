package tv.own.owntv.core.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.SourceType

/** What a backup without a password may still say about an address, and how the rest comes back. */
class AddressSecretsTest {

    private fun xtream(url: String = "http://panel.example:8080", user: String? = "bob", pass: String? = "s3cr3t+&") =
        SourceEntity(id = 1, name = "P", type = SourceType.XTREAM, url = url, username = user, password = pass)

    @Test
    fun `a login leaves the query, the path and the front of the host`() {
        mapOf(
            "http://h:80/get.php?username=bob&password=pw&type=m3u_plus&output=ts" to "http://h:80/get.php?username=***&password=***&type=m3u_plus&output=ts",
            "http://h/xmltv.php?username=bob&password=pw" to "http://h/xmltv.php?username=***&password=***",
            "http://h/live/bob/pw/12.ts" to "http://h/live/***/***/12.ts",
            "http://h/bob/pw/12" to "http://h/***/***/12",
            "http://h/playlist/bob/pw/m3u_plus" to "http://h/playlist/***/***/m3u_plus",
            "http://h/m3u/bob/pw" to "http://h/m3u/***/***",
            "https://bob:pw@h/list.m3u" to "https://***:***@h/list.m3u",
            "https://h/list.m3u?token=abcdefgh" to "https://h/list.m3u?token=***",
            "https://h/u/9f8e7d6c5b4a/tv.m3u8" to "https://h/u/***/tv.m3u8",
            "https://h/AbC12xYz.m3u" to "https://h/***.m3u",
            "https://h/list.m3u#bob" to "https://h/list.m3u#***",
            "http://h/a.xml?u=bob&p=pw,http://h/b.xml?u=bob&p=pw" to "http://h/a.xml?u=***&p=***,http://h/b.xml?u=***&p=***",
        ).forEach { (full, expected) ->
            assertEquals(expected, AddressSecrets.mask(full))
            assertEquals("a second pass changes nothing", expected, AddressSecrets.mask(expected))
        }
    }

    @Test
    fun `an address without an account stays whole`() {
        listOf(
            "https://iptv-org.github.io/iptv/index.m3u",
            "https://iptv-org.github.io/iptv/countries/us.m3u",
            "https://raw.githubusercontent.com/Free-TV/IPTV/master/playlist.m3u8",
            "http://epg.example/guide.xml.gz?country=de",
            "http://panel.example:8080",
            "/storage/emulated/0/Download/a81f0c2e9b.m3u",
            "content://com.android.providers/document/9f8e7d6c5b4a",
            "https://dns.google/dns-query",
        ).forEach { assertEquals(it, AddressSecrets.mask(it)) }
    }

    @Test
    fun `an account value is removed wherever it is repeated`() {
        val known = AddressSecrets.knownIn(listOf(xtream(user = "bobby", pass = "hunter"), xtream(url = "http://h/get.php?username=carl&password=secret", user = null, pass = null)))
        assertEquals("http://g/guides/***/***.xml", AddressSecrets.mask("http://g/guides/bobby/hunter.xml", known))
        assertEquals("http://g/***.xml", AddressSecrets.mask("http://g/secret.xml", known))
    }

    @Test
    fun `the login of the playlist on the same server completes the address`() {
        val source = xtream()
        listOf(
            "http://panel.example:8080/xmltv.php?username=bob&password=s3cr3t%2B%26",
            "http://panel.example/live/bob/s3cr3t%2B%26/12.ts",
            "http://bob:s3cr3t%2B%26@panel.example/guide.xml",
        ).forEach { assertEquals(it, AddressSecrets.fill(AddressSecrets.mask(it), source)) }
    }

    @Test
    fun `an address that cannot be completed stays as it is`() {
        val masked = "http://panel.example/xmltv.php?username=***&password=***"
        assertNull("no password yet", AddressSecrets.fill(masked, xtream(pass = null)))
        assertNull("another server", AddressSecrets.fill(masked, xtream(url = "http://other.example")))
        assertNull("not a login", AddressSecrets.fill("http://panel.example/x.xml?token=***", xtream()))
        assertNull("two accounts on one server", AddressSecrets.fillFrom(masked, listOf(xtream(), xtream(user = "eve"))))
        assertEquals("http://panel.example/xmltv.php?username=bob&password=s3cr3t%2B%26", AddressSecrets.fillFrom(masked, listOf(xtream(), xtream(url = "http://other.example"))))
    }

    @Test
    fun `an M3U address knows its own login once it is entered again`() {
        val source = SourceEntity(id = 2, name = "M", type = SourceType.M3U, url = "http://h/get.php?username=bob&password=pw&type=m3u")
        assertEquals("http://h/xmltv.php?username=bob&password=pw", AddressSecrets.fill("http://h/xmltv.php?username=***&password=***", source))
        assertNull(AddressSecrets.loginIn("http://h/get.php?username=***&password=***"))
        assertTrue(AddressSecrets.isMasked("http://h/***.m3u"))
        assertFalse(AddressSecrets.isMasked(null))
    }
}
