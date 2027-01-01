package tv.own.owntv.core.player

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tv.own.owntv.core.database.dao.ProgressDao
import tv.own.owntv.core.database.entity.PlaybackProgressEntity

/**
 * Writes the resume position of the film or episode on screen, but only when it has moved since this
 * player last wrote it. The players save on a timer, and every save makes the row the newest one: a
 * film left paused on one device would win the sync over the place reached meanwhile on another.
 *
 * Compared with what was written here, never with the stored row — a sync may have moved that on.
 */
class ResumePositionSaver(private val progressDao: ProgressDao) {
    private val lock = Mutex()
    private var last: PlaybackProgressEntity? = null

    /** True when [progress] was written, false when its position is the one written last. */
    suspend fun save(progress: PlaybackProgressEntity): Boolean = lock.withLock {
        val same = last?.let {
            it.profileId == progress.profileId && it.mediaType == progress.mediaType &&
                it.itemId == progress.itemId && it.positionMs == progress.positionMs
        } == true
        if (same) return@withLock false
        progressDao.save(progress)
        last = progress // after the write: one that failed is tried again
        true
    }
}
