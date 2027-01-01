package tv.own.owntv.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import tv.own.owntv.core.database.entity.PlaybackPrefsEntity

/**
 * Per-item zoom / volume (and, from v44, track languages) the player remembers for one profile. The
 * audio delay moved to `playback_quirks` in v44 — lip-sync belongs to the stream, not the person. See [PlaybackPrefsEntity] for why the
 * key is the stable content key rather than a Room id (no re-sync relink needed).
 *
 * The three values are written independently — changing the zoom must not wipe a remembered volume —
 * so each has its own upsert that preserves the other columns.
 */
@Dao
interface PlaybackPrefsDao {
    @Query("SELECT * FROM playback_prefs WHERE profileId = :profileId AND contentKey = :contentKey LIMIT 1")
    suspend fun get(profileId: Long, contentKey: String): PlaybackPrefsEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: PlaybackPrefsEntity)

    /** Remember [zoomMode] (null = "follow the global default") without touching the volume. */
    @Transaction
    suspend fun setZoom(profileId: Long, contentKey: String, zoomMode: String?) {
        val existing = get(profileId, contentKey)
        if (existing == null && zoomMode == null) return
        upsert(existing?.copy(zoomMode = zoomMode, updatedAt = System.currentTimeMillis()) ?: fresh(profileId, contentKey).copy(zoomMode = zoomMode))
    }

    /** Remember [volumeBoost] (null = "follow the global default") without touching the zoom. */
    @Transaction
    suspend fun setVolume(profileId: Long, contentKey: String, volumeBoost: Int?) {
        val existing = get(profileId, contentKey)
        if (existing == null && volumeBoost == null) return
        upsert(existing?.copy(volumeBoost = volumeBoost, updatedAt = System.currentTimeMillis()) ?: fresh(profileId, contentKey).copy(volumeBoost = volumeBoost))
    }

    /** Remember the audio track's language (v44) without touching anything else. */
    @Transaction
    suspend fun setAudioLang(profileId: Long, contentKey: String, audioLang: String?) {
        val existing = get(profileId, contentKey)
        if (existing == null && audioLang == null) return
        upsert(existing?.copy(audioLang = audioLang, updatedAt = System.currentTimeMillis()) ?: fresh(profileId, contentKey).copy(audioLang = audioLang))
    }

    /** Remember the subtitle choice (v44) — a language, or `PlaybackPrefsStore.SUBTITLES_OFF`. */
    @Transaction
    suspend fun setSubtitleLang(profileId: Long, contentKey: String, subtitleLang: String?) {
        val existing = get(profileId, contentKey)
        if (existing == null && subtitleLang == null) return
        upsert(existing?.copy(subtitleLang = subtitleLang, updatedAt = System.currentTimeMillis()) ?: fresh(profileId, contentKey).copy(subtitleLang = subtitleLang))
    }

    /**
     * A new row for [contentKey], knowing its playlist. Every setter copies an existing row rather than
     * rebuilding it, so a zoom change can never clear the volume, the playlist or the track choices.
     */
    private fun fresh(profileId: Long, contentKey: String) = PlaybackPrefsEntity(
        profileId = profileId,
        contentKey = contentKey,
        sourceId = tv.own.owntv.core.player.sourceIdOfPinKey(contentKey),
    )

    /** A deleted playlist takes every profile's zoom, volume and track memory for its items with it. */
    @Query("DELETE FROM playback_prefs WHERE sourceId = :sourceId")
    suspend fun deleteBySource(sourceId: Long)

    /** Everything, for Backup & Restore. */
    @Query("SELECT * FROM playback_prefs")
    suspend fun getAllOnce(): List<PlaybackPrefsEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(rows: List<PlaybackPrefsEntity>)

    // --- The Settings escape hatches. Zoom, volume and tracks are reset independently: a user who wants
    // every film back at the default aspect has not asked to lose the levels they set on quiet ones.
    // Each clear nulls only its own column, then drops rows that no longer remember anything.

    @Query("UPDATE playback_prefs SET zoomMode = NULL WHERE profileId = :profileId")
    suspend fun clearZoomColumn(profileId: Long)

    @Query("UPDATE playback_prefs SET volumeBoost = NULL WHERE profileId = :profileId")
    suspend fun clearVolumeColumn(profileId: Long)

    @Query("UPDATE playback_prefs SET audioLang = NULL, subtitleLang = NULL WHERE profileId = :profileId")
    suspend fun clearTrackColumns(profileId: Long)

    @Query(
        "DELETE FROM playback_prefs WHERE profileId = :profileId AND zoomMode IS NULL AND volumeBoost IS NULL " +
            "AND audioLang IS NULL AND subtitleLang IS NULL",
    )
    suspend fun dropEmptyRows(profileId: Long)

    /** Forget every per-item zoom, keeping the per-item volumes. */
    @Transaction
    suspend fun clearZoom(profileId: Long) {
        clearZoomColumn(profileId)
        dropEmptyRows(profileId)
    }

    /** Forget every per-item volume, keeping the per-item zoom modes. */
    @Transaction
    suspend fun clearVolume(profileId: Long) {
        clearVolumeColumn(profileId)
        dropEmptyRows(profileId)
    }

    /** Forget every remembered audio and subtitle choice, keeping the zoom modes and volumes. */
    @Transaction
    suspend fun clearTracks(profileId: Long) {
        clearTrackColumns(profileId)
        dropEmptyRows(profileId)
    }

    /** Live counts for the Settings rows' chips ("3 saved" / "None saved"). */
    @Query("SELECT COUNT(*) FROM playback_prefs WHERE profileId = :profileId AND zoomMode IS NOT NULL")
    fun observeZoomCount(profileId: Long): Flow<Int>

    @Query("SELECT COUNT(*) FROM playback_prefs WHERE profileId = :profileId AND volumeBoost IS NOT NULL")
    fun observeVolumeCount(profileId: Long): Flow<Int>

    /** Titles and channels with a remembered audio or subtitle choice; both on one of them count once. */
    @Query("SELECT COUNT(*) FROM playback_prefs WHERE profileId = :profileId AND (audioLang IS NOT NULL OR subtitleLang IS NOT NULL)")
    fun observeTrackCount(profileId: Long): Flow<Int>
}
