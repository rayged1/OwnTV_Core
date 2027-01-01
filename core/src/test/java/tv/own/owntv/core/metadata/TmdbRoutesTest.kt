package tv.own.owntv.core.metadata

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.network.HttpClient
import java.io.IOException
import java.net.UnknownHostException

class TmdbRoutesTest {

    private var clock = 1_000_000_000_000L
    private var saved: String? = "old1"
    private var file: () -> String = { """{"v":1,"key":"old1"}""" }
    private var fileReads = 0
    private var workerShare = Int.MAX_VALUE
    private val asked = mutableListOf<Pair<String, Map<String, String>>>()

    /** What each host answers; the default is a good answer from everyone. */
    private var answer: (String) -> String = { "ok" }

    private val keys = TmdbAppKey(load = { saved }, save = { saved = it }, fetchFile = { fileReads++; file() }, now = { clock })
    private val routes = TmdbRoutes(
        keys = keys,
        get = { url, headers -> asked += url to headers; answer(url) },
        worker = { TmdbRoutes.Worker("https://worker", mapOf("x-owntv-key" to "secret")) },
        spendWorkerShare = { workerShare-- > 0 },
        now = { clock },
    )

    private suspend fun lookup() = routes.fetch("test") { base, key -> "$base/3/movie/1" + (key?.let { "?api_key=$it" } ?: "") }
    private fun hosts() = asked.map { it.first.substringAfter("https://").substringBefore('/') }
    private fun status(code: Int, retryAfter: Long? = null): Nothing = throw HttpClient.HttpStatusException(code, "HTTP $code", retryAfter)

    @Test
    fun `asks TMDB directly with the saved key and without the Worker's headers`() = runTest {
        assertEquals("ok", lookup())
        assertEquals("https://api.themoviedb.org/3/movie/1?api_key=old1", asked.single().first)
        assertTrue(asked.single().second.isEmpty())
        assertEquals(0, fileReads)
        assertFalse(routes.onWorker.value)
        assertTrue(routes.isDirect())
    }

    @Test
    fun `lookups that start together fetch the key once`() = runTest {
        saved = null
        List(8) { async { lookup() } }.awaitAll().forEach { assertEquals("ok", it) }
        assertEquals(1, fileReads)
        assertEquals("old1", saved)
    }

    @Test
    fun `a rejected key is replaced from the file and the lookup repeated once`() = runTest {
        file = { """{"v":1,"key":"new2"}""" }
        answer = { if ("old1" in it) status(401) else "ok" }
        List(4) { async { lookup() } }.awaitAll().forEach { assertEquals("ok", it) }
        assertEquals(1, fileReads)
        assertEquals("new2", saved)
    }

    @Test
    fun `the same key again means the Worker, and the file is left alone for a while`() = runTest {
        answer = { if ("themoviedb" in it) status(401) else "ok" }
        assertEquals("ok", lookup())
        assertEquals("ok", lookup())
        assertEquals(listOf("api.themoviedb.org", "worker", "worker"), hosts())
        assertEquals(1, fileReads)
        assertTrue(routes.onWorker.value)
        assertFalse(routes.isDirect())

        clock += TmdbAppKey.SAME_KEY_PAUSE_MS
        file = { """{"v":1,"key":"new2"}""" }
        answer = { if ("old1" in it) status(401) else "ok" }
        assertEquals("ok", lookup())
        assertEquals("new2", saved)
        assertFalse(routes.onWorker.value)
    }

    @Test
    fun `no key and no file means the Worker, then direct again once the file is there`() = runTest {
        saved = null
        file = { throw IOException("down") }
        assertEquals("ok", lookup())
        assertEquals("ok", lookup())
        assertEquals(listOf("worker", "worker"), hosts())
        assertEquals("secret", asked.first().second["x-owntv-key"])
        assertEquals(1, fileReads)

        file = { """{"v":1,"key":"old1"}""" }
        clock += TmdbAppKey.RETRY_FILE_MS
        lookup()
        assertEquals("api.themoviedb.org", hosts().last())
    }

    @Test
    fun `an unreachable main address gives way to the second, which is remembered`() = runTest {
        answer = { if ("themoviedb" in it) throw UnknownHostException() else "ok" }
        lookup(); lookup()
        assertEquals(listOf("api.themoviedb.org", "api.tmdb.org", "api.tmdb.org"), hosts())
        assertTrue(routes.isDirect())
        clock += TmdbRoutes.REMEMBER_MS
        lookup()
        assertEquals("api.themoviedb.org", hosts()[3])
    }

    @Test
    fun `both unreachable means the Worker, remembered, and back to direct later`() = runTest {
        answer = { if ("worker" in it) "ok" else throw IOException("refused") }
        lookup(); lookup()
        assertEquals(listOf("api.themoviedb.org", "api.tmdb.org", "worker", "worker"), hosts())
        assertFalse(routes.isDirect())
        clock += TmdbRoutes.REMEMBER_MS
        answer = { "ok" }
        lookup()
        assertEquals("api.themoviedb.org", hosts().last())
        assertFalse(routes.onWorker.value)
    }

    @Test
    fun `a lookup that may not use the Worker spends nothing of its share`() = runTest {
        answer = { if ("themoviedb" in it || "tmdb.org" in it) throw UnknownHostException() else "ok" }
        assertNull(routes.fetch("list", allowWorker = false) { base, key -> "$base/3/movie/popular?api_key=$key" })
        assertEquals(listOf("api.themoviedb.org", "api.tmdb.org"), hosts())
        assertFalse(routes.onWorker.value)
    }

    @Test
    fun `a long wait asked for by TMDB is kept in full`() = runTest {
        answer = { status(429, retryAfter = 120) }
        assertNull(lookup())
        val before = asked.size
        clock += 61_000
        assertNull(lookup())
        assertEquals(before, asked.size)
    }

    @Test
    fun `a remembered second address that fails goes back to the main one before the Worker`() = runTest {
        answer = { if ("themoviedb" in it) throw IOException() else "ok" }
        lookup()
        asked.clear()
        answer = { if ("tmdb.org" in it) throw IOException() else "ok" }
        lookup()
        assertEquals(listOf("api.tmdb.org", "api.themoviedb.org"), hosts())
    }

    @Test
    fun `trouble at TMDB itself never moves to the Worker`() = runTest {
        answer = { status(503) }
        assertNull(lookup())
        answer = { status(404) }
        assertNull(lookup())
        assertEquals(listOf("api.themoviedb.org", "api.themoviedb.org"), hosts())
    }

    @Test
    fun `a network that TMDB refuses tries the next way`() = runTest {
        answer = { if ("worker" in it) "ok" else status(403) }
        assertEquals("ok", lookup())
        assertEquals(listOf("api.themoviedb.org", "api.tmdb.org", "worker"), hosts())
    }

    @Test
    fun `asked to wait it waits, and a long wait is no answer`() = runTest {
        answer = { clock += 0; if (asked.size == 1) status(429, 30) else "ok" }
        assertNull(lookup())
        assertEquals(1, asked.size)
        assertNull(lookup())
        assertEquals(1, asked.size)
        clock += 30_000
        assertEquals("ok", lookup())
        assertTrue(hosts().none { it == "worker" })
    }

    @Test
    fun `the allowance counts on the Worker only`() = runTest {
        workerShare = 1
        repeat(5) { lookup() }
        assertEquals(1, workerShare)
        answer = { if ("worker" in it) "ok" else throw IOException() }
        assertEquals("ok", lookup())
        assertNull(lookup())
    }

    @Test
    fun `a runaway loop is stopped`() = runTest {
        repeat(TmdbRoutes.DIRECT_PER_MINUTE) { lookup() }
        assertNull(lookup())
        assertEquals(TmdbRoutes.DIRECT_PER_MINUTE, asked.size)
        clock += 60_000
        assertEquals("ok", lookup())
    }

    @Test
    fun `the key file is read strictly and the key is masked in logs`() {
        assertEquals("ab12", TmdbAppKey.parse("""{"v":1,"key":" ab12 "}"""))
        assertNull(TmdbAppKey.parse("""{"v":2,"key":"ab12"}"""))
        assertNull(TmdbAppKey.parse("""{"v":1,"key":""}"""))
        assertNull(TmdbAppKey.parse("<html>blocked</html>"))
        assertNull(TmdbAppKey.parse("""{"v":1,"key":"a&b=c"}"""))
        val logged = HttpClient.redactUrl("https://api.themoviedb.org/3/movie/1?language=de&api_key=ab12cd34")
        assertFalse("ab12cd34" in logged)
    }
}
