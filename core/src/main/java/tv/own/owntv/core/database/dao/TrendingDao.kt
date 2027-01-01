package tv.own.owntv.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import tv.own.owntv.core.database.entity.TRENDING_FEED
import tv.own.owntv.core.database.entity.TrendingItemEntity
import tv.own.owntv.core.database.entity.TrendingAttemptStatus
import tv.own.owntv.core.database.entity.TrendingSnapshot
import tv.own.owntv.core.database.entity.TrendingSnapshotEntity
import tv.own.owntv.core.database.entity.TrendingSnapshotStatus
import tv.own.owntv.core.metadata.TmdbList
import tv.own.owntv.core.model.MediaType

@Dao
interface TrendingDao {
    @Query("SELECT * FROM trending_snapshots WHERE sourceId = :sourceId AND feed = :feed LIMIT 1")
    suspend fun getState(sourceId: Long, feed: String = TRENDING_FEED): TrendingSnapshotEntity?

    @Query("SELECT * FROM trending_items WHERE sourceId = :sourceId AND feed = :feed ORDER BY position")
    suspend fun getItems(sourceId: Long, feed: String = TRENDING_FEED): List<TrendingItemEntity>

    @Query("SELECT * FROM trending_items WHERE sourceId IN (:sourceIds) AND feed = :feed ORDER BY sourceId, position")
    suspend fun getItemsForSources(sourceIds: List<Long>, feed: String = TRENDING_FEED): List<TrendingItemEntity>

    @Query("SELECT * FROM trending_items ORDER BY sourceId, feed, position")
    fun observeAllItems(): Flow<List<TrendingItemEntity>>

    @Query("SELECT * FROM trending_snapshots WHERE sourceId IN (:sourceIds) AND feed = :feed ORDER BY sourceId")
    fun observeStatesForSources(sourceIds: List<Long>, feed: String = TRENDING_FEED): Flow<List<TrendingSnapshotEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertState(state: TrendingSnapshotEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertItems(items: List<TrendingItemEntity>)

    @Query("DELETE FROM trending_items WHERE sourceId = :sourceId AND feed = :feed")
    suspend fun deleteItems(sourceId: Long, feed: String)

    @Query(
        "UPDATE trending_snapshots SET lastAttemptAt = :attemptAt, lastAttemptStatus = 'FAILED', " +
            "failureStage = :stage WHERE sourceId = :sourceId AND feed = :feed",
    )
    suspend fun markFailureExisting(sourceId: Long, feed: String, attemptAt: Long, stage: String): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertStateIfMissing(state: TrendingSnapshotEntity): Long

    @Transaction
    suspend fun recordFailure(stateIfMissing: TrendingSnapshotEntity, stage: String) {
        val changed = markFailureExisting(stateIfMissing.sourceId, stateIfMissing.feed, stateIfMissing.lastAttemptAt, stage)
        if (changed == 0) insertStateIfMissing(stateIfMissing)
    }

    @Transaction
    suspend fun getSnapshot(sourceId: Long, feed: String = TRENDING_FEED): TrendingSnapshot? {
        val state = getState(sourceId, feed) ?: return null
        return TrendingSnapshot(state, getItems(sourceId, feed))
    }

    /** Commit point for a successful eligible refresh; source B is never touched. */
    @Transaction
    suspend fun replaceSnapshot(state: TrendingSnapshotEntity, items: List<TrendingItemEntity>) {
        validateReplacement(state, items)
        deleteItems(state.sourceId, state.feed)
        upsertState(state)
        if (items.isNotEmpty()) insertItems(items)
    }

    /** A successful response with fewer than five matches replaces the old eligible snapshot. */
    @Transaction
    suspend fun writeBelowThreshold(state: TrendingSnapshotEntity) {
        require(state.status == TrendingSnapshotStatus.BELOW_THRESHOLD)
        require(state.itemCount == 0)
        require(state.lastAttemptStatus == TrendingAttemptStatus.BELOW_THRESHOLD)
        deleteItems(state.sourceId, state.feed)
        upsertState(state)
    }

    private fun validateReplacement(state: TrendingSnapshotEntity, items: List<TrendingItemEntity>) {
        require(state.itemCount == items.size)
        require(state.lastAttemptStatus == TrendingAttemptStatus.SUCCESS)
        val perType = MAX_ITEMS_PER_MEDIA_TYPE * if (state.feed == TmdbList.NEW.feed) 2 else 1
        require(items.size <= if (state.feed == TRENDING_FEED) MAX_TRENDING_ITEMS else 2 * perType)
        require(items.map { it.position } == items.indices.toList())
        require(items.all { it.sourceId == state.sourceId && it.feed == state.feed && it.generationId == state.generationId })
        require(items.all { it.mediaType == MediaType.MOVIE || it.mediaType == MediaType.SERIES })
        require(items.count { it.mediaType == MediaType.MOVIE } <= perType)
        require(items.count { it.mediaType == MediaType.SERIES } <= perType)
        require(
            if (state.status == TrendingSnapshotStatus.ELIGIBLE) {
                items.size >= MIN_ELIGIBLE_ITEMS
            } else {
                items.isEmpty()
            },
        )
    }

    companion object {
        const val MIN_ELIGIBLE_ITEMS = 4
        const val MAX_ITEMS_PER_MEDIA_TYPE = 10
        const val MAX_TRENDING_ITEMS = 10
    }
}
