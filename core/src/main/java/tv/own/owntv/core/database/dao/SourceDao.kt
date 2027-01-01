package tv.own.owntv.core.database.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import tv.own.owntv.core.content.movedPlaylist
import tv.own.owntv.core.database.entity.ProfileSourceCrossRef
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.HlsSupport

@Dao
interface SourceDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(source: SourceEntity): Long

    /** The [SourceEntity.sortOrder] that puts a new playlist after every other one. */
    @Query("SELECT COALESCE(MAX(sortOrder) + 1, 0) FROM sources")
    suspend fun nextSortOrder(): Int

    /**
     * Deletes [source] and, first, what every profile has on its items. Those rows name an item by its
     * number only, so once the playlist is gone nothing could tell any more whose they were; a playlist
     * added again gets new numbers and would not find them. Recordings and downloads are the user's files
     * and stay, a downloaded film with the position it was left at. This is housekeeping, not a wish about each item, so it leaves no tombstones: another
     * device that still has the playlist keeps its favourites through a sync.
     */
    @Transaction
    suspend fun deleteWithUserData(source: SourceEntity) {
        deleteFavoritesOf(source.id)
        deleteHistoryOf(source.id)
        deleteProgressOf(source.id)
        deleteOrderOf(source.id)
        deleteCustomMembersOf(source.id)
        deleteSeriesSortingOf(source.id)
        deleteRemindersOf(source.id)
        deleteSubtitleChoicesOf(source.id)
        deleteSubtitleTimingsOf(source.id)
        delete(source)
    }

    @Query("DELETE FROM favorites WHERE $ITEM_OF_SOURCE")
    suspend fun deleteFavoritesOf(sourceId: Long)

    @Query("DELETE FROM watch_history WHERE $ITEM_OF_SOURCE")
    suspend fun deleteHistoryOf(sourceId: Long)

    /** Not of a downloaded film or episode: the file is still played from Downloads, which resumes by the same number. */
    @Query(
        "DELETE FROM playback_progress WHERE ($ITEM_OF_SOURCE) AND NOT EXISTS (SELECT 1 FROM downloads d " +
            "WHERE d.profileId = playback_progress.profileId AND d.mediaType = playback_progress.mediaType AND d.itemId = playback_progress.itemId)",
    )
    suspend fun deleteProgressOf(sourceId: Long)

    @Query("DELETE FROM content_order WHERE $ITEM_OF_SOURCE")
    suspend fun deleteOrderOf(sourceId: Long)

    @Query("DELETE FROM custom_category_members WHERE $ITEM_OF_SOURCE")
    suspend fun deleteCustomMembersOf(sourceId: Long)

    @Query("DELETE FROM series_sort_order WHERE EXISTS (SELECT 1 FROM series s WHERE s.id = seriesId AND s.sourceId = :sourceId)")
    suspend fun deleteSeriesSortingOf(sourceId: Long)

    @Query("DELETE FROM programme_reminders WHERE EXISTS (SELECT 1 FROM channels c WHERE c.id = channelId AND c.sourceId = :sourceId)")
    suspend fun deleteRemindersOf(sourceId: Long)

    /** The files themselves stay listed under Delete subtitles, and go once unused for long enough. */
    @Query("DELETE FROM subtitle_selection WHERE $SUBTITLE_OF_SOURCE")
    suspend fun deleteSubtitleChoicesOf(sourceId: Long)

    @Query("DELETE FROM subtitle_timing WHERE $SUBTITLE_OF_SOURCE")
    suspend fun deleteSubtitleTimingsOf(sourceId: Long)

    companion object {
        /** A user row's item belongs to `:sourceId`. Looked up item by item: these tables are small, the catalogue is not. */
        private const val ITEM_OF_SOURCE =
            "(mediaType = 'LIVE' AND EXISTS (SELECT 1 FROM channels c WHERE c.id = itemId AND c.sourceId = :sourceId)) OR " +
                "(mediaType = 'MOVIE' AND EXISTS (SELECT 1 FROM movies m WHERE m.id = itemId AND m.sourceId = :sourceId)) OR " +
                "(mediaType = 'SERIES' AND EXISTS (SELECT 1 FROM series s WHERE s.id = itemId AND s.sourceId = :sourceId)) OR " +
                "(mediaType = 'EPISODE' AND EXISTS (SELECT 1 FROM episodes e JOIN series s ON s.id = e.seriesId " +
                "WHERE e.id = itemId AND s.sourceId = :sourceId))"

        /** Subtitle rows name their film or episode as `movie:<playlist>:…` / `episode:<playlist>:…`. */
        private const val SUBTITLE_OF_SOURCE =
            "contentKey GLOB 'movie:' || :sourceId || ':*' OR contentKey GLOB 'episode:' || :sourceId || ':*'"
    }

    @Query("UPDATE sources SET sortOrder = :place WHERE id = :id")
    suspend fun setSortOrder(id: Long, place: Int)

    /**
     * Moves a playlist one place up or down in the list of [among], the playlists on screen; the ones a
     * profile does not have keep their places. Every place is written anew, so equal numbers cannot stick.
     * False at either end.
     */
    @Transaction
    suspend fun move(id: Long, up: Boolean, among: List<Long>): Boolean {
        val before = getAllOnce()
        val all = before.map { it.id }
        val moved = movedPlaylist(all.filter { it in among }, id, up)?.iterator() ?: return false
        val places = before.associate { it.id to it.sortOrder }
        all.map { if (it in among) moved.next() else it }
            .forEachIndexed { place, one -> if (places[one] != place) setSortOrder(one, place) }
        return true
    }

    @Update
    suspend fun update(source: SourceEntity)

    @Query("UPDATE sources SET name = :name WHERE id = :id")
    suspend fun rename(id: Long, name: String)

    @Query("UPDATE sources SET password = NULL WHERE id = :id")
    suspend fun clearPassword(id: Long)

    @Delete
    suspend fun delete(source: SourceEntity)

    @Query("SELECT * FROM sources WHERE id = :id")
    suspend fun getById(id: Long): SourceEntity?

    @Query("SELECT * FROM sources ORDER BY sortOrder ASC, createdAt ASC, id ASC")
    fun observeAll(): Flow<List<SourceEntity>>

    @Query("UPDATE sources SET lastSyncAt = :timestamp WHERE id = :id")
    suspend fun markSynced(id: Long, timestamp: Long)

    /** The verdict from "Test HLS support", which actually requested an `.m3u8` stream. Overwrites
     *  whatever the panel merely *claimed* at the last sync. */
    @Query("UPDATE sources SET hlsSupported = :hlsSupported WHERE id = :id")
    suspend fun updateHlsSupport(id: Long, hlsSupported: HlsSupport)

    /**
     * What the panel reported about HLS at the last sync; [HlsSupport.UNKNOWN] until it has run once.
     *
     * Deliberately does NOT overwrite a stored [HlsSupport.SUPPORTED] with [HlsSupport.UNSUPPORTED]:
     * plenty of panels serve HLS without listing it in `allowed_output_formats`, so a proven "yes" from
     * the test button must survive the next sync's weaker claim.
     */
    @Query(
        "UPDATE sources SET hlsSupported = :hlsSupported WHERE id = :id " +
            "AND (:hlsSupported = 1 OR hlsSupported != 1)",
    )
    suspend fun updateHlsSupportFromSync(id: Long, hlsSupported: HlsSupport)

    /**
     * The provider's published limit, as a sync reads it — unless the limit was measured (Re-test),
     * which outranks the panel's own number: a panel that says 1 while allowing more is exactly why
     * the user measured it.
     */
    @Query("UPDATE sources SET maxConnections = :maxConnections WHERE id = :id AND maxConnectionsProbedAt <= 0")
    suspend fun updateMaxConnectionsUnlessMeasured(id: Long, maxConnections: Int)

    /** Per-playlist "Ignore connection limit" (see [SourceEntity.ignoreConnectionLimit]). */
    @Query("UPDATE sources SET ignoreConnectionLimit = :ignore WHERE id = :id")
    suspend fun updateIgnoreConnectionLimit(id: Long, ignore: Boolean)

    /** Simultaneous streams the provider allows (Xtream `user_info.max_connections`); 0 = unknown. */
    @Query("UPDATE sources SET maxConnections = :maxConnections WHERE id = :id")
    suspend fun updateMaxConnections(id: Long, maxConnections: Int)

    /** The Xtream panel's own time zone (a `TimeZone` ID), read at every sync; null = not reported. */
    @Query("UPDATE sources SET serverTimeZone = :zone WHERE id = :id")
    suspend fun updateServerTimeZone(id: Long, zone: String?)

    /**
     * Record a *measured* limit and when it was measured.
     *
     * Separate from [updateMaxConnections], which is the provider's own published number, because the
     * timestamp is what stops the measurement running again on every sync — and because a measurement
     * that concluded nothing still has to be remembered as "we looked", or it would be repeated
     * forever on exactly the playlists it cannot answer for.
     */
    @Query("UPDATE sources SET maxConnections = :maxConnections, maxConnectionsProbedAt = :probedAt WHERE id = :id")
    suspend fun updateProbedConnections(id: Long, maxConnections: Int, probedAt: Long)

    /** Per-playlist "Pre-buffer" override in seconds; `-1` follows the global setting. */
    @Query("UPDATE sources SET livePrerollSecs = :secs WHERE id = :id")
    suspend fun updateLivePreroll(id: Long, secs: Int)

    /** Per-playlist Live TV engine override (an `EnginePreference` name); `null` follows the global setting. */
    @Query("UPDATE sources SET liveEnginePreference = :preference WHERE id = :id")
    suspend fun updateLiveEnginePreference(id: Long, preference: String?)

    /** Per-playlist Live latency override (a `LiveLatency` name); `null` follows the global setting. The
     *  seconds are written alongside so a CUSTOM choice can never land without its value. */
    @Query("UPDATE sources SET liveLatencyMode = :mode, liveLatencyCustomSecs = :customSecs WHERE id = :id")
    suspend fun updateLiveLatency(id: Long, mode: String?, customSecs: Int)

    /** Per-playlist catch-up time zone (a `CatchupTimezone` name); `null` follows the global setting. The
     *  offset is written alongside so a MANUAL choice can never land without its value. */
    @Query("UPDATE sources SET catchupTimezone = :mode, catchupOffsetMin = :offsetMin WHERE id = :id")
    suspend fun updateCatchupTimezone(id: Long, mode: String?, offsetMin: Int?)

    /** Per-playlist Movies & Series engine (an `EnginePreference` name); `null` follows the global setting. */
    @Query("UPDATE sources SET vodEnginePreference = :preference WHERE id = :id")
    suspend fun updateVodEnginePreference(id: Long, preference: String?)

    /** Per-playlist "Give up after" in seconds (0 = never); `null` follows the global setting. */
    @Query("UPDATE sources SET liveTuneTimeoutSecs = :secs WHERE id = :id")
    suspend fun updateLiveTuneTimeout(id: Long, secs: Int?)

    /** Per-playlist "Clean channel names" and the user's own words to remove (`null` = none). Takes
     *  effect at the playlist's next sync, which rewrites the names it changes. */
    @Query("UPDATE sources SET cleanChannelNames = :enabled, channelNameStrip = :strip WHERE id = :id")
    suspend fun updateChannelNameCleanup(id: Long, enabled: Boolean, strip: String?)

    // --- profile <-> source links (hybrid model) ---

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun link(ref: ProfileSourceCrossRef)

    @Query(
        "SELECT s.* FROM sources s " +
            "INNER JOIN profile_source ps ON ps.sourceId = s.id " +
            "WHERE ps.profileId = :profileId ORDER BY s.sortOrder ASC, s.createdAt ASC, s.id ASC",
    )
    fun observeForProfile(profileId: Long): Flow<List<SourceEntity>>

    @Query("SELECT sourceId FROM profile_source WHERE profileId = :profileId")
    suspend fun sourceIdsForProfile(profileId: Long): List<Long>

    @Query("SELECT profileId FROM profile_source WHERE sourceId = :sourceId")
    suspend fun profileIdsForSource(sourceId: Long): List<Long>

    @Query("SELECT id FROM sources")
    suspend fun allSourceIds(): List<Long>

    @Query("SELECT * FROM sources ORDER BY sortOrder ASC, createdAt ASC, id ASC")
    suspend fun getAllOnce(): List<SourceEntity>

    @Query("SELECT * FROM profile_source")
    suspend fun allLinks(): List<ProfileSourceCrossRef>
}
