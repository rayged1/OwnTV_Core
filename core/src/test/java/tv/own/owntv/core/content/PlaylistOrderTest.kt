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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.PlanRecordingDriver
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.ProfileSourceCrossRef
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.ui.stage.PlaylistMark

/** The user's playlist order in every list that merges playlists, without a sort of the whole catalogue. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PlaylistOrderTest {
    private val driver = PlanRecordingDriver()
    private val db = jvmTestDatabase(driver)

    @After
    fun close() = db.close()

    private suspend fun playlist(id: Long, rows: Int = 3) {
        db.sourceDao().insert(SourceEntity(id = id, name = "P$id", type = SourceType.M3U, url = "http://h/$id", createdAt = id, sortOrder = db.sourceDao().nextSortOrder()))
        db.categoryDao().insertAll(listOf(CategoryEntity(id = id, sourceId = id, mediaType = MediaType.LIVE, name = "G$id")))
        // Stored back to front, so nothing comes out right by accident.
        val range = (rows downTo 1)
        db.channelDao().insertAll(range.map { ChannelEntity(id = id * 100 + it, sourceId = id, name = "C$it", streamUrl = "u", sortOrder = it, number = it, catchup = it % 2 == 1) })
        db.movieDao().insertAll(range.map { MovieEntity(id = id * 100 + it, sourceId = id, name = "M$it", streamUrl = "u", sortOrder = it) })
        db.seriesDao().insertSeries(range.map { SeriesEntity(id = id * 100 + it, sourceId = id, name = "S$it", sortOrder = it) })
    }

    private suspend fun <T : Any> PagingSource<Int, T>.page(params: LoadParams<Int>) = load(params) as LoadResult.Page<Int, T>

    /** Every row, read forwards in pages of [size]. */
    private suspend fun <T : Any> PagingSource<Int, T>.all(size: Int = 2): List<T> {
        val out = ArrayList<T>()
        var page = page(LoadParams.Refresh(null, size, false))
        out += page.data
        while (page.nextKey != null) {
            page = page(LoadParams.Append(page.nextKey!!, size, false))
            out += page.data
        }
        return out
    }

    @Test
    fun `the All lists follow the playlists`() = runBlocking {
        listOf(1L, 2L, 3L).forEach { playlist(it) }
        val order = listOf(3L, 1L, 2L)
        val expected = order.flatMap { s -> (1..3).map { s * 100 + it } }

        assertEquals(expected, db.channelDao().pagingAllOriginal(order).all().map { it.id })
        assertEquals(expected, db.movieDao().pagingAllOriginal(order).all().map { it.id })
        assertEquals(expected, db.seriesDao().pagingAllOriginal(order).all().map { it.id })
        assertEquals(expected.filter { it % 2 == 1L }, db.channelDao().pagingCatchupOriginal(order).all().map { it.id })
        assertEquals(expected.take(5), db.channelDao().snapshotAll(order, 5).map { it.id })
        assertEquals(expected.filter { it % 2 == 1L }.take(3), db.channelDao().snapshotCatchup(order, 3).map { it.id })
        assertEquals(listOf(302L, 102L, 202L), db.channelDao().findByNumber(order, 2).map { it.id })
    }

    @Test
    fun `a list opened in the middle and scrolled up reports the same places as a single list`() = runBlocking {
        listOf(1L, 2L, 3L).forEach { playlist(it) }
        val list = db.channelDao().pagingAllOriginal(listOf(3L, 1L, 2L))

        val middle = list.page(LoadParams.Refresh(4, 2, true))
        assertEquals(listOf(102L, 103L), middle.data.map { it.id })
        assertEquals(4, middle.itemsBefore)
        assertEquals(3, middle.itemsAfter)
        val up = list.page(LoadParams.Prepend(middle.prevKey!!, 3, true))
        assertEquals(listOf(302L, 303L, 101L), up.data.map { it.id })
        assertEquals(1, up.itemsBefore)
        assertEquals("past the end shows the last page", listOf(202L, 203L), db.channelDao().pagingAllOriginal(listOf(3L, 1L, 2L)).page(LoadParams.Refresh(50, 2, true)).data.map { it.id })
        assertEquals(emptyList<Long>(), db.channelDao().pagingAllOriginal(listOf(9L, 8L)).all().map { it.id })
    }

    @Test
    fun `a change in one playlist renews the merged list`() = runBlocking {
        listOf(1L, 2L).forEach { playlist(it) }
        val list = db.channelDao().pagingAllOriginal(listOf(2L, 1L))
        list.all()
        assertFalse(list.invalid)
        db.channelDao().setSortOrder(101, 9)
        withTimeout(5_000) { while (!list.invalid) delay(10) }
    }

    @Test
    fun `no list sorts the catalogue, and an order nobody changed keeps the single query`() = runBlocking {
        listOf(1L, 2L).forEach { playlist(it) }
        driver.clear()
        db.channelDao().pagingAllOriginal(listOf(2L, 1L)).all()
        db.movieDao().pagingAllOriginal(listOf(2L, 1L)).all()
        db.seriesDao().pagingAllOriginal(listOf(2L, 1L)).all()
        db.channelDao().pagingCatchupOriginal(listOf(2L, 1L)).all()
        db.channelDao().snapshotAll(listOf(2L, 1L), 50)
        val merged = driver.plans
        assertTrue(merged.size >= 9)
        merged.forEach { (sql, plan) ->
            assertTrue("$sql\n$plan", plan.none { "TEMP B-TREE" in it } && plan.any { "SEARCH" in it && "INDEX" in it })
        }

        driver.clear()
        db.channelDao().pagingAllOriginal(listOf(1L, 2L)).all(size = 4)
        assertTrue("one count and the pages", driver.plans.keys.all { "sourceId IN (?,?)" in it } && driver.plans.size == 3)
    }

    @Test
    fun `a playlist moves among the ones on screen and the rest keep their places`() = runBlocking {
        listOf(1L, 2L, 3L, 4L).forEach { playlist(it) }
        db.profileDao().insert(ProfileEntity(id = 1, name = "Me", avatarColor = 0))
        listOf(1L, 3L, 4L).forEach { db.sourceDao().link(ProfileSourceCrossRef(1, it)) }
        val mine = listOf(1L, 3L, 4L)

        assertTrue(db.sourceDao().move(3, up = true, among = mine))
        assertEquals(listOf(3L, 2L, 1L, 4L), db.sourceDao().getAllOnce().map { it.id })
        assertEquals(listOf(3L, 1L, 4L), db.sourceDao().observeForProfile(1).first().map { it.id })
        assertEquals("folders come playlist by playlist", listOf(3L, 1L, 4L), db.categoryDao().observe(mine, MediaType.LIVE).first().map { it.id })
        assertFalse("already first", db.sourceDao().move(3, up = true, among = mine))
        assertFalse("already last", db.sourceDao().move(4, up = false, among = mine))
        assertFalse("not in the list", db.sourceDao().move(2, up = true, among = mine))
        assertTrue(db.sourceDao().move(3, up = false, among = mine))
        assertEquals(listOf(1L, 2L, 3L, 4L), db.sourceDao().getAllOnce().map { it.id })
        assertEquals("a new playlist goes to the end", 4, db.sourceDao().nextSortOrder())
    }

    @Test
    fun `playlists with one and the same place can still be moved`() = runBlocking {
        listOf(1L, 2L, 3L).forEach { playlist(it); db.sourceDao().setSortOrder(it, 0) }
        assertTrue(db.sourceDao().move(3, up = true, among = listOf(1L, 2L, 3L)))
        assertEquals(listOf(1L, 3L, 2L), db.sourceDao().getAllOnce().map { it.id })
    }

    @Test
    fun `a move changes no colour`() {
        val a = SourceEntity(id = 7, name = "A", type = SourceType.M3U, url = "", createdAt = 5)
        val b = SourceEntity(id = 3, name = "B", type = SourceType.M3U, url = "", createdAt = 9)
        assertEquals(PlaylistMark.forSources(listOf(a, b)), PlaylistMark.forSources(listOf(b, a)))
        assertEquals(PlaylistMark.of("A", 0), PlaylistMark.forSources(listOf(b, a))[7L])
        assertEquals(2, PlaylistMark.forSources(listOf(a, b)).values.map { it.argb }.distinct().size)
    }

    @Test
    fun `search results of one name follow the playlists`() {
        val rows = listOf("a" to 1L, "b" to 1L, "b" to 2L, "b" to 3L, "c" to 1L)
        assertEquals(
            listOf("a" to 1L, "b" to 3L, "b" to 1L, "b" to 2L, "c" to 1L),
            rows.sameNamesInPlaylistOrder(listOf(3L, 1L, 2L), { it.first }) { it.second },
        )
    }
}
