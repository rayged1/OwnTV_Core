package tv.own.owntv.core.download

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import tv.own.owntv.core.database.dao.MovieDao
import tv.own.owntv.core.database.dao.ProgressDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.jellyfin.isJellyfinCatalogItem
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.settings.SettingsRepository

/**
 * How a finished download starts playing, the same in both apps: where it resumes, and — for a
 * title downloaded from a Jellyfin server — which server its watched state and resume point are
 * reported to once the device is back online.
 */
class DownloadPlayback(
    private val movies: MovieDao,
    private val series: SeriesDao,
    private val progress: ProgressDao,
    private val settings: SettingsRepository,
) {
    /** [jellyfinSourceId] and [jellyfinUri] are null for anything not from a Jellyfin server. */
    data class Start(val startPositionMs: Long, val jellyfinSourceId: Long?, val jellyfinUri: String?)

    suspend fun start(profileId: Long, mediaType: MediaType, itemId: Long): Start = withContext(Dispatchers.IO) {
        val (sourceId, streamUrl) = when (mediaType) {
            MediaType.MOVIE -> movies.getById(itemId)?.let { it.sourceId to it.streamUrl }
            MediaType.EPISODE -> series.getEpisodeById(itemId)?.let { episode ->
                series.getSeriesById(episode.seriesId)?.let { it.sourceId to episode.streamUrl }
            }
            else -> null
        } ?: (null to null)
        val jellyfin = streamUrl?.takeIf(::isJellyfinCatalogItem)
        // A download has no resume question of its own: Ask resumes like Auto, Never starts at the top.
        val saved = if (settings.resumeMode.first() == SettingsRepository.ResumeMode.NEVER) null
            else progress.get(profileId, mediaType, itemId)
        Start(resumePoint(saved?.positionMs, saved?.durationMs), sourceId?.takeIf { jellyfin != null }, jellyfin)
    }

    internal companion object {
        /** A title watched to its last few percent is finished: it plays from the start again. */
        fun resumePoint(positionMs: Long?, durationMs: Long?): Long {
            val position = positionMs ?: return 0L
            val duration = durationMs ?: 0L
            return if (duration > 0 && position >= duration * 95 / 100) 0L else position.coerceAtLeast(0L)
        }
    }
}
