package tv.own.owntv.core.content

import androidx.paging.PagingSource
import androidx.paging.PagingState
import tv.own.owntv.core.customize.MoveKind
import tv.own.owntv.core.customize.moveBlock
import tv.own.owntv.core.database.entity.ChannelEntity

/**
 * The user's playlist order in the "All" lists.
 *
 * Those lists read `ORDER BY sourceId, sortOrder, name`, which an index serves without sorting. Joining
 * `sources` to sort by the user's order instead makes SQLite sort the whole catalogue for every page. So
 * the playlists are read one after the other, each through that same index. [ids] already in number order
 * (one playlist, or an order nobody changed) keep the single query.
 */
internal fun <T : Any> pagedInPlaylistOrder(ids: List<Long>, page: (List<Long>) -> PagingSource<Int, T>): PagingSource<Int, T> =
    if (isNumberOrder(ids)) page(ids) else ConsecutivePagingSource(ids.map { page(listOf(it)) })

/** [pagedInPlaylistOrder] for a list of at most [limit] rows. */
internal suspend fun <T> listedInPlaylistOrder(ids: List<Long>, limit: Int, read: suspend (ids: List<Long>, limit: Int) -> List<T>): List<T> {
    if (isNumberOrder(ids)) return read(ids, limit)
    val out = ArrayList<T>()
    for (id in ids) {
        if (out.size >= limit) break
        out += read(listOf(id), limit - out.size)
    }
    return out
}

private fun isNumberOrder(ids: List<Long>): Boolean = ids.zipWithNext().all { (a, b) -> a <= b }

/** Rows sorted by name that carry the same name follow the playlists' order ([sourceIds]); nothing else moves. */
internal fun <T> List<T>.sameNamesInPlaylistOrder(sourceIds: List<Long>, name: (T) -> String, sourceOf: (T) -> Long): List<T> {
    if (sourceIds.size < 2) return this
    val out = ArrayList<T>(size)
    var from = 0
    while (from < size) {
        var to = from + 1
        while (to < size && name(this[to]) == name(this[from])) to++
        out += if (to - from == 1) listOf(this[from]) else subList(from, to).sortedBy { sourceIds.indexOf(sourceOf(it)) }
        from = to
    }
    return out
}

/** Channels as the provider lists them, playlist by playlist in the user's order ([sourceIds]). */
fun providerOrder(sourceIds: List<Long>): Comparator<ChannelEntity> {
    val place = sourceIds.withIndex().associate { (i, id) -> id to i }
    return compareBy({ place[it.sourceId] ?: Int.MAX_VALUE }, { it.sortOrder }, { it.name.lowercase() })
}

/** [ids] with [id] one place up or down, or null when it is not there or already at that end. */
internal fun movedPlaylist(ids: List<Long>, id: Long, up: Boolean): List<Long>? {
    val at = ids.indexOf(id)
    return moveBlock(ids, at, at, if (up) MoveKind.UP else MoveKind.DOWN)
}

/**
 * Several offset-keyed lists as one, one after the other. The first load asks every part for its size
 * (one indexed count each, as a single list does); after that a page only touches the parts it lies in.
 * A change in any part invalidates the whole.
 */
internal class ConsecutivePagingSource<T : Any>(private val parts: List<PagingSource<Int, T>>) : PagingSource<Int, T>() {
    private var sizes: IntArray? = null

    init {
        parts.forEach { it.registerInvalidatedCallback(::invalidate) }
        registerInvalidatedCallback { parts.forEach { it.invalidate() } }
    }

    override val jumpingSupported: Boolean get() = true

    override fun getRefreshKey(state: PagingState<Int, T>): Int? =
        state.anchorPosition?.let { maxOf(0, it - state.config.initialLoadSize / 2) }

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, T> {
        val counts = sizes ?: IntArray(parts.size).also { found ->
            for (i in parts.indices) {
                when (val first = parts[i].load(LoadParams.Refresh(key = 0, loadSize = 1, placeholdersEnabled = false))) {
                    is LoadResult.Page -> found[i] = first.itemsBefore + first.data.size + first.itemsAfter
                    is LoadResult.Error -> return first
                    is LoadResult.Invalid -> return LoadResult.Invalid()
                }
            }
            sizes = found
        }
        val total = counts.sum()
        val window = pageWindow(params, total)
        val rows = ArrayList<T>()
        var start = 0
        for (i in parts.indices) {
            val end = start + counts[i]
            val a = maxOf(window.first, start)
            val b = minOf(window.last + 1, end)
            if (a < b) {
                when (val page = parts[i].load(LoadParams.Append(key = a - start, loadSize = b - a, placeholdersEnabled = false))) {
                    is LoadResult.Page -> rows += page.data
                    is LoadResult.Error -> return page
                    is LoadResult.Invalid -> return LoadResult.Invalid()
                }
            }
            start = end
        }
        if (invalid) return LoadResult.Invalid()
        return pageOf(rows, window, total)
    }
}
