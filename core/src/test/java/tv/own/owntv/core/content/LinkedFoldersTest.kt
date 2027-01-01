package tv.own.owntv.core.content

import androidx.paging.PagingSource
import androidx.paging.PagingSource.LoadParams
import androidx.paging.PagingSource.LoadResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.categorylock.lockAwareCountsByContexts
import tv.own.owntv.core.customize.CategoryLockView
import tv.own.owntv.core.customize.CategoryUnlockSession
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.PlanRecordingDriver
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.ContentOrderEntity
import tv.own.owntv.core.database.entity.CustomCategoryMemberEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.ProfileSourceCrossRef
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.live.ChannelVersions
import tv.own.owntv.core.live.LiveKey
import tv.own.owntv.core.live.isChannelVisible
import tv.own.owntv.core.live.liveCountFlow
import tv.own.owntv.core.live.livePagingSource
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.repository.ActiveProfileSources
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.settings.SettingsRepository.SortMode

/** A custom category that follows provider folders: what it lists, counts and finds, and what a lock keeps out. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LinkedFoldersTest {
    private val app = RuntimeEnvironment.getApplication()
    private val driver = PlanRecordingDriver()
    private val db = jvmTestDatabase(driver)
    private val settings = SettingsRepository(app, LocaleStore.from(app))
    private val session = CategoryUnlockSession()
    private val store = CustomizationStore(app, CategoryLockView(settings, session, db.categoryDao(), db.profileDao()))
    private val custom get() = db.customCategoryDao()
    private val both = listOf(1L, 2L)
    private lateinit var mine: String

    /**
     * Playlist 1 has the folders Sport (11) and News (12), playlist 2 has Kids (21); each holds three
     * channels, films and shows numbered folder * 10 + 1..3 in the provider's order, named Z, Y, X.
     */
    @Before
    fun fill() = runBlocking {
        store.importAll(emptyMap())
        db.profileDao().insert(ProfileEntity(id = 1, name = "Me", avatarColor = 0))
        both.forEach {
            db.sourceDao().insert(SourceEntity(id = it, name = "P$it", type = SourceType.M3U, url = "http://h/$it", createdAt = it, sortOrder = it.toInt()))
            db.sourceDao().link(ProfileSourceCrossRef(1, it))
        }
        folder(11, 1, "Sport"); folder(12, 1, "News"); folder(21, 2, "Kids")
        mine = store.createCustomCategory(1, MediaType.LIVE, "Mine").id
    }

    @After
    fun close() = db.close()

    private suspend fun folder(id: Long, source: Long, name: String, items: Int = 3) {
        db.categoryDao().insertAll(MediaType.entries.filter { it != MediaType.EPISODE }.mapIndexed { i, type ->
            CategoryEntity(id = id + i * 1000, sourceId = source, mediaType = type, name = name, remoteId = "$id", sortOrder = id.toInt())
        })
        fun nameOf(i: Int) = "${"ZYX".getOrElse(i - 1) { 'W' }} $id"
        (1..items).forEach { i ->
            val n = id * 10 + i
            db.channelDao().insertAll(listOf(ChannelEntity(id = n, sourceId = source, categoryId = id, name = nameOf(i), streamUrl = "u", remoteId = "$n", sortOrder = i)))
            db.movieDao().insertAll(listOf(MovieEntity(id = n, sourceId = source, categoryId = id + 1000, name = nameOf(i), streamUrl = "u", remoteId = "$n", sortOrder = i, addedAt = n % 10, rating = (id + 10 * i).toDouble())))
            db.seriesDao().insertSeries(listOf(SeriesEntity(id = n, sourceId = source, categoryId = id + 2000, name = nameOf(i), remoteId = "$n", sortOrder = i)))
        }
    }

    private suspend fun link(vararg keys: String, to: String = mine, type: MediaType = MediaType.LIVE) =
        keys.forEach { store.setFolderLinked(1, type, to, it, linked = true) }

    private suspend fun add(vararg ids: Long, type: MediaType = MediaType.LIVE, to: String = mine) =
        ids.forEach { custom.appendItem(1, type, to, it) }

    private suspend fun seen(type: MediaType = MediaType.LIVE) = store.observeVisible(1, type).first()

    private suspend fun <T : Any> PagingSource<Int, T>.all(size: Int = 2): List<T> {
        val out = ArrayList<T>()
        var page = load(LoadParams.Refresh(null, size, false)) as LoadResult.Page<Int, T>
        out += page.data
        while (page.nextKey != null) {
            page = load(LoadParams.Append(page.nextKey!!, size, false)) as LoadResult.Page<Int, T>
            out += page.data
        }
        return out
    }

    /** The category as Live TV shows it, and its count; the zap list and the guide must agree with it. */
    private suspend fun channels(c: SectionCustomizations, sort: SortMode = SortMode.PLAYLIST, query: String = "", sources: List<Long> = both): List<Long> {
        val key = LiveKey.Custom(mine)
        val shown = livePagingSource(key, 1, sources, query, sort, db.channelDao(), custom, { null }, { false }, c::foldersOf)
            .all().filter { isChannelVisible(it, c, emptySet(), key) }.map { it.id }
        if (query.isEmpty()) {
            val count = liveCountFlow(key, 1, sources, emptySet(), db.channelDao(), custom, c::foldersOf, c.sealedCategoryIds).first()
            assertEquals("count", shown.size + c.hiddenItems.size, count)
            assertEquals("zap list", shown, custom.listChannels(1, mine, sources, c.foldersOf(mine), sort, 500).filter { isChannelVisible(it, c, emptySet(), key) }.map { it.id })
            if (sources == both && c.hiddenItems.isEmpty() && c.sealedCategoryIds.isEmpty()) {
                assertEquals("guide", shown.toSet(), custom.allItemIds(1, MediaType.LIVE, mine, c.foldersOf(mine)))
            }
        }
        return shown
    }

    @Test
    fun `single items come first, then the folders in playlist and provider order, each item once`() = runBlocking {
        add(212, 111)
        link("2:21", "1:11")
        assertEquals(listOf(212L, 111L, 112L, 113L, 211L, 213L), channels(seen()))
    }

    @Test
    fun `A-Z runs across everything and a moved item keeps its place`() = runBlocking {
        add(121)
        link("1:11", "2:21")
        assertEquals(listOf(113L, 213L, 112L, 212L, 111L, 121L, 211L), channels(seen(), SortMode.ALPHA))
        db.contentOrderDao().insertAll(listOf(ContentOrderEntity(profileId = 1, mediaType = MediaType.LIVE, contextKey = mine, itemId = 213, position = 1)))
        assertEquals(listOf(121L, 213L, 111L, 112L, 113L, 211L, 212L), channels(seen()))
        assertEquals(listOf(113L, 213L, 112L, 212L, 111L, 121L, 211L), channels(seen(), SortMode.ALPHA))
    }

    @Test
    fun `the playlists' order moves the folders`() = runBlocking {
        link("1:11", "2:21")
        db.sourceDao().move(2, up = true, among = both)
        assertEquals(listOf(211L, 212L, 213L, 111L, 112L, 113L), channels(seen()))
    }

    @Test
    fun `a new channel of the folder appears by itself`() = runBlocking {
        link("1:11")
        val list = custom.pageChannels(1, mine, both, seen().foldersOf(mine), SortMode.PLAYLIST)
        assertEquals(3, list.all().size)
        db.channelDao().insertAll(listOf(ChannelEntity(id = 900, sourceId = 1, categoryId = 11, name = "New", streamUrl = "u", remoteId = "n", sortOrder = 0)))
        withTimeout(5_000) { while (!list.invalid) delay(10) }
        assertEquals(listOf(900L, 111L, 112L, 113L), channels(seen()))
    }

    @Test
    fun `searching inside the category, and a playlist switched off`() = runBlocking {
        add(111)
        link("1:11", "2:21")
        assertEquals(listOf(112L, 212L), channels(seen(), query = "y"))
        assertEquals(listOf(111L, 112L, 113L), channels(seen(), sources = listOf(1L)))
    }

    @Test
    fun `hiding the folder keeps its items here, hiding an item hides it here too`() = runBlocking {
        link("1:11")
        store.setCategoryHidden(1, MediaType.LIVE, "1:11", true)
        assertEquals(listOf(111L, 112L, 113L), channels(seen()))
        store.setItemHidden(1, MediaType.LIVE, "1:112", "Y", true)
        assertEquals(listOf(111L, 113L), channels(seen()))
    }

    @Test
    fun `a locked folder shows nothing anywhere until the PIN opens it`() = runBlocking {
        settings.setCustomizePin(1, "1234")
        add(112, 121)
        link("1:11", "2:21")
        store.setCategoryLocked(1, MediaType.LIVE, "1:11", true)

        val closed = seen()
        assertEquals("the single item of the locked folder too", listOf(121L, 211L, 212L, 213L), channels(closed))
        assertEquals(emptyList<Long>(), channels(closed, query = "z 11"))
        assertEquals(setOf(112L, 121L, 211L, 212L, 213L), custom.allItemIds(1, MediaType.LIVE, mine, closed.foldersOf(mine)))
        val counts = custom.lockAwareCountsByContexts(1, MediaType.LIVE, listOf(mine), both, closed.sealedCategoryIds, closed.linkedFolderIds).first()
        assertEquals(listOf(4), counts.map { it.count })
        assertFalse(11L in closed.shownLinkedFolderIds)

        session.unlock(1, MediaType.LIVE, "1:11")
        assertEquals(listOf(112L, 121L, 111L, 113L, 211L, 212L, 213L), channels(seen()))
    }

    @Test
    fun `an adult folder stays out of a Kids profile's category`() = runBlocking {
        folder(13, 1, "XXX Adults")
        link("1:13", "2:21")
        assertEquals(6, channels(seen()).size)
        db.profileDao().update(db.profileDao().getById(1)!!.copy(isKids = true))
        assertEquals(listOf(211L, 212L, 213L), channels(seen()))
    }

    @Test
    fun `a folder the provider dropped is remembered and works again on its return`() = runBlocking {
        link("1:11", "2:21")
        db.channelDao().clearSource(2)
        db.categoryDao().clear(2, MediaType.LIVE)
        assertEquals(listOf(111L, 112L, 113L), channels(seen()))
        assertTrue("2:21" in store.observe(1, MediaType.LIVE).first().customCategories.single().folders)
        db.categoryDao().insertAll(listOf(CategoryEntity(id = 77, sourceId = 2, mediaType = MediaType.LIVE, name = "Kids", remoteId = "21")))
        db.channelDao().insertAll(listOf(ChannelEntity(id = 770, sourceId = 2, categoryId = 77, name = "Back", streamUrl = "u")))
        assertEquals(listOf(111L, 112L, 113L, 770L), channels(seen()))
    }

    @Test
    fun `a link can be taken back, and a deleted playlist takes its links along`() = runBlocking {
        add(121)
        link("1:11", "2:21")
        store.setFolderLinked(1, MediaType.LIVE, mine, "1:11", linked = false)
        assertEquals(listOf(121L, 211L, 212L, 213L), channels(seen()))
        link("1:11")
        store.unlinkSource(2)
        assertEquals(setOf("1:11"), store.observe(1, MediaType.LIVE).first().customCategories.single().folders)
    }

    @Test
    fun `films and shows follow their own sort choices`() = runBlocking {
        val films = store.createCustomCategory(1, MediaType.MOVIE, "Films").id
        link("1:11", "2:21", to = films, type = MediaType.MOVIE)
        add(121, type = MediaType.MOVIE, to = films)
        val folders = seen(MediaType.MOVIE).foldersOf(films)
        assertEquals(listOf(1011L, 1021L), folders)
        suspend fun order(sort: SortMode) = custom.pageMovies(1, films, both, folders, sort).all().map { it.id }
        assertEquals(listOf(121L, 111L, 112L, 113L, 211L, 212L, 213L), order(SortMode.PLAYLIST))
        assertEquals("newest first", listOf(113L, 213L, 112L, 212L, 121L, 111L, 211L), order(SortMode.DATE_ADDED))
        assertEquals("best first", listOf(213L, 113L, 212L, 112L, 211L, 121L, 111L).sortedByDescending { it / 10 + 10 * (it % 10) }, order(SortMode.RATING))
        assertEquals(order(SortMode.ALPHA), custom.listMovies(1, films, both, folders, SortMode.ALPHA, 50).map { it.id })
        assertEquals(7, movieCountFlow(LiveKey.Custom(films), 1, both, emptySet(), db.movieDao(), custom, { folders }).first())
        assertEquals(listOf(112L, 212L), custom.findMovies("Y", 1, films, both, folders).all().map { it.id })

        val shows = store.createCustomCategory(1, MediaType.SERIES, "Shows").id
        link("2:21", to = shows, type = MediaType.SERIES)
        val linked = seen(MediaType.SERIES).foldersOf(shows)
        assertEquals(listOf(211L, 212L, 213L), custom.pageSeries(1, shows, both, linked, SortMode.PLAYLIST).all().map { it.id })
        assertEquals(listOf(213L, 212L), custom.listSeries(1, shows, both, linked, SortMode.ALPHA, 2).map { it.id })
        assertEquals(listOf(213L), custom.findSeries("x", 1, shows, both, linked).all().map { it.id })
        assertEquals(3, seriesCountFlow(LiveKey.Custom(shows), 1, both, emptySet(), db.seriesDao(), custom, { linked }).first())
        assertEquals(setOf("2:211", "2:212", "2:213"), custom.allItemKeys(1, MediaType.SERIES, shows, linked))
    }

    @Test
    fun `global search finds what a hidden folder shows here, never what a locked one holds`() = runBlocking {
        settings.setCustomizePin(1, "1234")
        val reader = SearchReader(db.channelDao(), db.categoryDao(), db.movieDao(), db.seriesDao(), db.profileDao(), store, db.epgDao(), settings)
        val sources = ActiveProfileSources(1, db.sourceDao().getAllOnce())
        suspend fun found() = reader.search(1, sources, "Z").channels.map { it.channel.id }.toSet()
        listOf("1:11", "1:12").forEach { store.setCategoryHidden(1, MediaType.LIVE, it, true) }
        assertEquals(setOf(211L), found())
        link("1:11")
        assertEquals(setOf(111L, 211L), found())
        store.setCategoryLocked(1, MediaType.LIVE, mine, true)
        assertEquals("a locked category does not open the hidden folder it follows", setOf(211L), found())
        store.setCategoryLocked(1, MediaType.LIVE, mine, false)
        assertEquals(setOf(111L, 211L), found())
        store.setCategoryLocked(1, MediaType.LIVE, "1:11", true)
        assertEquals(setOf(211L), found())
    }

    @Test
    fun `the versions of a channel include a hidden folder's while a category follows it, never a locked one's`() = runBlocking {
        settings.setCustomizePin(1, "1234")
        settings.setActiveProfile(1)
        val versions = ChannelVersions(db.channelDao(), db.categoryDao(), db.sourceDao(), db.profileDao(), store, settings)
        val here = ChannelEntity(id = 950, sourceId = 2, categoryId = 21, name = "Sky One", streamUrl = "u", remoteId = "950")
        db.channelDao().insertAll(listOf(here, here.copy(id = 951, sourceId = 1, categoryId = 11, remoteId = "951")))
        suspend fun found() = versions.of(here).map { it.channel.id }.toSet()
        store.setCategoryHidden(1, MediaType.LIVE, "1:11", true)
        assertEquals(setOf(950L), found())
        link("1:11")
        assertEquals(setOf(950L, 951L), found())
        store.setCategoryLocked(1, MediaType.LIVE, "1:11", true)
        assertEquals(setOf(950L), found())
    }

    @Test
    fun `a locked category shows none of the folders it follows until the PIN opens it`() = runBlocking {
        settings.setCustomizePin(1, "1234")
        link("1:11")
        store.setCategoryLocked(1, MediaType.LIVE, mine, true)
        val closed = seen()
        val key = LiveKey.Custom(mine)
        assertTrue(custom.listChannels(1, mine, both, closed.foldersOf(mine), SortMode.PLAYLIST, 50).none { isChannelVisible(it, closed, emptySet(), key) })
        session.unlock(1, MediaType.LIVE, mine)
        assertEquals(listOf(111L, 112L, 113L), channels(seen()))
    }

    @Test
    fun `without links the old query runs, with links the catalogue is not scanned`() = runBlocking {
        add(111)
        driver.clear()
        channels(seen())
        assertTrue(driver.plans.keys.none { "UNION ALL SELECT c.id AS id" in it || "WHERE 0" in it })
        link("1:11", "2:21")
        val folders = seen().foldersOf(mine)
        driver.clear()
        custom.pageChannels(1, mine, both, folders, SortMode.PLAYLIST).all()
        custom.pageMovies(1, mine, both, listOf(1011), SortMode.DATE_ADDED).all()
        custom.pageSeries(1, mine, both, listOf(2011), SortMode.RATING).all()
        custom.countItems(1, MediaType.LIVE, mine, both, folders, emptyList()).first()
        val catalogue = listOf("SCAN c", "SCAN channels", "SCAN movies", "SCAN series")
        // "WHERE 0" lists only tell when a table changed; SQLite plans them but reads nothing.
        driver.plans.filterKeys { "WHERE 0" !in it }.forEach { (sql, plan) ->
            assertTrue("$sql\n$plan", plan.none { step -> catalogue.any { step == it || step.startsWith("$it ") } })
        }
        val order = driver.plans.filterKeys { "UNION ALL SELECT c.id AS id" in it && "nameKey" !in it }.values.single()
        assertTrue("the provider's order comes from the index alone: $order", order.any { "SEARCH c USING COVERING INDEX index_channels_categoryId_sortOrder_name" in it })
    }
}
