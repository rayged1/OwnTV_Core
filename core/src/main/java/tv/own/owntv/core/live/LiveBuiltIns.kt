package tv.own.owntv.core.live

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import tv.own.owntv.core.database.dao.ChannelDao

/**
 * Which of Live TV's two built-in lists the user keeps in the category list: All channels and
 * Catch-up. Favorites and History always stay. Both apps filter the same list with this, so the
 * Live TV categories, the guide's category list, the player's and Multiview's all agree.
 */
data class LiveBuiltIns(val showAll: Boolean = true, val showCatchup: Boolean = true) {
    fun shows(key: LiveKey): Boolean = when (key) {
        LiveKey.All -> showAll
        LiveKey.Catchup -> showCatchup
        else -> true
    }

    /**
     * These lists with All channels kept when [hasUncategorised]: a channel filed under no category is
     * listed nowhere else, so hiding All would leave it reachable only through Search.
     */
    fun keepingAllFor(hasUncategorised: Boolean): LiveBuiltIns =
        if (hasUncategorised && !showAll) copy(showAll = true) else this
}

/**
 * The built-in lists to show for the playlists [sourceIds]: the user's [chosen] ones, with All channels
 * kept while those playlists hold a channel with no category ([LiveBuiltIns.keepingAllFor]).
 */
fun shownLiveBuiltIns(chosen: Flow<LiveBuiltIns>, channelDao: ChannelDao, sourceIds: List<Long>): Flow<LiveBuiltIns> =
    combine(chosen, channelDao.observeHasUncategorised(sourceIds.ifEmpty { listOf(-1L) }).distinctUntilChanged()) { b, u ->
        b.keepingAllFor(u)
    }.distinctUntilChanged()

/**
 * Where Live TV lands when nothing else is chosen — at start, after a playlist switch, or when the
 * list it was on is hidden: All channels while the list holds it, else the first category that
 * opens without a PIN, else Favorites, which is always there.
 *
 * [items] is the category list as shown, [sealed] says which entries need a PIN first.
 */
fun <T> liveLandingKey(items: List<T>, key: (T) -> LiveKey, sealed: (T) -> Boolean): LiveKey =
    items.firstOrNull { key(it) == LiveKey.All }?.let(key)
        ?: items.firstOrNull { !sealed(it) && (key(it) is LiveKey.Folder || key(it) is LiveKey.Custom) }?.let(key)
        ?: LiveKey.Favorites
