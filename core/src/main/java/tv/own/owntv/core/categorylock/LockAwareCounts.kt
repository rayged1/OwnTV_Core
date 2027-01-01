package tv.own.owntv.core.categorylock

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import tv.own.owntv.core.content.countItems
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.CustomCategoryCount
import tv.own.owntv.core.database.dao.CustomCategoryDao
import tv.own.owntv.core.model.MediaType

/**
 * A count that leaves out the [sealed] categories: [plain] while none is sealed, [excluding] them
 * otherwise, so a profile with no lock closed runs exactly the query it ran before locks existed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
fun <T> lockAwareCount(
    sealed: Flow<Set<Long>>,
    plain: () -> Flow<T>,
    excluding: (sealedIds: List<Long>) -> Flow<T>,
): Flow<T> = sealed.flatMapLatest { ids -> if (ids.isEmpty()) plain() else excluding(ids.toList()) }

/** The Move-to dialog's item counts per custom category, linked folders ([linked]) included, without items
 *  filed under a [sealed] category. */
fun CustomCategoryDao.lockAwareCountsByContexts(
    profileId: Long,
    type: MediaType,
    contextKeys: List<String>,
    sourceIds: List<Long>,
    sealed: Set<Long>,
    linked: Map<String, List<Long>>,
): Flow<List<CustomCategoryCount>> {
    val plain = contextKeys.filterNot { it in linked }
    val members = if (sealed.isEmpty()) observeCountsByContexts(profileId, type, plain, sourceIds)
        else observeCountsByContextsExcluding(profileId, type, plain, sourceIds, sealed.toList())
    val following = contextKeys.filter { it in linked }.map { id ->
        countItems(profileId, type, id, sourceIds, linked.getValue(id), sealed.toList()).map { listOf(CustomCategoryCount(id, it)) }
    }
    return if (following.isEmpty()) members else combine(following + members) { parts -> parts.flatMap { it } }
}

/** The channels with an archive, without those in a [sealed] category: Catch-up shows only when one is left. */
fun ChannelDao.lockAwareCatchupCount(sourceIds: List<Long>, sealed: Flow<Set<Long>>): Flow<Int> =
    lockAwareCount(sealed, { observeCatchupCount(sourceIds) }) { observeCatchupCountExcluding(sourceIds, it) }
