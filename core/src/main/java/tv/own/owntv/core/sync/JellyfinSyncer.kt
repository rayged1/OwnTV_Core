package tv.own.owntv.core.sync

import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.coroutineScope
import tv.own.owntv.core.database.dao.MetadataDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.database.entity.MetadataMatchEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.jellyfin.JellyfinClient
import tv.own.owntv.core.jellyfin.JellyfinEpisodes
import tv.own.owntv.core.jellyfin.JellyfinItem
import tv.own.owntv.core.jellyfin.jellyfinItemUri
import tv.own.owntv.core.jellyfin.jellyfinSession
import tv.own.owntv.core.metadata.MetadataRepository
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.parser.XtCategory

internal class JellyfinSyncer(
    private val client: JellyfinClient,
    private val episodes: JellyfinEpisodes,
    private val support: SyncSupport,
    private val seriesDao: SeriesDao,
    private val metadata: MetadataDao,
) {
    suspend fun sync(source: SourceEntity, progress: SyncCounters, stats: SyncStatsCollector, types: SyncContentTypes) {
        val session = source.jellyfinSession()
        // Asked in the server's clock: the times "changed since" compares against are the server's.
        val skew = try { client.serverTime(source.url)?.minus(System.currentTimeMillis()) } catch (_: IOException) { null } ?: 0L
        val changedSince = source.lastSyncAt?.takeUnless { stats.forcePrune }?.let {
            Instant.ofEpochMilli(it + skew).minusSeconds(CHANGED_SINCE_MARGIN_S)
        }
        val libraries = client.libraries(source.url, session)
        if (types.movies) {
            syncType(
                source, session, libraries, changedSince, "Movie", "movies", MediaType.MOVIE, support.movieAdapter, stats,
                map = { item, categoryId ->
                    MovieEntity(
                        sourceId = source.id, categoryId = categoryId, name = item.name,
                        posterUrl = client.image(source.url, item.id, "Primary", item.primaryTag),
                        backdropUrl = client.image(source.url, item.id, "Backdrop", item.backdropTag),
                        year = item.year, rating = item.rating, durationSecs = item.durationSecs, plot = item.overview,
                        streamUrl = jellyfinItemUri(item.id), remoteId = item.id, addedAt = item.addedAt,
                    )
                },
                matchKey = { MetadataRepository.movieLocalKey(it) },
                matchType = "movie",
            ).also { progress.update(SyncPhase.MOVIES, it.changed.size) }
        }
        if (types.series) {
            val shows = syncType(
                source, session, libraries, changedSince, "Series", "tvshows", MediaType.SERIES, support.seriesAdapter, stats,
                map = { item, categoryId ->
                    SeriesEntity(
                        sourceId = source.id, categoryId = categoryId, name = item.name,
                        posterUrl = client.image(source.url, item.id, "Primary", item.primaryTag),
                        backdropUrl = client.image(source.url, item.id, "Backdrop", item.backdropTag),
                        year = item.year, rating = item.rating, plot = item.overview, remoteId = item.id,
                        addedAt = item.addedAt,
                    )
                },
                matchKey = { MetadataRepository.seriesLocalKey(it) },
                matchType = "tv",
            )
            val changedShows = shows.changed.mapNotNullTo(hashSetOf()) { it.remoteId?.lowercase() }
            val done = hashSetOf<String>()
            for (library in shows.libraries) {
                if (library.full) {
                    // Every season and episode of the library in one paged pass, rather than two calls a show.
                    val children = client.items(source.url, session, library.id, "Season,Episode").groupBy { it.seriesId?.lowercase() }
                    for (id in library.ids) {
                        if (!done.add(id.lowercase())) continue
                        val show = seriesDao.findSeriesByRemote(source.id, id) ?: continue
                        val own = children[id.lowercase()].orEmpty()
                        if (own.none { it.type == "Episode" }) episodes.refresh(source, show)
                        else episodes.store(source, show, own.filter { it.type == "Season" }, own.filter { it.type == "Episode" })
                        progress.update(SyncPhase.SERIES, done.size)
                    }
                } else {
                    // Added or removed episodes show up as a different count; edited ones by their save date.
                    val counts = client.items(source.url, session, library.id, "Episode", details = false)
                        .filter { it.index != null && it.parentIndex != null }
                        .groupingBy { it.seriesId?.lowercase() }.eachCount()
                    val edited = client.items(source.url, session, library.id, "Season,Episode", changedSince)
                        .mapNotNullTo(hashSetOf()) { it.seriesId?.lowercase() }
                    for (id in library.ids) {
                        val key = id.lowercase()
                        if (!done.add(key)) continue
                        val show = seriesDao.findSeriesByRemote(source.id, id) ?: continue
                        if (episodesChanged(key, changedShows, edited, counts, seriesDao.episodeCount(show.id))) {
                            episodes.refresh(source, show)
                        }
                        progress.update(SyncPhase.SERIES, done.size)
                    }
                }
            }
        }
    }

    /** One library as this pass read it: whether it was read whole, and the ids it lists. */
    private class LibraryPass(val id: String, val full: Boolean, val ids: List<String>)

    private class TypePass<T>(val changed: List<T>, val libraries: List<LibraryPass>)

    private suspend fun <T> syncType(
        source: SourceEntity,
        session: JellyfinClient.Session,
        libraries: List<JellyfinItem>,
        changedSince: Instant?,
        kind: String,
        collection: String,
        type: MediaType,
        adapter: ContentAdapter<T>,
        stats: SyncStatsCollector,
        map: (JellyfinItem, Long?) -> T,
        matchKey: (T) -> String,
        matchType: String,
    ): TypePass<T> = coroutineScope {
        val relevant = libraries.filter { it.collectionType in listOf(null, "", "mixed", "unknown", collection) }
        val remoteIdsForCategory = requireNotNull(adapter.remoteIdsForCategory)
        val knownLibraries = support.categoryIdsByRemoteId(source.id, type, relevant.map { it.id })
        val catalog = relevant.mapNotNull { library ->
            val storedCategory = knownLibraries[library.id]
            val full = changedSince == null || storedCategory == null
            val inventory = client.items(source.url, session, library.id, kind, details = full)
            if (inventory.isEmpty()) return@mapNotNull null
            val changed = if (full) inventory else {
                // Only what is new to this library (added, or moved in from another) and what the
                // server saved since the last pass — never the whole library again for one new title.
                val known = remoteIdsForCategory(source.id, requireNotNull(storedCategory)).toHashSet()
                client.items(source.url, session, library.id, kind, changedSince) +
                    client.itemsByIds(source.url, session, inventory.map { it.id }.filter { it !in known })
            }
            Triple(library, inventory, changed.associateBy { it.id })
        }
        val categories = support.refreshCategories(source, type, catalog.map { XtCategory(it.first.id, it.first.name) }, stats)
        val stored = support.asyncHashLoad(this, "Jellyfin $kind", source.id) { adapter.loadHashes(source.id) }.await()
        val seen = hashSetOf<String>()
        val changedRows = mutableListOf<T>()
        val matches = mutableListOf<MetadataMatchEntity>()
        val now = System.currentTimeMillis()
        for ((library, inventory, details) in catalog) {
            for (item in inventory) {
                if (!seen.add(item.id)) continue
                val detail = details[item.id] ?: continue
                val row = map(detail, categories.idsByRemoteId[library.id])
                changedRows += row
                val tmdb = detail.tmdbId
                val key = matchKey(row)
                matches += MetadataMatchEntity(key, matchType, tmdb, 1.0, now)
                matches += MetadataMatchEntity(MetadataRepository.maturityMatchKey(key, false), matchType, tmdb, 1.0, now)
            }
        }
        changedRows.chunked(200).forEach { SyncSupport.upsertStable(it, stored, adapter) }
        matches.chunked(200).forEach { metadata.upsertMatches(it) }
        support.pruneRemoteIds("Jellyfin $kind", source.id, seen, stats, adapter.remoteIdsForSource, adapter.deleteByRemoteIds)
        support.pruneCategories(source.id, type, categories.seenRemoteIds, "Jellyfin $kind", stats)
        TypePass(changedRows, catalog.map { (library, inventory, _) ->
            LibraryPass(library.id, changedSince == null || knownLibraries[library.id] == null, inventory.map { it.id })
        })
    }

    private companion object {
        /** Covers the second-wide `Date` header and a save landing while the last pass ran. */
        const val CHANGED_SINCE_MARGIN_S = 300L
    }
}

/**
 * Whether an unchanged-looking show still needs its episodes read again: the show itself changed,
 * an episode or season of it was saved since the last pass, or the server lists a different number
 * of episodes than are stored.
 */
internal fun episodesChanged(
    showId: String,
    changedShows: Set<String>,
    edited: Set<String>,
    serverCounts: Map<String?, Int>,
    storedCount: Int,
): Boolean = showId in changedShows || showId in edited || (serverCounts[showId] ?: 0) != storedCount
