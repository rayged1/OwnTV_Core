package tv.own.owntv.core.jellyfin

import java.io.IOException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.database.entity.EpisodeEntity
import tv.own.owntv.core.database.entity.SeasonEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.repository.planEpisodeMerge

class JellyfinEpisodes(
    private val client: JellyfinClient,
    private val dao: SeriesDao,
    private val categories: CategoryDao,
) {
    private val catalogWrites = Mutex()

    /** The last library read whole, kept briefly so opening several shows in a row asks for it once. */
    private val libraryCache = Mutex()
    private var cachedLibrary: Triple<Long, Long, List<JellyfinItem>>? = null

    /**
     * One show's seasons and episodes, for a show being opened or one a sync found changed. Asks the
     * show's own endpoints first; some servers answer those empty, so then the show's children by
     * parent, and last the show's whole library (matched on the explicit series id).
     */
    suspend fun refresh(source: SourceEntity, show: SeriesEntity) {
        val remoteId = show.remoteId ?: return
        val session = source.jellyfinSession()
        var seasons = client.seasons(source.url, session, remoteId)
        var episodes = client.episodes(source.url, session, remoteId)
        if (seasons.isEmpty() || episodes.isEmpty()) {
            val children = client.items(source.url, session, remoteId, "Season,Episode").forJellyfinShow(remoteId)
                .ifEmpty { show.categoryId?.let { library(source, it) }?.forJellyfinShow(remoteId).orEmpty() }
            if (seasons.isEmpty()) seasons = children.filter { it.type == "Season" }
            if (episodes.isEmpty()) episodes = children.filter { it.type == "Episode" }
        }
        store(source, show, seasons, episodes)
    }

    private suspend fun library(source: SourceEntity, categoryId: Long): List<JellyfinItem> = libraryCache.withLock {
        val now = System.currentTimeMillis()
        cachedLibrary?.takeIf { it.first == categoryId && now - it.second < LIBRARY_CACHE_MS }?.let { return@withLock it.third }
        val libraryId = categories.getById(categoryId)?.takeIf { it.sourceId == source.id }?.remoteId
            ?: return@withLock emptyList()
        client.items(source.url, source.jellyfinSession(), libraryId, "Season,Episode")
            .also { cachedLibrary = Triple(categoryId, now, it) }
    }

    /** Writes one show's seasons and episodes as the server listed them. */
    internal suspend fun store(source: SourceEntity, show: SeriesEntity, seasonItems: List<JellyfinItem>, episodes: List<JellyfinItem>) {
        val seasons = seasonItems.filter { it.index != null }
        catalogWrites.withLock {
            if (episodes.isEmpty() && dao.episodeCount(show.id) > 0) return@withLock
            val stored = dao.seasons(show.id).first()
            val byRemoteId = stored.associateBy { it.remoteId }
            val rows = seasons.map {
                SeasonEntity(byRemoteId[it.id]?.id ?: 0, show.id, requireNotNull(it.index), it.name, it.id)
            }
            rows.filter { it.id == 0L }.chunked(200).forEach { dao.upsertSeasons(it) }
            rows.filter { it.id != 0L && byRemoteId[it.remoteId] != it }
                .chunked(200).forEach { dao.updateSeasons(it) }
            val storedAfterUpdate = dao.seasons(show.id).first()
            val seenSeasons = rows.mapTo(hashSetOf()) { it.remoteId }
            val seasonIds = storedAfterUpdate.filter { it.remoteId in seenSeasons }.associate { it.seasonNumber to it.id }
            val mapped = episodes.mapNotNull { item ->
                val number = item.index ?: return@mapNotNull null
                val season = item.parentIndex ?: return@mapNotNull null
                EpisodeEntity(
                    seriesId = show.id, seasonId = seasonIds[season], seasonNumber = season, episodeNumber = number,
                    name = item.name, plot = item.overview, streamUrl = jellyfinItemUri(item.id), durationSecs = item.durationSecs,
                    remoteId = item.id, airDateMs = item.airDateMs, imageUrl = client.image(source.url, item.id, "Primary", item.primaryTag),
                )
            }
            val plan = planEpisodeMerge(dao.episodesBySeriesOnce(show.id), mapped)
            plan.updates.chunked(200).forEach { dao.updateEpisodes(it) }
            plan.inserts.chunked(200).forEach { dao.upsertEpisodes(it) }
            plan.deleteIds.chunked(200).forEach { dao.deleteEpisodesByIds(it) }
            val linkedSeasons = mapped.mapTo(hashSetOf()) { it.seasonId }
            stored.filter { it.remoteId !in seenSeasons && it.id !in linkedSeasons }
                .map { it.id }.chunked(200).forEach { dao.deleteSeasonsByIds(it) }
            dao.markEpisodesSynced(show.id, System.currentTimeMillis())
        }
    }

    private companion object {
        const val LIBRARY_CACHE_MS = 10 * 60_000L
    }
}

internal fun List<JellyfinItem>.forJellyfinShow(id: String): List<JellyfinItem> =
    filter { it.seriesId.equals(id, ignoreCase = true) }

/** A Jellyfin playlist keeps its user id in `username`, its token in `password` and the sign-in's
 *  device id in `stalkerDeviceId` (the one per-source device-id column, sealed in backups). */
internal fun SourceEntity.jellyfinSession() = JellyfinClient.Session(
    username?.takeIf { it.isNotBlank() } ?: throw IOException("Jellyfin sign-in is required"),
    password?.takeIf { it.isNotBlank() } ?: throw IOException("Jellyfin sign-in is required"),
    stalkerDeviceId?.takeIf { it.isNotBlank() },
)

private const val JELLYFIN_ITEM_PREFIX = "jellyfin://item/"

internal fun jellyfinItemUri(itemId: String): String = JELLYFIN_ITEM_PREFIX + itemId

fun isJellyfinCatalogItem(url: String): Boolean = url.startsWith(JELLYFIN_ITEM_PREFIX)

internal fun jellyfinItemId(url: String): String? = url.takeIf(::isJellyfinCatalogItem)
    ?.removePrefix(JELLYFIN_ITEM_PREFIX)
    ?.takeIf { id -> id.isNotEmpty() && id.all { it.isLetterOrDigit() || it == '-' } }
