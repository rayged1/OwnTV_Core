package tv.own.owntv.core.database.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import tv.own.owntv.core.database.entity.RecordingEntity
import tv.own.owntv.core.database.entity.RecordingRuleEntity
import tv.own.owntv.core.model.RecordingFailure
import tv.own.owntv.core.model.RecordingStatus

/**
 * Live recordings and the standing rules that create them, per profile.
 *
 * Nothing here takes part in local sync or backup — see [RecordingEntity]'s KDoc for why.
 */
@Dao
interface RecordingDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(recording: RecordingEntity): Long

    @Update
    suspend fun update(recording: RecordingEntity)

    @Delete
    suspend fun delete(recording: RecordingEntity)

    @Query("SELECT * FROM recordings WHERE id = :id")
    suspend fun getById(id: Long): RecordingEntity?

    /** Newest first — the Recordings screen groups these itself rather than asking four times. */
    @Query("SELECT * FROM recordings WHERE profileId = :profileId ORDER BY startMs DESC")
    fun observeForProfile(profileId: Long): Flow<List<RecordingEntity>>

    /** What the pill and the REC indicator watch. */
    @Query("SELECT * FROM recordings WHERE status = 'RECORDING' ORDER BY startMs ASC")
    fun observeRunning(): Flow<List<RecordingEntity>>

    /**
     * The same rows, read once.
     *
     * After a crash or a battery death this is a **lie** — nothing is being written, the process that
     * was doing it is gone — and it is how [tv.own.owntv.core.recording.RecordingEngine] finds a DASH
     * recording whose two halves were captured but never put together.
     */
    @Query("SELECT * FROM recordings WHERE status = 'RECORDING' ORDER BY startMs ASC")
    suspend fun running(): List<RecordingEntity>

    /**
     * Everything still to come, soonest first — what the scheduler re-arms from, including after a
     * reboot. Deliberately across every profile: an alarm is a device-wide thing, and a recording
     * scheduled by one profile still has to fire when another is signed in.
     */
    @Query("SELECT * FROM recordings WHERE status = 'SCHEDULED' ORDER BY startMs ASC")
    suspend fun scheduled(): List<RecordingEntity>

    /** Rows whose window has begun and not yet ended — what the recorder picks up when it starts. */
    @Query(
        "SELECT * FROM recordings WHERE status IN ('SCHEDULED', 'RECORDING') " +
            "AND startMs <= :now AND stopMs > :now ORDER BY startMs ASC",
    )
    suspend fun dueAt(now: Long): List<RecordingEntity>

    /**
     * Anything already claiming this playlist over the same window, for the clash warning shown at
     * scheduling time. Overlap is the usual half-open test: it starts before we end, and ends
     * after we start. [excludeId] keeps a row from clashing with itself when it is being edited.
     */
    @Query(
        "SELECT * FROM recordings WHERE sourceId = :sourceId AND id != :excludeId " +
            "AND status IN ('SCHEDULED', 'RECORDING') " +
            "AND startMs < :stopMs AND stopMs > :startMs ORDER BY startMs ASC",
    )
    suspend fun overlapping(sourceId: Long, startMs: Long, stopMs: Long, excludeId: Long = 0): List<RecordingEntity>

    /** The row for one programme, so pressing Record twice finds the first one instead of adding another. */
    @Query(
        "SELECT * FROM recordings WHERE profileId = :profileId AND channelId = :channelId " +
            "AND programmeStartMs = :programmeStartMs",
    )
    suspend fun forProgramme(profileId: Long, channelId: Long, programmeStartMs: Long): RecordingEntity?

    /** Every place something was recorded to, for finding temp files whose recording is over. */
    @Query("SELECT DISTINCT filePath FROM recordings WHERE filePath IS NOT NULL")
    suspend fun filePaths(): List<String>

    /** The row a file already belongs to, so that the later files of one recording are not listed twice. */
    @Query("SELECT * FROM recordings WHERE filePath = :path LIMIT 1")
    suspend fun forFile(path: String): RecordingEntity?

    @Query(
        "UPDATE recordings SET status = :status, failure = :failure, bytes = :bytes, " +
            "filePath = :filePath, startedAt = :startedAt, endedAt = :endedAt, updatedAt = :timestamp WHERE id = :id",
    )
    suspend fun updateProgress(
        id: Long,
        status: RecordingStatus,
        failure: RecordingFailure,
        bytes: Long,
        filePath: String?,
        startedAt: Long?,
        endedAt: Long?,
        timestamp: Long,
    )

    /** Move a timer to the showing's new time; details the new guide entry leaves out are kept. Zero when it has started or gone meanwhile: a running row is not moved. */
    @Query(
        "UPDATE recordings SET title = :title, description = :description, programmeStartMs = :programmeStartMs, " +
            "categories = COALESCE(:categories, categories), year = COALESCE(:year, year), " +
            "rating = COALESCE(:rating, rating), lengthMin = COALESCE(:lengthMin, lengthMin), episode = COALESCE(:episode, episode), " +
            "programmeStopMs = :programmeStopMs, startMs = :startMs, stopMs = :stopMs, streamUrl = :streamUrl, " +
            "httpHeaders = :httpHeaders, filePath = :filePath, updatedAt = :timestamp " +
            "WHERE id = :id AND status = 'SCHEDULED'",
    )
    suspend fun moveScheduled(
        id: Long,
        title: String,
        description: String?,
        categories: String?,
        year: Int?,
        rating: String?,
        lengthMin: Int?,
        episode: String?,
        programmeStartMs: Long,
        programmeStopMs: Long,
        startMs: Long,
        stopMs: Long,
        streamUrl: String,
        httpHeaders: String?,
        filePath: String?,
        timestamp: Long,
    ): Int

    /** Let a running recording go on until [stopMs], because its programme now ends later. */
    @Query(
        "UPDATE recordings SET programmeStopMs = :programmeStopMs, " +
            "categories = COALESCE(:categories, categories), year = COALESCE(:year, year), " +
            "rating = COALESCE(:rating, rating), lengthMin = COALESCE(:lengthMin, lengthMin), episode = COALESCE(:episode, episode), " +
            "stopMs = MAX(stopMs, :stopMs), updatedAt = :timestamp " +
            "WHERE id = :id AND status = 'RECORDING'",
    )
    suspend fun extendRunning(
        id: Long, programmeStopMs: Long, stopMs: Long,
        categories: String?, year: Int?, rating: String?, lengthMin: Int?, episode: String?,
        timestamp: Long,
    )

    // --- Series rules ---

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRule(rule: RecordingRuleEntity): Long

    @Delete
    suspend fun deleteRule(rule: RecordingRuleEntity)

    @Query("SELECT * FROM recording_rules WHERE profileId = :profileId ORDER BY title ASC")
    fun observeRules(profileId: Long): Flow<List<RecordingRuleEntity>>

    /** Every enabled rule, across profiles — what the guide refresh walks. */
    @Query("SELECT * FROM recording_rules WHERE enabled = 1")
    suspend fun enabledRules(): List<RecordingRuleEntity>

    @Query("SELECT * FROM recording_rules WHERE profileId = :profileId AND channelId = :channelId AND titleKey = :titleKey")
    suspend fun findRule(profileId: Long, channelId: Long, titleKey: String): RecordingRuleEntity?
}
