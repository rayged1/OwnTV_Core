package tv.own.owntv.core.content

import androidx.paging.PagingSource
import androidx.paging.PagingState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withContext
import tv.own.owntv.core.customize.placePinned
import tv.own.owntv.core.database.dao.CustomCategoryDao
import tv.own.owntv.core.database.dao.PlacedItem
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.nameKeyOf
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.settings.SettingsRepository.SortMode

/*
 * Reading a custom category: the items added to it one by one, then whatever its linked provider folders
 * hold right now. `folders` is `SectionCustomizations.foldersOf(contextKey)`, which already leaves out a
 * locked folder and, for a Kids profile, an adult one. With no linked folder every function here runs the
 * query a custom category has always run.
 *
 * A linked folder can hold tens of thousands of films, and sorting those for every page of a list is far
 * too slow on a television. The order is therefore read once per list, as ids alone, and each page then
 * reads its own rows by id.
 */

fun CustomCategoryDao.pageChannels(
    profileId: Long, contextKey: String, sourceIds: List<Long>, folders: List<Long>, sort: SortMode,
): PagingSource<Int, ChannelEntity> =
    if (folders.isEmpty()) pagingChannels(profileId, contextKey, sourceIds, alpha = sort != SortMode.PLAYLIST)
    else IdPagingSource(channelChanges(), { orderedChannels(profileId, contextKey, sourceIds, folders, sort).inListOrder() }, { it.id }, ::channelsByIds)

fun CustomCategoryDao.pageMovies(
    profileId: Long, contextKey: String, sourceIds: List<Long>, folders: List<Long>, sort: SortMode,
): PagingSource<Int, MovieEntity> =
    if (folders.isEmpty()) pagingMovies(profileId, contextKey, sourceIds, alpha = sort != SortMode.PLAYLIST)
    else IdPagingSource(movieChanges(), { orderedMovies(profileId, contextKey, sourceIds, folders, sort).inListOrder() }, { it.id }, ::moviesByIds)

fun CustomCategoryDao.pageSeries(
    profileId: Long, contextKey: String, sourceIds: List<Long>, folders: List<Long>, sort: SortMode,
): PagingSource<Int, SeriesEntity> =
    if (folders.isEmpty()) pagingSeries(profileId, contextKey, sourceIds, alpha = sort != SortMode.PLAYLIST)
    else IdPagingSource(seriesChanges(), { orderedSeries(profileId, contextKey, sourceIds, folders, sort).inListOrder() }, { it.id }, ::seriesByIds)

/** Search inside the category; [query] as typed. Matches keep the category's playlist order. */
fun CustomCategoryDao.findChannels(
    query: String, profileId: Long, contextKey: String, sourceIds: List<Long>, folders: List<Long>,
): PagingSource<Int, ChannelEntity> =
    if (folders.isEmpty()) searchChannels(nameKeyOf(query), profileId, contextKey, sourceIds)
    else IdPagingSource(
        channelChanges(), { linkedChannelsSorted(profileId, contextKey, sourceIds, folders, nameKeyOf(query), false).map { it.id } }, { it.id }, ::channelsByIds,
    )

fun CustomCategoryDao.findMovies(
    query: String, profileId: Long, contextKey: String, sourceIds: List<Long>, folders: List<Long>,
): PagingSource<Int, MovieEntity> =
    if (folders.isEmpty()) searchMovies(nameKeyOf(query), profileId, contextKey, sourceIds)
    else IdPagingSource(
        movieChanges(), { linkedMoviesSorted(profileId, contextKey, sourceIds, folders, nameKeyOf(query), SortMode.PLAYLIST.name).map { it.id } }, { it.id }, ::moviesByIds,
    )

fun CustomCategoryDao.findSeries(
    query: String, profileId: Long, contextKey: String, sourceIds: List<Long>, folders: List<Long>,
): PagingSource<Int, SeriesEntity> =
    if (folders.isEmpty()) searchSeries(nameKeyOf(query), profileId, contextKey, sourceIds)
    else IdPagingSource(
        seriesChanges(), { linkedSeriesSorted(profileId, contextKey, sourceIds, folders, nameKeyOf(query), SortMode.PLAYLIST.name).map { it.id } }, { it.id }, ::seriesByIds,
    )

/** The first [limit] items as the list shows them: the zap list, the guide's order, a Move. A linked folder can
 *  hold 100,000 films, so its order is worked out off the caller's thread, which is often the main one. */
suspend fun CustomCategoryDao.listChannels(
    profileId: Long, contextKey: String, sourceIds: List<Long>, folders: List<Long>, sort: SortMode, limit: Int,
): List<ChannelEntity> =
    if (folders.isEmpty()) snapshotChannels(profileId, contextKey, sourceIds, alpha = sort != SortMode.PLAYLIST, limit)
    else rowsOf(withContext(Dispatchers.Default) { orderedChannels(profileId, contextKey, sourceIds, folders, sort).inListOrder().take(limit) }, { it.id }, ::channelsByIds)

suspend fun CustomCategoryDao.listMovies(
    profileId: Long, contextKey: String, sourceIds: List<Long>, folders: List<Long>, sort: SortMode, limit: Int,
): List<MovieEntity> =
    if (folders.isEmpty()) snapshotMovies(profileId, contextKey, sourceIds, alpha = sort != SortMode.PLAYLIST, limit)
    else rowsOf(withContext(Dispatchers.Default) { orderedMovies(profileId, contextKey, sourceIds, folders, sort).inListOrder().take(limit) }, { it.id }, ::moviesByIds)

suspend fun CustomCategoryDao.listSeries(
    profileId: Long, contextKey: String, sourceIds: List<Long>, folders: List<Long>, sort: SortMode, limit: Int,
): List<SeriesEntity> =
    if (folders.isEmpty()) snapshotSeries(profileId, contextKey, sourceIds, alpha = sort != SortMode.PLAYLIST, limit)
    else rowsOf(withContext(Dispatchers.Default) { orderedSeries(profileId, contextKey, sourceIds, folders, sort).inListOrder().take(limit) }, { it.id }, ::seriesByIds)

/** How many items the category holds, each counted once, without those filed under a [sealed] category. */
fun CustomCategoryDao.countItems(
    profileId: Long, type: MediaType, contextKey: String, sourceIds: List<Long>, folders: List<Long>, sealed: List<Long>,
): Flow<Int> = when {
    // A folder's own items are counted with the folder, so the ones also added singly are left out here.
    folders.isNotEmpty() -> combine(
        countMembersExcluding(profileId, type, contextKey, sourceIds, sealed + folders),
        countInFolders(type, sourceIds, folders),
    ) { single, linked -> single + linked }
    sealed.isEmpty() -> countMembers(profileId, type, contextKey, sourceIds)
    else -> countMembersExcluding(profileId, type, contextKey, sourceIds, sealed)
}

/** Every item id of the category; the order means nothing. */
suspend fun CustomCategoryDao.allItemIds(profileId: Long, type: MediaType, contextKey: String, folders: List<Long>): Set<Long> = withContext(Dispatchers.Default) {
    val out = itemIds(profileId, type, contextKey).toHashSet()
    if (folders.isNotEmpty()) out += idsInFolders(type, folders)
    out
}

/** The customization keys of every item of the category (see `CustomizeKeys`). */
suspend fun CustomCategoryDao.allItemKeys(profileId: Long, type: MediaType, contextKey: String, folders: List<Long>): Set<String> = withContext(Dispatchers.Default) {
    val out = stableItemKeys(profileId, contextKey).toHashSet()
    if (folders.isNotEmpty()) out += keysInFolders(type, folders)
    out
}

/** The order of the list: moved items at the position they were put at, the rest around them as read. */
internal fun List<PlacedItem>.inListOrder(): List<Long> {
    val (moved, rest) = partition { it.position != null }
    return placePinned(rest.map { it.id }, moved.sortedBy { it.id }.map { it.id to it.position!! })
}

private suspend fun CustomCategoryDao.orderedChannels(profileId: Long, contextKey: String, sourceIds: List<Long>, folders: List<Long>, sort: SortMode) =
    if (sort == SortMode.PLAYLIST) linkedChannels(profileId, contextKey, sourceIds, folders)
    else linkedChannelsSorted(profileId, contextKey, sourceIds, folders, "", alpha = true)

private suspend fun CustomCategoryDao.orderedMovies(profileId: Long, contextKey: String, sourceIds: List<Long>, folders: List<Long>, sort: SortMode) =
    if (sort == SortMode.PLAYLIST) linkedMovies(profileId, contextKey, sourceIds, folders)
    else linkedMoviesSorted(profileId, contextKey, sourceIds, folders, "", sort.name)

private suspend fun CustomCategoryDao.orderedSeries(profileId: Long, contextKey: String, sourceIds: List<Long>, folders: List<Long>, sort: SortMode) =
    if (sort == SortMode.PLAYLIST) linkedSeries(profileId, contextKey, sourceIds, folders)
    else linkedSeriesSorted(profileId, contextKey, sourceIds, folders, "", sort.name)

private suspend fun <T : Any> rowsOf(ids: List<Long>, idOf: (T) -> Long, load: suspend (List<Long>) -> List<T>): List<T> {
    val byId = HashMap<Long, T>(ids.size * 2)
    ids.chunked(ID_CHUNK).forEach { part -> load(part).forEach { byId[idOf(it)] = it } }
    return ids.mapNotNull(byId::get)
}

/** Ids per `IN (…)` lookup, well inside SQLite's variable limit. */
private const val ID_CHUNK = 900

/**
 * Pages through the list of ids [order] reads once, on the first load. [changes] is loaded before that, so
 * a change of the tables behind the list invalidates it even while the ids are still being read.
 */
internal class IdPagingSource<T : Any>(
    private val changes: PagingSource<Int, PlacedItem>,
    private val order: suspend () -> List<Long>,
    private val idOf: (T) -> Long,
    private val load: suspend (List<Long>) -> List<T>,
) : PagingSource<Int, T>() {
    private var ids: LongArray? = null

    init {
        changes.registerInvalidatedCallback(::invalidate)
        registerInvalidatedCallback { changes.invalidate() }
    }

    override val jumpingSupported: Boolean get() = true

    override fun getRefreshKey(state: PagingState<Int, T>): Int? =
        state.anchorPosition?.let { maxOf(0, it - state.config.initialLoadSize / 2) }

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, T> = try {
        val all = ids ?: run {
            changes.load(LoadParams.Refresh(key = 0, loadSize = 1, placeholdersEnabled = false))
            order().toLongArray().also { ids = it }
        }
        val window = pageWindow(params, all.size)
        val data = rowsOf(all.slice(window), idOf, load)
        if (invalid) LoadResult.Invalid() else pageOf(data, window, all.size)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        LoadResult.Error(e)
    }
}

/** The positions a load covers in a list of [total] items keyed by offset, as Room's own lists compute them. */
internal fun pageWindow(params: PagingSource.LoadParams<Int>, total: Int): IntRange {
    val key = params.key ?: 0
    val from = when (params) {
        is PagingSource.LoadParams.Prepend -> maxOf(0, key - params.loadSize)
        is PagingSource.LoadParams.Refresh -> if (key >= total) maxOf(0, total - params.loadSize) else key
        is PagingSource.LoadParams.Append -> key
    }
    val to = if (params is PagingSource.LoadParams.Prepend) key else minOf(total.toLong(), from.toLong() + params.loadSize).toInt()
    return from until minOf(total, to)
}

internal fun <T : Any> pageOf(data: List<T>, window: IntRange, total: Int): PagingSource.LoadResult.Page<Int, T> {
    val next = window.last + 1
    return PagingSource.LoadResult.Page(
        data = data,
        prevKey = window.first.takeIf { it > 0 && !window.isEmpty() },
        nextKey = next.takeIf { it < total && !window.isEmpty() },
        itemsBefore = window.first.coerceAtMost(total),
        itemsAfter = maxOf(0, total - next),
    )
}
