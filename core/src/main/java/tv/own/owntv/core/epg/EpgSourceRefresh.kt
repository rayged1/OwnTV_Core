package tv.own.owntv.core.epg

import kotlinx.coroutines.CancellationException
import tv.own.owntv.core.repository.EpgRepository

/**
 * Download [source]'s guide now, outside the background sync, and record how it went. Only a sync that
 * worked stamps [EpgSource.lastSyncAt]: the auto refresh goes by it, so a failed first download stamped as
 * synced left the guide empty for a whole refresh interval.
 *
 * A feed that arrived only in part is asked for once more (see [downloadGuide]). Ending without its closing
 * tag twice is how that feed is written, so it counts as synced if it brought programmes; any other break is
 * recorded as a failure, with what did arrive stored. Returns how many programmes came; throws when none did.
 */
suspend fun refreshEpgSource(
    source: EpgSource,
    epgRepository: EpgRepository,
    store: EpgSourceStore,
    onProgress: (channels: Int, programmes: Int) -> Unit = { _, _ -> },
): Int {
    val startedAt = System.currentTimeMillis()
    suspend fun download() = epgRepository.refreshUrl(source.id, source.url, source.userAgent, onProgress)
    try {
        val programmes = downloadGuide(source.url, store, retryCutFeed = true) { download() }
        store.setSynced(source.id, startedAt, null)
        return programmes
    } catch (c: CancellationException) {
        throw c
    } catch (e: EpgRepository.IncompleteGuideException) {
        if (e.unclosed && e.programmes > 0) store.setSynced(source.id, startedAt, null) else store.markError(source.id, e.message)
        if (e.programmes == 0) throw e
        return e.programmes
    } catch (e: Exception) {
        store.markError(source.id, e.message)
        throw e
    }
}

/**
 * [download] the guide at [url], taking a feed whose only fault is the missing closing tag as whole once a
 * second download ends the same way with as many programmes. That is remembered, so such a guide is then
 * downloaded once. Nothing is removed or cached for it either way. A feed broken in another way is
 * downloaded a second time only with [retryCutFeed], and otherwise thrown at once.
 */
internal suspend fun downloadGuide(
    url: String,
    store: EpgSourceStore,
    retryCutFeed: Boolean,
    download: suspend () -> Int,
): Int {
    suspend fun whole() = download().also { store.setNeverCloses(url, false) }
    val first = try {
        return whole()
    } catch (e: EpgRepository.IncompleteGuideException) {
        e
    }
    if (first.onlyUnclosed && store.neverCloses(url)) return first.programmes
    if (!first.onlyUnclosed && !retryCutFeed) throw first
    return try {
        whole()
    } catch (second: EpgRepository.IncompleteGuideException) {
        if (!first.onlyUnclosed || !second.onlyUnclosed || second.programmes != first.programmes) throw second
        store.setNeverCloses(url, true)
        second.programmes
    }
}
