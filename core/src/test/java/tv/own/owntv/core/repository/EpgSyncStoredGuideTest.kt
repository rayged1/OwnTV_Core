package tv.own.owntv.core.repository

import android.content.Context
import androidx.room.execSQL
import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.customize.CategoryLockView
import tv.own.owntv.core.customize.CategoryUnlockSession
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.database.BulkInsertHelper
import tv.own.owntv.core.database.OwnTVDatabase
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpgChannelEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.epg.EpgMigration
import tv.own.owntv.core.epg.EpgSourceStore
import tv.own.owntv.core.epg.refreshEpgSource
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.parser.XtreamClient
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.stalker.StalkerAuthManager
import tv.own.owntv.core.stalker.StalkerClient
import tv.own.owntv.core.stalker.StalkerEpgLoader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread

/** What a guide sync does to the guide already stored, against a server on this machine. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EpgSyncStoredGuideTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
    private val requests = AtomicInteger()

    /** The answer to every request; [missingBytes] are promised in the header and never sent. */
    @Volatile private var body = ByteArray(0)
    @Volatile private var missingBytes = 0

    private lateinit var db: OwnTVDatabase
    private lateinit var repository: EpgRepository
    private val url = "http://127.0.0.1:${server.localPort}/guide.xml"
    private val cache = File(context.cacheDir, "epg_$STORE$EPG_CACHE_SUFFIX")

    private val hour = 3_600_000L
    private val now = System.currentTimeMillis() / 1000 * 1000

    @Before
    fun setUp() {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                runCatching {
                    socket.use {
                        val reader = it.getInputStream().bufferedReader()
                        while (reader.readLine()?.isNotEmpty() == true) Unit
                        requests.incrementAndGet()
                        val length = if (missingBytes > 0) "Content-Length: ${body.size + missingBytes}\r\n" else ""
                        it.getOutputStream().apply {
                            write("HTTP/1.1 200 OK\r\n${length}Connection: close\r\n\r\n".toByteArray())
                            write(body)
                            flush()
                        }
                    }
                }
            }
        }
        db = jvmTestDatabase()
        val settings = SettingsRepository(context, LocaleStore(context.getSharedPreferences("locale", Context.MODE_PRIVATE), null))
        val okHttp = OkHttpClient()
        val http = HttpClient(okHttp)
        val stalker = StalkerClient(okHttp)
        repository = EpgRepository(
            epgDao = db.epgDao(),
            http = http,
            xtream = XtreamClient(http),
            channelDao = db.channelDao(),
            customize = CustomizationStore(context, CategoryLockView(settings, CategoryUnlockSession(), db.categoryDao(), db.profileDao())),
            settings = settings,
            context = context,
            db = db,
            bulkInsertHelper = BulkInsertHelper(db),
            sourceDao = db.sourceDao(),
            stalkerEpg = StalkerEpgLoader(StalkerAuthManager(stalker), stalker),
        )
        runBlocking {
            db.sourceDao().insert(SourceEntity(id = 1, name = "Playlist", type = SourceType.M3U, url = "http://example.invalid", epgUrl = url))
            db.channelDao().insertAll(listOf(channel("replay", catchup = true), channel("plain", catchup = false)))
            db.epgDao().upsertChannels(listOf("replay", "plain").map { EpgChannelEntity(sourceId = STORE, epgChannelId = it) })
            db.epgDao().upsertProgrammes(
                listOf("replay", "plain").flatMap {
                    listOf(
                        stored(it, -50, -49, "two days ago"),
                        stored(it, -3, -2, "a while ago"),
                        stored(it, -1, 1, "on now"),
                        stored(it, 1, 2, "next"),
                    )
                },
            )
        }
        cache.writeText("the good copy")
    }

    @After
    fun tearDown() {
        server.close()
        db.close()
        cache.delete()
    }

    @Test
    fun `an address restored without its login is not asked for and removes nothing`() = runBlocking {
        val before = db.epgDao().countForSources(listOf(STORE))
        val failure = runCatching { repository.refreshUrl(STORE, "$url?username=***&password=***", null) }.exceptionOrNull()
        assertEquals(tv.own.owntv.core.backup.AddressSecrets.INCOMPLETE, failure?.message)
        assertEquals(0, requests.get())
        assertEquals(before, db.epgDao().countForSources(listOf(STORE)))
    }

    @Test
    fun `an error page answered with 200 is a failure and touches nothing`() = nothingChangesOn(
        "<html><head><title>Oops</title></head><body><p>Too many connections</body></html>",
        "{\"error\":\"too many connections\"}",
        "Too many connections",
        "",
    ) { it is EpgRepository.NotAGuideException }

    @Test
    fun `an empty guide is a failure and touches nothing`() = nothingChangesOn(
        "<?xml version=\"1.0\"?><tv></tv>",
        "<tv generator-info-name=\"x\"/>",
        "<tv><channel id=\"replay\"><display-name>Replay</display-name></channel></tv>",
    ) { it is EpgRepository.NoProgrammesInWindowException }

    @Test
    fun `programmes without channel entries are stored and the rest stays`() {
        body = feed(programme("plain", 1, 2, "replaced"), programme("plain", 2, 3, "new"), channels = emptyList()).toByteArray()
        refresh()
        assertEquals(listOf("a while ago", "on now", "replaced", "new"), titles("plain"))
        assertEquals(listOf("two days ago", "a while ago", "on now", "next"), titles("replay"))
        assertEquals(2, runBlocking { db.epgDao().epgChannelIdsForSource(STORE) }.size)
    }

    @Test
    fun `programmes without channel entries that no channel uses are a failure`() = nothingChangesOn(
        feed(programme("stranger", 0, 1, "x"), channels = emptyList()),
        cacheReplaced = true,
    ) { it is EpgRepository.GuideMatchesNoChannelException }

    @Test
    fun `a feed ending without its closing tag keeps everything and is not cached`() {
        val whole = feed(programme("plain", 1, 2, "changed"), programme("plain", 2, 3, "cut title"))
        body = whole.substringBefore("title</title>").toByteArray()
        val e = failure() as EpgRepository.IncompleteGuideException
        assertTrue(e.unclosed)
        assertEquals(1, e.programmes)
        assertEquals(listOf("a while ago", "on now", "changed"), titles("plain"))
        assertEquals(listOf("two days ago", "a while ago", "on now", "next"), titles("replay"))
        assertEquals("the good copy", cache.readText())
    }

    @Test
    fun `a dropped connection and a cut gzip keep everything and are not cached`() {
        // Long enough that part of it is read before the cut: a guide of a few lines arrives in one piece.
        val filler = (0 until 5000).map { programme("stranger", it % 40, it % 40 + 1, "filler ${it * 7919L}") }
        val whole = feed(programme("plain", 1, 2, "changed"), *filler.toTypedArray(), programme("plain", 2, 3, "new"))
        val zipped = ByteArrayOutputStream().also { GZIPOutputStream(it).use { gz -> gz.write(whole.toByteArray()) } }.toByteArray()
        for ((sent, missing) in listOf(whole.substringBefore("</tv>").toByteArray() to 500, zipped.copyOf(zipped.size - 12) to 0)) {
            body = sent
            missingBytes = missing
            val e = failure() as EpgRepository.IncompleteGuideException
            assertFalse(e.unclosed)
            assertEquals(listOf("two days ago", "a while ago", "on now", "next"), titles("replay"))
            assertEquals(listOf("a while ago", "on now", "changed"), titles("plain").take(3))
            assertEquals("the good copy", cache.readText())
        }
    }

    @Test
    fun `one unclosed tag inside a whole feed does not make it incomplete`() {
        body = feed(programme("plain", 1, 2, "changed"), programme("plain", 2, 3, "new").replace("</title>", "")).toByteArray()
        refresh()
        assertTrue("changed" in titles("plain"))
    }

    @Test
    fun `the past a feed no longer lists stays for a channel that can replay it`() {
        body = feed(*listOf("replay", "plain").flatMap { listOf(programme(it, -1, 1, "on now"), programme(it, 2, 3, "later")) }.toTypedArray()).toByteArray()
        refresh()
        // "next" was inside what the feed lists and is gone from it, so it was cancelled.
        assertEquals(listOf("two days ago", "a while ago", "on now", "later"), titles("replay"))
        assertEquals(listOf("a while ago", "on now", "later"), titles("plain"))
        assertTrue(cache.readText().contains("later"))
    }

    @Test
    fun `a channel gone from the feed keeps its past and loses its plans`() {
        body = feed(programme("plain", 0, 1, "x"), channels = listOf("plain")).toByteArray()
        refresh()
        assertEquals(listOf("two days ago", "a while ago"), titles("replay"))
        assertEquals(listOf("plain"), runBlocking { db.epgDao().epgChannelIdsForSource(STORE) })
    }

    @Test
    fun `retention goes by time range over months and gaps`() {
        runBlocking {
            db.epgDao().upsertProgrammes(
                listOf(-24 * 90, -24 * 30, -24 * 8, -30, -29, -28, -7, 24 * 60).flatMap { h ->
                    listOf(stored("replay", h, h + 1, "$h"), stored("plain", h, h + 1, "$h"))
                },
            )
        }
        body = feed(programme("plain", 1, 2, "next"), programme("replay", 1, 2, "next")).toByteArray()
        refresh()
        assertEquals(listOf("two days ago", "-30", "-29", "-28", "-7", "a while ago", "on now", "next"), titles("replay"))
        assertEquals(listOf("a while ago", "on now", "next"), titles("plain"))
    }

    @Test
    fun `a count on screen follows what is removed`() = runBlocking {
        val counts = MutableStateFlow(0)
        val job = launch(Dispatchers.IO) { db.epgDao().countForSource(STORE).collect { counts.value = it } }
        withTimeout(10_000) { counts.first { it == 8 } }
        cache.writeText(feed(programme("replay", -1, 1, "on now")))
        repository.fillFromCache(setOf("replay"))
        withTimeout(10_000) { counts.first { it == 7 } }
        job.cancel()
    }

    @Test
    fun `topping up from the saved feed keeps the past it does not cover`() {
        cache.writeText(feed(programme("replay", -1, 1, "on now, renamed"), programme("replay", 2, 3, "later")))
        assertEquals(setOf("replay"), runBlocking { repository.fillFromCache(setOf("replay", "plain")) })
        assertEquals(listOf("two days ago", "a while ago", "on now, renamed", "later"), titles("replay"))
        assertEquals(listOf("two days ago", "a while ago", "on now", "next"), titles("plain"))
    }

    @Test
    fun `a failed first sync leaves the source unsynced`() = runBlocking {
        val store = EpgSourceStore(context)
        val source = store.add("Guide", url)
        body = "<html></html>".toByteArray()
        assertTrue(runCatching { refreshEpgSource(source, repository, store) }.isFailure)
        store.getAll().first { it.id == source.id }.let {
            assertNull(it.lastSyncAt)
            assertNotNull(it.lastError)
        }

        store.remove(source.id)
        EpgMigration(store, db.sourceDao(), repository).run()
        store.getAll().first { it.url == url }.let {
            assertNull(it.lastSyncAt)
            assertNotNull(it.lastError)
            store.remove(it.id)
        }
    }

    @Test
    fun `a feed that stops before its first programme leaves the source unsynced`() = runBlocking {
        val store = EpgSourceStore(context)
        val source = store.add("Guide", url)
        body = feed(programme("plain", 1, 2, "next")).substringBefore("<programme").toByteArray()
        assertTrue(runCatching { refreshEpgSource(source, repository, store) }.isFailure)
        store.getAll().first { it.id == source.id }.let {
            assertNull(it.lastSyncAt)
            assertNotNull(it.lastError)
        }
        store.remove(source.id)
    }

    @Test
    fun `a feed that never closes counts as synced after one more try`() = runBlocking {
        val store = EpgSourceStore(context)
        val source = store.add("Guide", url)
        body = feed(programme("plain", 1, 2, "next")).substringBefore("</tv>").toByteArray()
        assertEquals(1, refreshEpgSource(source, repository, store))
        assertEquals(2, requests.get())
        store.getAll().first { it.id == source.id }.let {
            assertNotNull(it.lastSyncAt)
            assertNull(it.lastError)
        }
        store.remove(source.id)
    }

    @Test
    fun `a guide known never to close is downloaded once and removes nothing`() = runBlocking {
        val store = EpgSourceStore(context)
        val source = store.add("Guide", url)
        body = feed(programme("plain", 1, 2, "next")).substringBefore("</tv>").toByteArray()
        refreshEpgSource(source, repository, store)
        requests.set(0)
        val before = titles("replay")
        assertEquals(1, refreshEpgSource(source, repository, store))
        assertEquals(1, requests.get())
        assertEquals(before, titles("replay"))
        assertEquals("the good copy", cache.readText())
        assertNull(store.getAll().first { it.id == source.id }.lastError)
        store.remove(source.id)
    }

    @Test
    fun `a feed cut off inside a programme is downloaded twice every time`() = runBlocking {
        val store = EpgSourceStore(context)
        val source = store.add("Guide", url)
        body = feed(programme("plain", 1, 2, "next"), programme("plain", 2, 3, "cut title"))
            .substringBefore("title</title>").toByteArray()
        repeat(2) { assertEquals(1, refreshEpgSource(source, repository, store)) }
        assertEquals(4, requests.get())
        store.remove(source.id)
    }

    @Test
    fun `deleting old rows goes through an index`() = runBlocking {
        db.epgDao().upsertProgrammes((0 until 3000).map { stored("c${it % 50}", it / 50 - 40, it / 50 - 39, "p$it") })
        BulkInsertHelper(db).analyzeTables("epg_programmes")
        db.useWriterConnection { it.execSQL("CREATE TEMP TABLE `${EpgRepository.HISTORY_KEEP_TABLE}` (`epgChannelId` TEXT PRIMARY KEY NOT NULL)") }
        fun usesIndex(sql: String, index: String) = plan(sql).let {
            assertTrue("$sql: $it", it.any { line -> "SEARCH epg_programmes" in line && index in line })
        }
        for (history in listOf(true, false)) {
            usesIndex(EpgRepository.deleteRangeSql("stopMs", history), "index_epg_programmes_stopMs")
            usesIndex(EpgRepository.firstInRangeSql("stopMs", history), "index_epg_programmes_stopMs")
        }
        usesIndex(EpgRepository.deleteRangeSql("startMs", false), "index_epg_programmes_startMs_stopMs")
        usesIndex(EpgRepository.firstInRangeSql("startMs", false), "index_epg_programmes_startMs_stopMs")
        usesIndex(EpgRepository.DELETE_UNLISTED_SQL, "INTEGER PRIMARY KEY")
        usesIndex(EpgRepository.DELETE_COVERED_SQL, "index_epg_programmes_natural_key")
    }

    private fun plan(sql: String): List<String> = runBlocking {
        db.useWriterConnection { connection ->
            connection.usePrepared("EXPLAIN QUERY PLAN $sql") { s -> buildList { while (s.step()) add(s.getText(3)) } }
        }
    }

    private fun nothingChangesOn(vararg bodies: String, cacheReplaced: Boolean = false, expected: (Throwable) -> Boolean) {
        val before = titles("replay") + titles("plain")
        for (answer in bodies) {
            body = answer.toByteArray()
            val e = failure()
            assertTrue("$answer: $e", expected(e))
            assertEquals(before, titles("replay") + titles("plain"))
            assertEquals(2, runBlocking { db.epgDao().epgChannelIdsForSource(STORE) }.size)
            if (!cacheReplaced) assertEquals("the good copy", cache.readText())
        }
    }

    private fun refresh() = runBlocking { repository.refreshUrl(STORE, url, null) }

    private fun failure(): Throwable = checkNotNull(runCatching { refresh() }.exceptionOrNull()) { "the sync reported success" }

    private fun titles(channel: String): List<String> = runBlocking {
        db.useReaderConnection { connection ->
            connection.usePrepared("SELECT title FROM epg_programmes WHERE sourceId = $STORE AND epgChannelId = '$channel' ORDER BY startMs") { s ->
                buildList { while (s.step()) add(s.getText(0)) }
            }
        }
    }

    private fun feed(vararg programmes: String, channels: List<String> = listOf("replay", "plain")): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<tv>\n" +
            channels.joinToString("") { "<channel id=\"$it\"><display-name>$it</display-name></channel>\n" } +
            programmes.joinToString("") + "</tv>\n"

    private fun programme(channel: String, fromHour: Int, toHour: Int, title: String): String {
        val format = SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        fun at(h: Int) = format.format(Date(now + h * hour)) + " +0000"
        return "<programme start=\"${at(fromHour)}\" stop=\"${at(toHour)}\" channel=\"$channel\"><title>$title</title></programme>\n"
    }

    private fun stored(channel: String, fromHour: Int, toHour: Int, title: String) = EpgProgrammeEntity(
        sourceId = STORE, epgChannelId = channel, startMs = now + fromHour * hour, stopMs = now + toHour * hour, title = title,
    )

    private fun channel(id: String, catchup: Boolean) = ChannelEntity(
        sourceId = 1, remoteId = id, name = id, streamUrl = "http://example.invalid/$id", epgChannelId = id, catchup = catchup,
    )

    private companion object {
        const val STORE = -7L
    }
}
