package tv.own.owntv.core.metadata

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tv.own.owntv.core.database.dao.MovieDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.parser.XtreamClient

/**
 * A film's details straight from its Xtream panel, for the panels whose film list carries no plot.
 *
 * Asked once, when a film without a plot is opened, never for a whole list. What the panel gives
 * fills only the fields the list left empty and is written to the film's row, so every screen has it
 * from then on. A failed or empty answer is not asked again for a while; the page simply shows what
 * the list had, as before.
 */
class ProviderMovieDetails(
    private val sources: SourceDao,
    private val xtream: XtreamClient,
    private val movies: MovieDao,
) {
    /** One film at a time: a film opened twice in quick succession is asked about once. */
    private val lock = Mutex()
    private val asked = HashMap<Long, Long>()

    /** [movie] with the panel's details in the fields its list left empty; [movie] itself when there is nothing to add. */
    suspend fun complete(movie: MovieEntity): MovieEntity {
        if (!movie.plot.isNullOrBlank()) return movie
        val vodId = movie.remoteId ?: return movie
        val source = sources.getById(movie.sourceId)?.takeIf { it.type == SourceType.XTREAM } ?: return movie
        return lock.withLock {
            val current = movies.getById(movie.id) ?: return@withLock movie
            if (!current.plot.isNullOrBlank()) return@withLock current
            val now = System.currentTimeMillis()
            if (asked[movie.id]?.let { now - it < ASK_AGAIN_MS } == true) return@withLock current
            asked[movie.id] = now
            val info = try {
                xtream.getVodInfo(source, vodId)
            } catch (e: CancellationException) {
                asked.remove(movie.id)
                throw e
            } catch (e: Exception) {
                android.util.Log.w(TAG, "get_vod_info failed for film ${movie.id}: ${e.javaClass.simpleName}")
                return@withLock current
            }
            movies.fillDetails(current.id, info.plot, info.year, info.rating, info.durationSecs, info.backdropUrl, info.posterUrl)
            movies.getById(current.id) ?: current
        }
    }

    private companion object {
        const val TAG = "ProviderMovieDetails"
        /** A panel that had nothing, or did not answer, is asked again after this long. */
        const val ASK_AGAIN_MS = 30 * 60 * 1000L
    }
}
