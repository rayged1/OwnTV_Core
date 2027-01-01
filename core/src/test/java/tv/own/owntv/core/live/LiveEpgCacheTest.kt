package tv.own.owntv.core.live

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.EpgDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.epg.EpgSourceStore
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.parser.XtEpgEntry
import tv.own.owntv.core.parser.XtreamClient
import tv.own.owntv.core.stalker.StalkerAuthManager
import tv.own.owntv.core.stalker.StalkerClient
import tv.own.owntv.core.stalker.StreamUrlResolver
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LiveEpgCacheTest {

    private val minute = 60_000L
    private var time = System.currentTimeMillis()
    private val show = XtEpgEntry("News", null, startMs = 0, stopMs = 30 * minute)

    private fun row(start: Long, stop: Long) = EpgProgrammeEntity(
        sourceId = 1, epgChannelId = "news", startMs = start, stopMs = stop, title = "News",
    )

    @Test
    fun `a coming only guide keeps the programme that just finished`() {
        val before = row(0, minute)
        val next = row(minute, 2 * minute)
        assertEquals(listOf(before, next), mergeProviderRows(listOf(before), listOf(next), minute, false))
    }

    @Test
    fun `a refreshed schedule wins without overlaps or duplicates`() {
        val old = listOf(row(0, 2 * minute), row(2 * minute, 3 * minute))
        val current = row(minute, 2 * minute)
        val next = old.last().copy(title = "Sport")
        val answer = listOf(next, current, current)
        assertEquals(listOf(current, next), mergeProviderRows(old, answer, minute, false))
    }

    @Test
    fun `a provider's programmes that overlap by a minute all stay`() {
        val answer = listOf(row(0, 31 * minute), row(30 * minute, 60 * minute))
        assertEquals(answer, mergeProviderRows(emptyList(), answer, minute, false))
    }

    @Test
    fun `finished rows expire after six hours or seven days for catchup`() {
        val hour = 60 * minute
        for ((catchup, limit) in listOf(false to 6 * hour, true to 7 * 24 * hour)) {
            val recent = row(0, minute)
            val old = row(-minute, 0)
            val next = row(limit + minute, limit + 2 * minute)
            assertEquals(
                listOf(recent, next),
                mergeProviderRows(listOf(old, recent), listOf(next), limit + minute, catchup),
            )
        }
    }

    @Test
    fun `an empty answer keeps only programmes already started`() {
        val started = listOf(row(0, minute), row(minute, 2 * minute))
        val remembered = started + row(2 * minute, 3 * minute)
        assertEquals(started, mergeProviderRows(remembered, emptyList(), minute, false))
    }

    @Test
    fun `a fresh entry whose programme is still on air is used`() {
        assertTrue(cachedNowNextUsable(cachedAt = 28 * minute, data = EpgNowNext(show, null), now = 29 * minute))
    }

    @Test
    fun `an ended programme is not returned even while the cache is young`() {
        assertFalse(cachedNowNextUsable(cachedAt = 28 * minute, data = EpgNowNext(show, null), now = 30 * minute))
        assertFalse(cachedNowNextUsable(cachedAt = 28 * minute, data = EpgNowNext(show, null), now = 31 * minute))
    }

    @Test
    fun `an entry with nothing on air stays cached for its lifetime`() {
        assertTrue(cachedNowNextUsable(cachedAt = 0, data = EpgNowNext(null, show), now = 4 * minute))
    }

    @Test
    fun `an old entry is not used`() {
        assertFalse(cachedNowNextUsable(cachedAt = 0, data = EpgNowNext(show, null), now = 5 * minute))
    }

    @Test
    fun `a changed guide shift reaches the provider's cached rows once they are dropped`() = runBlocking {
        val listing = """{"epg_listings":[{"title":"TmV3cw==","start_timestamp":"1000","stop_timestamp":"2000"}]}"""
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
                .body(listing.toResponseBody()).build()
        }.build()
        val (reader, channel) = fixture(client)
        suspend fun start(cust: SectionCustomizations, global: Int) =
            reader.providerProgrammes(channel, cust, global).single().startMs

        val none = SectionCustomizations()
        assertEquals(1_000_000L, start(none, 0))
        assertEquals("cached until dropped", 1_000_000L, start(none, 60))
        reader.clearCache() // the global offset moved
        assertEquals(1_000_000L + 60 * minute, start(none, 60))
        val own = SectionCustomizations(epgShifts = mapOf(CustomizeKeys.channel(channel) to "30"))
        reader.invalidate(channel.id) // this channel's offset moved
        assertEquals(1_000_000L + 30 * minute, start(own, 60))
    }

    @Test
    fun `a cancelled preview and a failed preview do not replace guide rows or cache an empty answer`() = runBlocking {
        var calls = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val body = when (++calls) {
                1 -> """{"epg_listings":[{"title":"TmV3cw==","start_timestamp":"1000","stop_timestamp":"2000"}]}"""
                2 -> throw kotlinx.coroutines.CancellationException()
                3 -> throw java.io.IOException()
                else -> """{"epg_listings":[]}"""
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
                .body(body.toResponseBody()).build()
        }.build()
        val (reader, channel) = fixture(client)
        val cust = SectionCustomizations()
        val rows = reader.providerProgrammes(channel, cust, 0)
        assertEquals(1, rows.size)
        suspend fun preview() = reader.nowNext(channel, cust, 0)
        assertTrue(runCatching { preview() }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(null, preview())
        assertEquals(rows, reader.providerProgrammes(channel, cust, 0))
        assertEquals("a failing guide is not asked again at once", null, preview())
        assertEquals(3, calls)
        time += minute
        repeat(2) { assertEquals(EpgNowNext(null, null), preview()) }
        assertEquals(4, calls)
    }

    @Test
    fun `a late failed grid request keeps the answer already received`() = runBlocking {
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (started.complete(Unit)) {
                release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                throw java.io.IOException()
            }
            val body = """{"epg_listings":[{"title":"TmV3cw==","start_timestamp":"1000","stop_timestamp":"2000"}]}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
                .body(body.toResponseBody()).build()
        }.build()
        val (reader, channel) = fixture(client)
        suspend fun rows() = reader.providerProgrammes(channel, SectionCustomizations(), 0)
        val pending = async { rows() }
        kotlinx.coroutines.withTimeout(5_000) { started.await() }
        val good = try { rows() } finally { release.countDown() }
        assertEquals(1, good.size)
        assertEquals(good, pending.await())
        assertEquals(good, rows())
    }

    private fun fixture(client: OkHttpClient): Pair<LiveEpgReader, ChannelEntity> {
        val source = SourceEntity(
            id = 3, name = "p", type = SourceType.XTREAM, url = "http://panel.test", username = "u", password = "p",
        )
        val stalker = StalkerClient(client)
        val reader = LiveEpgReader(
            fake<EpgDao> { null },
            EpgSourceStore(RuntimeEnvironment.getApplication()),
            fake<SourceDao> { source },
            XtreamClient(HttpClient(client)),
            StreamUrlResolver(StalkerAuthManager(stalker), stalker),
        ).apply { clock = { time } }
        val channel = ChannelEntity(id = 5, sourceId = 3, name = "C", streamUrl = "http://panel.test/5.ts", remoteId = "5")
        return reader to channel
    }

    @Suppress("UNCHECKED_CAST")
    private inline fun <reified T> fake(crossinline answer: (String) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> answer(method.name) } as T
}
