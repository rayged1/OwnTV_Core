package tv.own.owntv.core.database.dao

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.CustomCategoryMemberEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.model.MediaType

/**
 * Membership rows of the user's custom combined categories. Each row pins one content
 * item to a [position] inside a custom category, identified by its stable DataStore key
 * (`"custom:<uuid>"`, `CustomizeKeys.CUSTOM_PREFIX`) as [CustomCategoryMemberEntity.contextKey].
 * The table is modeled on `content_order`: membership defines the SET, while the user's manual
 * reorder WITHIN a custom category still rides the existing `content_order` rows (same contextKey —
 * the browse queries below LEFT JOIN both). See [CustomCategoryMemberEntity].
 */
@Dao
interface CustomCategoryDao {

    // --- write side (mirrors ContentOrderDao) ---

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(rows: List<CustomCategoryMemberEntity>)

    @Query("DELETE FROM custom_category_members WHERE profileId = :profileId AND mediaType = :type AND contextKey = :contextKey")
    suspend fun clearContext(profileId: Long, type: MediaType, contextKey: String)

    /** Every custom-category membership of one profile: a restore's Replace, before the backup's are put back. */
    @Query("DELETE FROM custom_category_members WHERE profileId = :profileId")
    suspend fun clearProfileMembers(profileId: Long)

    /** Context keys that actually have membership rows for this profile/section. */
    @Query("SELECT DISTINCT contextKey FROM custom_category_members WHERE profileId = :profileId AND mediaType = :type")
    fun observeContextKeys(profileId: Long, type: MediaType): Flow<List<String>>

    /** Replaces a context's entire membership in one transaction (commit point of a Move). */
    @Transaction
    suspend fun replaceContext(profileId: Long, type: MediaType, contextKey: String, rows: List<CustomCategoryMemberEntity>) {
        clearContext(profileId, type, contextKey)
        if (rows.isNotEmpty()) insertAll(rows)
    }

    /** Highest existing position for a context — append-point for "Move to…". */
    @Query("SELECT COALESCE(MAX(position), -1) FROM custom_category_members WHERE profileId = :profileId AND mediaType = :type AND contextKey = :contextKey")
    suspend fun maxPosition(profileId: Long, type: MediaType, contextKey: String): Int

    /** Appends one member atomically so two fast Move actions cannot receive the same position. */
    @Transaction
    suspend fun appendItem(profileId: Long, type: MediaType, contextKey: String, itemId: Long) {
        insertAll(
            listOf(
                CustomCategoryMemberEntity(
                    profileId = profileId,
                    mediaType = type,
                    contextKey = contextKey,
                    itemId = itemId,
                    position = maxPosition(profileId, type, contextKey) + 1,
                ),
            ),
        )
    }

    /** Does this row already exist? The dry run before a sync counts what is genuinely new. */
    @Query("SELECT EXISTS(SELECT 1 FROM custom_category_members WHERE profileId = :profileId AND mediaType = :type AND contextKey = :contextKey AND itemId = :itemId)")
    suspend fun exists(profileId: Long, type: MediaType, contextKey: String, itemId: Long): Boolean

    /** Removes ONE membership row — "Move to…" away from a custom-category origin without keeping it. */
    /** The custom categories [itemId] belongs to — a channel kept in one stays visible when its own
     *  provider folder is hidden. */
    @Query("SELECT DISTINCT contextKey FROM custom_category_members WHERE profileId = :profileId AND mediaType = :type AND itemId = :itemId")
    suspend fun contextsOf(profileId: Long, type: MediaType, itemId: Long): List<String>

    @Query("DELETE FROM custom_category_members WHERE profileId = :profileId AND mediaType = :type AND contextKey = :contextKey AND itemId = :itemId")
    suspend fun deleteItem(profileId: Long, type: MediaType, contextKey: String, itemId: Long)

    /**
     * Resolvable member counts for the active sources — the "Move to…" dialog's per-row badges.
     * A re-sync temporarily leaves stale membership ids until relinking finishes, and a profile may
     * disable/remove a source. Neither kind of row is visible in the category, so neither may inflate
     * the badge.
     */
    @Query(
        "SELECT contextKey, COUNT(*) AS count FROM custom_category_members " +
            "WHERE profileId = :profileId AND mediaType = :type AND contextKey IN (:contextKeys) AND (" +
            "(:type = 'LIVE' AND itemId IN (SELECT id FROM channels WHERE sourceId IN (:sourceIds))) OR " +
            "(:type = 'MOVIE' AND itemId IN (SELECT id FROM movies WHERE sourceId IN (:sourceIds))) OR " +
            "(:type = 'SERIES' AND itemId IN (SELECT id FROM series WHERE sourceId IN (:sourceIds)))" +
            ") GROUP BY contextKey",
    )
    fun observeCountsByContexts(
        profileId: Long,
        type: MediaType,
        contextKeys: List<String>,
        sourceIds: List<Long>,
    ): Flow<List<CustomCategoryCount>>

    /** [observeCountsByContexts] without the items filed under [excluded] (locked categories). */
    @Query(
        "SELECT contextKey, COUNT(*) AS count FROM custom_category_members " +
            "WHERE profileId = :profileId AND mediaType = :type AND contextKey IN (:contextKeys) AND (" +
            "(:type = 'LIVE' AND itemId IN (SELECT id FROM channels WHERE sourceId IN (:sourceIds) " +
            "AND (categoryId IS NULL OR categoryId NOT IN (:excluded)))) OR " +
            "(:type = 'MOVIE' AND itemId IN (SELECT id FROM movies WHERE sourceId IN (:sourceIds) " +
            "AND (categoryId IS NULL OR categoryId NOT IN (:excluded)))) OR " +
            "(:type = 'SERIES' AND itemId IN (SELECT id FROM series WHERE sourceId IN (:sourceIds) " +
            "AND (categoryId IS NULL OR categoryId NOT IN (:excluded))))" +
            ") GROUP BY contextKey",
    )
    fun observeCountsByContextsExcluding(
        profileId: Long,
        type: MediaType,
        contextKeys: List<String>,
        sourceIds: List<Long>,
        excluded: List<Long>,
    ): Flow<List<CustomCategoryCount>>

    /** Everything, for Backup & Restore / re-sync snapshotting. */
    @Query("SELECT * FROM custom_category_members")
    suspend fun getAllOnce(): List<CustomCategoryMemberEntity>

    /** Stable customization keys for every live member of one custom category. Used before delete
     *  to restore items that had been moved out of their provider folder. */
    @Query(
        "SELECT CAST(c.sourceId AS TEXT) || ':' || COALESCE(c.remoteId, c.name) " +
            "FROM custom_category_members m INNER JOIN channels c ON m.mediaType = 'LIVE' AND m.itemId = c.id " +
            "WHERE m.profileId = :profileId AND m.mediaType = 'LIVE' AND m.contextKey = :contextKey " +
            "UNION ALL " +
            "SELECT CAST(mv.sourceId AS TEXT) || ':' || COALESCE(mv.remoteId, mv.name) " +
            "FROM custom_category_members m INNER JOIN movies mv ON m.mediaType = 'MOVIE' AND m.itemId = mv.id " +
            "WHERE m.profileId = :profileId AND m.mediaType = 'MOVIE' AND m.contextKey = :contextKey " +
            "UNION ALL " +
            "SELECT CAST(s.sourceId AS TEXT) || ':' || COALESCE(s.remoteId, s.name) " +
            "FROM custom_category_members m INNER JOIN series s ON m.mediaType = 'SERIES' AND m.itemId = s.id " +
            "WHERE m.profileId = :profileId AND m.mediaType = 'SERIES' AND m.contextKey = :contextKey",
    )
    suspend fun stableItemKeys(profileId: Long, contextKey: String): List<String>

    /**
     * Membership rows tied to one source, joined to stable content keys — the per-source re-sync
     * snapshot. Mirrors [ContentOrderDao.exportRowsForSource]: without this, a resync renumbered
     * the content ids and every Move the user had made was silently lost.
     */
    @Query(
        "SELECT m.profileId AS profileId, m.mediaType AS mediaType, m.itemId AS itemId, " +
            "m.contextKey AS contextKey, m.position AS position, " +
            "COALESCE(c.sourceId, mv.sourceId, s.sourceId) AS sourceId, " +
            "COALESCE(c.remoteId, mv.remoteId, s.remoteId) AS remoteId, " +
            "COALESCE(c.name, mv.name, s.name) AS name " +
            "FROM custom_category_members m " +
            "LEFT JOIN channels c ON m.mediaType = 'LIVE' AND m.itemId = c.id " +
            "LEFT JOIN movies mv ON m.mediaType = 'MOVIE' AND m.itemId = mv.id " +
            "LEFT JOIN series s ON m.mediaType = 'SERIES' AND m.itemId = s.id " +
            "WHERE c.sourceId = :sourceId OR mv.sourceId = :sourceId OR s.sourceId = :sourceId",
    )
    suspend fun exportRowsForSource(sourceId: Long): List<CustomCategoryMemberExportRow>

    /**
     * Snapshot-scoped orphan drop (as FavoriteDao.purgeSnapshotOrphan) for many ids at once. This
     * table has no index that starts with (profileId, mediaType, itemId), so a one-row form scans all of
     * a profile's rows for every snapshot row — quadratic, and hours with tens of thousands of rows while
     * it holds the writer.
     */
    @Query(
        "DELETE FROM custom_category_members WHERE profileId = :profileId AND mediaType = :type AND itemId IN (:itemIds) AND (" +
            "(:type = 'LIVE'   AND itemId NOT IN (SELECT id FROM channels)) OR " +
            "(:type = 'MOVIE'  AND itemId NOT IN (SELECT id FROM movies))   OR " +
            "(:type = 'SERIES' AND itemId NOT IN (SELECT id FROM series))" +
            ")",
    )
    suspend fun purgeSnapshotOrphans(profileId: Long, type: MediaType, itemIds: List<Long>)

    // --- browse side: paging / count / search (mirrors the ChannelDao manual-order joins) ---

    /**
     * Paged content of a custom category in rail order. Membership defines the SET (INNER JOIN);
     * the user's manual reorder within the category rides content_order with the same contextKey
     * (LEFT JOIN, matching [ContentOrderDao]'s position semantics); items without an explicit
     * order row fall back to membership position (insertion order), or A–Z when [alpha]. A moved
     * row keeps its saved position in either order.
     */
    @Query(
            "WITH base AS (SELECT c.id AS id, c.sortOrder AS so, c.name AS nm, c.nameKey AS nk, m.position AS mp, o.position AS pos " +
            "FROM channels c INNER JOIN custom_category_members m ON m.itemId = c.id AND m.profileId = :profileId AND m.mediaType = 'LIVE' AND m.contextKey = :contextKey " +
            "LEFT JOIN content_order o ON o.itemId = c.id AND o.profileId = :profileId AND o.mediaType = 'LIVE' AND o.contextKey = :contextKey " +
            "WHERE c.sourceId IN (:sourceIds)), " +
            "slots AS (SELECT id, pos - (ROW_NUMBER() OVER (ORDER BY pos, id) - 1) AS slot, 0 AS grp, pos AS tie FROM base WHERE pos IS NOT NULL " +
            "UNION ALL SELECT id, ROW_NUMBER() OVER (ORDER BY CASE WHEN :alpha THEN nk END, mp, so, nm) - 1 AS slot, 1 AS grp, 0 AS tie FROM base WHERE pos IS NULL) " +
            "SELECT c.* FROM channels c INNER JOIN slots sl ON sl.id = c.id ORDER BY sl.slot, sl.grp, sl.tie",
    )
    fun pagingChannels(profileId: Long, contextKey: String, sourceIds: List<Long>, alpha: Boolean): PagingSource<Int, ChannelEntity>

    /** Moved rows keep their saved position; the rest follow [alpha] (A–Z) or the playlist order
     *  around them — the same rule as `placePinned` for categories. */
    @Query(
            "WITH base AS (SELECT mv.id AS id, mv.sortOrder AS so, mv.name AS nm, mv.nameKey AS nk, m.position AS mp, o.position AS pos " +
            "FROM movies mv INNER JOIN custom_category_members m ON m.itemId = mv.id AND m.profileId = :profileId AND m.mediaType = 'MOVIE' AND m.contextKey = :contextKey " +
            "LEFT JOIN content_order o ON o.itemId = mv.id AND o.profileId = :profileId AND o.mediaType = 'MOVIE' AND o.contextKey = :contextKey " +
            "WHERE mv.sourceId IN (:sourceIds)), " +
            "slots AS (SELECT id, pos - (ROW_NUMBER() OVER (ORDER BY pos, id) - 1) AS slot, 0 AS grp, pos AS tie FROM base WHERE pos IS NOT NULL " +
            "UNION ALL SELECT id, ROW_NUMBER() OVER (ORDER BY CASE WHEN :alpha THEN nk END, mp, so, nm) - 1 AS slot, 1 AS grp, 0 AS tie FROM base WHERE pos IS NULL) " +
            "SELECT mv.* FROM movies mv INNER JOIN slots sl ON sl.id = mv.id ORDER BY sl.slot, sl.grp, sl.tie",
    )
    fun pagingMovies(profileId: Long, contextKey: String, sourceIds: List<Long>, alpha: Boolean): PagingSource<Int, MovieEntity>

    /** Moved rows keep their saved position; the rest follow [alpha] (A–Z) or the playlist order
     *  around them — the same rule as `placePinned` for categories. */
    @Query(
            "WITH base AS (SELECT s.id AS id, s.sortOrder AS so, s.name AS nm, s.nameKey AS nk, m.position AS mp, o.position AS pos " +
            "FROM series s INNER JOIN custom_category_members m ON m.itemId = s.id AND m.profileId = :profileId AND m.mediaType = 'SERIES' AND m.contextKey = :contextKey " +
            "LEFT JOIN content_order o ON o.itemId = s.id AND o.profileId = :profileId AND o.mediaType = 'SERIES' AND o.contextKey = :contextKey " +
            "WHERE s.sourceId IN (:sourceIds)), " +
            "slots AS (SELECT id, pos - (ROW_NUMBER() OVER (ORDER BY pos, id) - 1) AS slot, 0 AS grp, pos AS tie FROM base WHERE pos IS NOT NULL " +
            "UNION ALL SELECT id, ROW_NUMBER() OVER (ORDER BY CASE WHEN :alpha THEN nk END, mp, so, nm) - 1 AS slot, 1 AS grp, 0 AS tie FROM base WHERE pos IS NULL) " +
            "SELECT s.* FROM series s INNER JOIN slots sl ON sl.id = s.id ORDER BY sl.slot, sl.grp, sl.tie",
    )
    fun pagingSeries(profileId: Long, contextKey: String, sourceIds: List<Long>, alpha: Boolean): PagingSource<Int, SeriesEntity>

    /** Live count of a custom category's in-scope items — the rail count badge. */
    @Query(
        "SELECT COUNT(*) FROM custom_category_members m " +
            "LEFT JOIN channels c ON m.mediaType = 'LIVE' AND m.itemId = c.id " +
            "LEFT JOIN movies mv ON m.mediaType = 'MOVIE' AND m.itemId = mv.id " +
            "LEFT JOIN series s ON m.mediaType = 'SERIES' AND m.itemId = s.id " +
            "WHERE m.profileId = :profileId AND m.mediaType = :type AND m.contextKey = :contextKey " +
            "AND COALESCE(c.sourceId, mv.sourceId, s.sourceId) IN (:sourceIds)",
    )
    fun countMembers(profileId: Long, type: MediaType, contextKey: String, sourceIds: List<Long>): Flow<Int>

    /** [countMembers] without the items filed under [excluded] (locked categories). */
    @Query(
        "SELECT COUNT(*) FROM custom_category_members m " +
            "LEFT JOIN channels c ON m.mediaType = 'LIVE' AND m.itemId = c.id " +
            "LEFT JOIN movies mv ON m.mediaType = 'MOVIE' AND m.itemId = mv.id " +
            "LEFT JOIN series s ON m.mediaType = 'SERIES' AND m.itemId = s.id " +
            "WHERE m.profileId = :profileId AND m.mediaType = :type AND m.contextKey = :contextKey " +
            "AND COALESCE(c.sourceId, mv.sourceId, s.sourceId) IN (:sourceIds) " +
            "AND (COALESCE(c.categoryId, mv.categoryId, s.categoryId) IS NULL " +
            "OR COALESCE(c.categoryId, mv.categoryId, s.categoryId) NOT IN (:excluded))",
    )
    fun countMembersExcluding(profileId: Long, type: MediaType, contextKey: String, sourceIds: List<Long>, excluded: List<Long>): Flow<Int>

    /** Content ids in one custom category. The Guide already holds its bounded channel window in
     *  memory, so this small projection lets it apply a custom-category filter without another
     *  content-table load. */
    @Query("SELECT itemId FROM custom_category_members WHERE profileId = :profileId AND mediaType = :type AND contextKey = :contextKey")
    suspend fun itemIds(profileId: Long, type: MediaType, contextKey: String): List<Long>

    /** Bounded snapshot of a custom category in rail order — the Move session's in-memory reorder. Moved rows keep their saved position; the rest follow
     *  [alpha] (A–Z) or the playlist order around them. */
    @Query(
            "WITH base AS (SELECT c.id AS id, c.sortOrder AS so, c.name AS nm, c.nameKey AS nk, m.position AS mp, o.position AS pos " +
            "FROM channels c INNER JOIN custom_category_members m ON m.itemId = c.id AND m.profileId = :profileId AND m.mediaType = 'LIVE' AND m.contextKey = :contextKey " +
            "LEFT JOIN content_order o ON o.itemId = c.id AND o.profileId = :profileId AND o.mediaType = 'LIVE' AND o.contextKey = :contextKey " +
            "WHERE c.sourceId IN (:sourceIds)), " +
            "slots AS (SELECT id, pos - (ROW_NUMBER() OVER (ORDER BY pos, id) - 1) AS slot, 0 AS grp, pos AS tie FROM base WHERE pos IS NOT NULL " +
            "UNION ALL SELECT id, ROW_NUMBER() OVER (ORDER BY CASE WHEN :alpha THEN nk END, mp, so, nm) - 1 AS slot, 1 AS grp, 0 AS tie FROM base WHERE pos IS NULL) " +
            "SELECT c.* FROM channels c INNER JOIN slots sl ON sl.id = c.id ORDER BY sl.slot, sl.grp, sl.tie LIMIT :limit",
    )
    suspend fun snapshotChannels(profileId: Long, contextKey: String, sourceIds: List<Long>, alpha: Boolean, limit: Int): List<ChannelEntity>

    /** Moved rows keep their saved position; the rest follow [alpha] (A–Z) or the playlist order
     *  around them — the same rule as `placePinned` for categories. */
    @Query(
            "WITH base AS (SELECT mv.id AS id, mv.sortOrder AS so, mv.name AS nm, mv.nameKey AS nk, m.position AS mp, o.position AS pos " +
            "FROM movies mv INNER JOIN custom_category_members m ON m.itemId = mv.id AND m.profileId = :profileId AND m.mediaType = 'MOVIE' AND m.contextKey = :contextKey " +
            "LEFT JOIN content_order o ON o.itemId = mv.id AND o.profileId = :profileId AND o.mediaType = 'MOVIE' AND o.contextKey = :contextKey " +
            "WHERE mv.sourceId IN (:sourceIds)), " +
            "slots AS (SELECT id, pos - (ROW_NUMBER() OVER (ORDER BY pos, id) - 1) AS slot, 0 AS grp, pos AS tie FROM base WHERE pos IS NOT NULL " +
            "UNION ALL SELECT id, ROW_NUMBER() OVER (ORDER BY CASE WHEN :alpha THEN nk END, mp, so, nm) - 1 AS slot, 1 AS grp, 0 AS tie FROM base WHERE pos IS NULL) " +
            "SELECT mv.* FROM movies mv INNER JOIN slots sl ON sl.id = mv.id ORDER BY sl.slot, sl.grp, sl.tie LIMIT :limit",
    )
    suspend fun snapshotMovies(profileId: Long, contextKey: String, sourceIds: List<Long>, alpha: Boolean, limit: Int): List<MovieEntity>

    /** Moved rows keep their saved position; the rest follow [alpha] (A–Z) or the playlist order
     *  around them — the same rule as `placePinned` for categories. */
    @Query(
            "WITH base AS (SELECT s.id AS id, s.sortOrder AS so, s.name AS nm, s.nameKey AS nk, m.position AS mp, o.position AS pos " +
            "FROM series s INNER JOIN custom_category_members m ON m.itemId = s.id AND m.profileId = :profileId AND m.mediaType = 'SERIES' AND m.contextKey = :contextKey " +
            "LEFT JOIN content_order o ON o.itemId = s.id AND o.profileId = :profileId AND o.mediaType = 'SERIES' AND o.contextKey = :contextKey " +
            "WHERE s.sourceId IN (:sourceIds)), " +
            "slots AS (SELECT id, pos - (ROW_NUMBER() OVER (ORDER BY pos, id) - 1) AS slot, 0 AS grp, pos AS tie FROM base WHERE pos IS NOT NULL " +
            "UNION ALL SELECT id, ROW_NUMBER() OVER (ORDER BY CASE WHEN :alpha THEN nk END, mp, so, nm) - 1 AS slot, 1 AS grp, 0 AS tie FROM base WHERE pos IS NULL) " +
            "SELECT s.* FROM series s INNER JOIN slots sl ON sl.id = s.id ORDER BY sl.slot, sl.grp, sl.tie LIMIT :limit",
    )
    suspend fun snapshotSeries(profileId: Long, contextKey: String, sourceIds: List<Long>, alpha: Boolean, limit: Int): List<SeriesEntity>

    /** In-category search (mirrors ChannelDao.searchInCategory), for custom categories. */
    @Query(
        "SELECT c.* FROM channels c " +
            "INNER JOIN custom_category_members m ON m.itemId = c.id AND m.profileId = :profileId AND m.mediaType = 'LIVE' AND m.contextKey = :contextKey " +
            "WHERE c.sourceId IN (:sourceIds) AND c.nameKey LIKE '%' || :key || '%' " +
            "ORDER BY m.position, c.sortOrder, c.name",
    )
    fun searchChannels(key: String, profileId: Long, contextKey: String, sourceIds: List<Long>): PagingSource<Int, ChannelEntity>

    @Query(
        "SELECT mv.* FROM movies mv " +
            "INNER JOIN custom_category_members m ON m.itemId = mv.id AND m.profileId = :profileId AND m.mediaType = 'MOVIE' AND m.contextKey = :contextKey " +
            "WHERE mv.sourceId IN (:sourceIds) AND mv.nameKey LIKE '%' || :key || '%' " +
            "ORDER BY m.position, mv.sortOrder, mv.name",
    )
    fun searchMovies(key: String, profileId: Long, contextKey: String, sourceIds: List<Long>): PagingSource<Int, MovieEntity>

    @Query(
        "SELECT s.* FROM series s " +
            "INNER JOIN custom_category_members m ON m.itemId = s.id AND m.profileId = :profileId AND m.mediaType = 'SERIES' AND m.contextKey = :contextKey " +
            "WHERE s.sourceId IN (:sourceIds) AND s.nameKey LIKE '%' || :key || '%' " +
            "ORDER BY m.position, s.sortOrder, s.name",
    )
    fun searchSeries(key: String, profileId: Long, contextKey: String, sourceIds: List<Long>): PagingSource<Int, SeriesEntity>

    // --- linked provider folders: read through the functions in content/LinkedFolders.kt ---

    /**
     * The items of a custom category with linked [folders], in list order: the ones added singly first, in
     * the order they were added, then each folder's in the provider's order, folders by playlist and place.
     * An item that is both is listed once, as a single one.
     */
    @Query(CHANNEL_ORDER)
    suspend fun linkedChannels(profileId: Long, contextKey: String, sourceIds: List<Long>, folders: List<Long>): List<PlacedItem>

    @Query(MOVIE_ORDER)
    suspend fun linkedMovies(profileId: Long, contextKey: String, sourceIds: List<Long>, folders: List<Long>): List<PlacedItem>

    @Query(SERIES_ORDER)
    suspend fun linkedSeries(profileId: Long, contextKey: String, sourceIds: List<Long>, folders: List<Long>): List<PlacedItem>

    /** [linkedChannels] in A–Z order across all of them when [alpha], narrowed by name to [key] ('' = everything). */
    @Query(CHANNEL_SORTED)
    suspend fun linkedChannelsSorted(profileId: Long, contextKey: String, sourceIds: List<Long>, folders: List<Long>, key: String, alpha: Boolean): List<PlacedItem>

    /** [linkedChannelsSorted] for films; [sort] is a `SettingsRepository.SortMode` name. */
    @Query(MOVIE_SORTED)
    suspend fun linkedMoviesSorted(profileId: Long, contextKey: String, sourceIds: List<Long>, folders: List<Long>, key: String, sort: String): List<PlacedItem>

    @Query(SERIES_SORTED)
    suspend fun linkedSeriesSorted(profileId: Long, contextKey: String, sourceIds: List<Long>, folders: List<Long>, key: String, sort: String): List<PlacedItem>

    /** Never has a row: Room invalidates it when a table behind the lists above changes, which is all it is for. */
    @Query("SELECT c.id AS id, m.position AS position FROM channels c, custom_category_members m, content_order o, categories f, sources s WHERE 0")
    fun channelChanges(): PagingSource<Int, PlacedItem>

    @Query("SELECT c.id AS id, m.position AS position FROM movies c, custom_category_members m, content_order o, categories f, sources s WHERE 0")
    fun movieChanges(): PagingSource<Int, PlacedItem>

    @Query("SELECT c.id AS id, m.position AS position FROM series c, custom_category_members m, content_order o, categories f, sources s WHERE 0")
    fun seriesChanges(): PagingSource<Int, PlacedItem>

    @Query("SELECT * FROM channels WHERE id IN (:ids)")
    suspend fun channelsByIds(ids: List<Long>): List<ChannelEntity>

    @Query("SELECT * FROM movies WHERE id IN (:ids)")
    suspend fun moviesByIds(ids: List<Long>): List<MovieEntity>

    @Query("SELECT * FROM series WHERE id IN (:ids)")
    suspend fun seriesByIds(ids: List<Long>): List<SeriesEntity>

    /** How many items the provider [folders] of the playlists [sourceIds] hold. */
    @Query(
        "SELECT CASE :type " +
            "WHEN 'LIVE' THEN (SELECT COUNT(*) FROM channels WHERE categoryId IN (SELECT id FROM categories WHERE id IN (:folders) AND sourceId IN (:sourceIds))) " +
            "WHEN 'MOVIE' THEN (SELECT COUNT(*) FROM movies WHERE categoryId IN (SELECT id FROM categories WHERE id IN (:folders) AND sourceId IN (:sourceIds))) " +
            "ELSE (SELECT COUNT(*) FROM series WHERE categoryId IN (SELECT id FROM categories WHERE id IN (:folders) AND sourceId IN (:sourceIds))) END",
    )
    fun countInFolders(type: MediaType, sourceIds: List<Long>, folders: List<Long>): Flow<Int>

    @Query(
        "SELECT id FROM channels WHERE :type = 'LIVE' AND categoryId IN (:folders) " +
            "UNION ALL SELECT id FROM movies WHERE :type = 'MOVIE' AND categoryId IN (:folders) " +
            "UNION ALL SELECT id FROM series WHERE :type = 'SERIES' AND categoryId IN (:folders)",
    )
    suspend fun idsInFolders(type: MediaType, folders: List<Long>): List<Long>

    /** [stableItemKeys] for the items of provider [folders]. */
    @Query(
        "SELECT CAST(sourceId AS TEXT) || ':' || COALESCE(remoteId, name) FROM channels WHERE :type = 'LIVE' AND categoryId IN (:folders) " +
            "UNION ALL SELECT CAST(sourceId AS TEXT) || ':' || COALESCE(remoteId, name) FROM movies WHERE :type = 'MOVIE' AND categoryId IN (:folders) " +
            "UNION ALL SELECT CAST(sourceId AS TEXT) || ':' || COALESCE(remoteId, name) FROM series WHERE :type = 'SERIES' AND categoryId IN (:folders)",
    )
    suspend fun keysInFolders(type: MediaType, folders: List<Long>): List<String>
}

/** One item of a list and the position the user moved it to, if any. */
data class PlacedItem(val id: Long, val position: Int?)

// The playlist-order query names only columns of the (categoryId, sortOrder, name) index, so a large folder
// is read from that index alone. The other one also sorts and searches by name, rating or date. Manual
// positions are looked up row by row only where the category has any.
private const val CHANNEL_ORDER =
    "SELECT id, position FROM (" +
        "SELECT c.id AS id, CASE WHEN (SELECT COUNT(*) FROM content_order WHERE profileId = :profileId AND mediaType = 'LIVE' AND contextKey = :contextKey) > 0 " +
        "THEN (SELECT o.position FROM content_order o WHERE o.profileId = :profileId AND o.mediaType = 'LIVE' " +
        "AND o.contextKey = :contextKey AND o.itemId = c.id) END AS position, " +
        "0 AS linked, m.position AS a, 0 AS b, 0 AS d, 0 AS e, " +
        "c.sortOrder AS so, c.name AS nm " +
        "FROM custom_category_members m INNER JOIN channels c ON c.id = m.itemId " +
        "WHERE m.profileId = :profileId AND m.mediaType = 'LIVE' AND m.contextKey = :contextKey AND c.sourceId IN (:sourceIds) " +
        "UNION ALL " +
        "SELECT c.id AS id, CASE WHEN (SELECT COUNT(*) FROM content_order WHERE profileId = :profileId AND mediaType = 'LIVE' AND contextKey = :contextKey) > 0 " +
        "THEN (SELECT o.position FROM content_order o WHERE o.profileId = :profileId AND o.mediaType = 'LIVE' " +
        "AND o.contextKey = :contextKey AND o.itemId = c.id) END AS position, " +
        "1 AS linked, s.sortOrder AS a, s.createdAt AS b, f.sortOrder AS d, f.id AS e, " +
        "c.sortOrder AS so, c.name AS nm " +
        "FROM categories f INNER JOIN sources s ON s.id = f.sourceId INNER JOIN channels c ON c.categoryId = f.id " +
        "WHERE f.id IN (:folders) AND f.sourceId IN (:sourceIds) " +
        "AND c.id NOT IN (SELECT itemId FROM custom_category_members WHERE profileId = :profileId AND mediaType = 'LIVE' AND contextKey = :contextKey)" +
        ") ORDER BY linked, a, b, d, e, so, nm, id"

private const val CHANNEL_SORTED =
    "SELECT id, position FROM (" +
        "SELECT c.id AS id, CASE WHEN (SELECT COUNT(*) FROM content_order WHERE profileId = :profileId AND mediaType = 'LIVE' AND contextKey = :contextKey) > 0 " +
        "THEN (SELECT o.position FROM content_order o WHERE o.profileId = :profileId AND o.mediaType = 'LIVE' " +
        "AND o.contextKey = :contextKey AND o.itemId = c.id) END AS position, " +
        "0 AS linked, m.position AS a, 0 AS b, 0 AS d, 0 AS e, " +
        "c.sortOrder AS so, c.name AS nm, CASE WHEN :alpha THEN c.nameKey END AS nk " +
        "FROM custom_category_members m INNER JOIN channels c ON c.id = m.itemId " +
        "WHERE m.profileId = :profileId AND m.mediaType = 'LIVE' AND m.contextKey = :contextKey AND c.sourceId IN (:sourceIds) AND (:key = '' OR c.nameKey LIKE '%' || :key || '%') " +
        "UNION ALL " +
        "SELECT c.id AS id, CASE WHEN (SELECT COUNT(*) FROM content_order WHERE profileId = :profileId AND mediaType = 'LIVE' AND contextKey = :contextKey) > 0 " +
        "THEN (SELECT o.position FROM content_order o WHERE o.profileId = :profileId AND o.mediaType = 'LIVE' " +
        "AND o.contextKey = :contextKey AND o.itemId = c.id) END AS position, " +
        "1 AS linked, s.sortOrder AS a, s.createdAt AS b, f.sortOrder AS d, f.id AS e, " +
        "c.sortOrder AS so, c.name AS nm, CASE WHEN :alpha THEN c.nameKey END AS nk " +
        "FROM categories f INNER JOIN sources s ON s.id = f.sourceId INNER JOIN channels c ON c.categoryId = f.id " +
        "WHERE f.id IN (:folders) AND f.sourceId IN (:sourceIds) " +
        "AND c.id NOT IN (SELECT itemId FROM custom_category_members WHERE profileId = :profileId AND mediaType = 'LIVE' AND contextKey = :contextKey) AND (:key = '' OR c.nameKey LIKE '%' || :key || '%')" +
        ") ORDER BY nk, linked, a, b, d, e, so, nm, id"

private const val MOVIE_ORDER =
    "SELECT id, position FROM (" +
        "SELECT c.id AS id, CASE WHEN (SELECT COUNT(*) FROM content_order WHERE profileId = :profileId AND mediaType = 'MOVIE' AND contextKey = :contextKey) > 0 " +
        "THEN (SELECT o.position FROM content_order o WHERE o.profileId = :profileId AND o.mediaType = 'MOVIE' " +
        "AND o.contextKey = :contextKey AND o.itemId = c.id) END AS position, " +
        "0 AS linked, m.position AS a, 0 AS b, 0 AS d, 0 AS e, " +
        "c.sortOrder AS so, c.name AS nm " +
        "FROM custom_category_members m INNER JOIN movies c ON c.id = m.itemId " +
        "WHERE m.profileId = :profileId AND m.mediaType = 'MOVIE' AND m.contextKey = :contextKey AND c.sourceId IN (:sourceIds) " +
        "UNION ALL " +
        "SELECT c.id AS id, CASE WHEN (SELECT COUNT(*) FROM content_order WHERE profileId = :profileId AND mediaType = 'MOVIE' AND contextKey = :contextKey) > 0 " +
        "THEN (SELECT o.position FROM content_order o WHERE o.profileId = :profileId AND o.mediaType = 'MOVIE' " +
        "AND o.contextKey = :contextKey AND o.itemId = c.id) END AS position, " +
        "1 AS linked, s.sortOrder AS a, s.createdAt AS b, f.sortOrder AS d, f.id AS e, " +
        "c.sortOrder AS so, c.name AS nm " +
        "FROM categories f INNER JOIN sources s ON s.id = f.sourceId INNER JOIN movies c ON c.categoryId = f.id " +
        "WHERE f.id IN (:folders) AND f.sourceId IN (:sourceIds) " +
        "AND c.id NOT IN (SELECT itemId FROM custom_category_members WHERE profileId = :profileId AND mediaType = 'MOVIE' AND contextKey = :contextKey)" +
        ") ORDER BY linked, a, b, d, e, so, nm, id"

private const val MOVIE_SORTED =
    "SELECT id, position FROM (" +
        "SELECT c.id AS id, CASE WHEN (SELECT COUNT(*) FROM content_order WHERE profileId = :profileId AND mediaType = 'MOVIE' AND contextKey = :contextKey) > 0 " +
        "THEN (SELECT o.position FROM content_order o WHERE o.profileId = :profileId AND o.mediaType = 'MOVIE' " +
        "AND o.contextKey = :contextKey AND o.itemId = c.id) END AS position, " +
        "0 AS linked, m.position AS a, 0 AS b, 0 AS d, 0 AS e, " +
        "c.sortOrder AS so, c.name AS nm, CASE WHEN :sort IN ('ALPHA', 'RATING') THEN c.nameKey END AS nk, " +
        "CASE WHEN :sort = 'RATING' THEN c.rating WHEN :sort = 'DATE_ADDED' THEN c.addedAt END AS top " +
        "FROM custom_category_members m INNER JOIN movies c ON c.id = m.itemId " +
        "WHERE m.profileId = :profileId AND m.mediaType = 'MOVIE' AND m.contextKey = :contextKey AND c.sourceId IN (:sourceIds) AND (:key = '' OR c.nameKey LIKE '%' || :key || '%') " +
        "UNION ALL " +
        "SELECT c.id AS id, CASE WHEN (SELECT COUNT(*) FROM content_order WHERE profileId = :profileId AND mediaType = 'MOVIE' AND contextKey = :contextKey) > 0 " +
        "THEN (SELECT o.position FROM content_order o WHERE o.profileId = :profileId AND o.mediaType = 'MOVIE' " +
        "AND o.contextKey = :contextKey AND o.itemId = c.id) END AS position, " +
        "1 AS linked, s.sortOrder AS a, s.createdAt AS b, f.sortOrder AS d, f.id AS e, " +
        "c.sortOrder AS so, c.name AS nm, CASE WHEN :sort IN ('ALPHA', 'RATING') THEN c.nameKey END AS nk, " +
        "CASE WHEN :sort = 'RATING' THEN c.rating WHEN :sort = 'DATE_ADDED' THEN c.addedAt END AS top " +
        "FROM categories f INNER JOIN sources s ON s.id = f.sourceId INNER JOIN movies c ON c.categoryId = f.id " +
        "WHERE f.id IN (:folders) AND f.sourceId IN (:sourceIds) " +
        "AND c.id NOT IN (SELECT itemId FROM custom_category_members WHERE profileId = :profileId AND mediaType = 'MOVIE' AND contextKey = :contextKey) AND (:key = '' OR c.nameKey LIKE '%' || :key || '%')" +
        ") ORDER BY top DESC, nk, linked, a, b, d, e, so, nm, id"

private const val SERIES_ORDER =
    "SELECT id, position FROM (" +
        "SELECT c.id AS id, CASE WHEN (SELECT COUNT(*) FROM content_order WHERE profileId = :profileId AND mediaType = 'SERIES' AND contextKey = :contextKey) > 0 " +
        "THEN (SELECT o.position FROM content_order o WHERE o.profileId = :profileId AND o.mediaType = 'SERIES' " +
        "AND o.contextKey = :contextKey AND o.itemId = c.id) END AS position, " +
        "0 AS linked, m.position AS a, 0 AS b, 0 AS d, 0 AS e, " +
        "c.sortOrder AS so, c.name AS nm " +
        "FROM custom_category_members m INNER JOIN series c ON c.id = m.itemId " +
        "WHERE m.profileId = :profileId AND m.mediaType = 'SERIES' AND m.contextKey = :contextKey AND c.sourceId IN (:sourceIds) " +
        "UNION ALL " +
        "SELECT c.id AS id, CASE WHEN (SELECT COUNT(*) FROM content_order WHERE profileId = :profileId AND mediaType = 'SERIES' AND contextKey = :contextKey) > 0 " +
        "THEN (SELECT o.position FROM content_order o WHERE o.profileId = :profileId AND o.mediaType = 'SERIES' " +
        "AND o.contextKey = :contextKey AND o.itemId = c.id) END AS position, " +
        "1 AS linked, s.sortOrder AS a, s.createdAt AS b, f.sortOrder AS d, f.id AS e, " +
        "c.sortOrder AS so, c.name AS nm " +
        "FROM categories f INNER JOIN sources s ON s.id = f.sourceId INNER JOIN series c ON c.categoryId = f.id " +
        "WHERE f.id IN (:folders) AND f.sourceId IN (:sourceIds) " +
        "AND c.id NOT IN (SELECT itemId FROM custom_category_members WHERE profileId = :profileId AND mediaType = 'SERIES' AND contextKey = :contextKey)" +
        ") ORDER BY linked, a, b, d, e, so, nm, id"

private const val SERIES_SORTED =
    "SELECT id, position FROM (" +
        "SELECT c.id AS id, CASE WHEN (SELECT COUNT(*) FROM content_order WHERE profileId = :profileId AND mediaType = 'SERIES' AND contextKey = :contextKey) > 0 " +
        "THEN (SELECT o.position FROM content_order o WHERE o.profileId = :profileId AND o.mediaType = 'SERIES' " +
        "AND o.contextKey = :contextKey AND o.itemId = c.id) END AS position, " +
        "0 AS linked, m.position AS a, 0 AS b, 0 AS d, 0 AS e, " +
        "c.sortOrder AS so, c.name AS nm, CASE WHEN :sort IN ('ALPHA', 'RATING') THEN c.nameKey END AS nk, " +
        "CASE WHEN :sort = 'RATING' THEN c.rating WHEN :sort = 'DATE_ADDED' THEN c.addedAt END AS top " +
        "FROM custom_category_members m INNER JOIN series c ON c.id = m.itemId " +
        "WHERE m.profileId = :profileId AND m.mediaType = 'SERIES' AND m.contextKey = :contextKey AND c.sourceId IN (:sourceIds) AND (:key = '' OR c.nameKey LIKE '%' || :key || '%') " +
        "UNION ALL " +
        "SELECT c.id AS id, CASE WHEN (SELECT COUNT(*) FROM content_order WHERE profileId = :profileId AND mediaType = 'SERIES' AND contextKey = :contextKey) > 0 " +
        "THEN (SELECT o.position FROM content_order o WHERE o.profileId = :profileId AND o.mediaType = 'SERIES' " +
        "AND o.contextKey = :contextKey AND o.itemId = c.id) END AS position, " +
        "1 AS linked, s.sortOrder AS a, s.createdAt AS b, f.sortOrder AS d, f.id AS e, " +
        "c.sortOrder AS so, c.name AS nm, CASE WHEN :sort IN ('ALPHA', 'RATING') THEN c.nameKey END AS nk, " +
        "CASE WHEN :sort = 'RATING' THEN c.rating WHEN :sort = 'DATE_ADDED' THEN c.addedAt END AS top " +
        "FROM categories f INNER JOIN sources s ON s.id = f.sourceId INNER JOIN series c ON c.categoryId = f.id " +
        "WHERE f.id IN (:folders) AND f.sourceId IN (:sourceIds) " +
        "AND c.id NOT IN (SELECT itemId FROM custom_category_members WHERE profileId = :profileId AND mediaType = 'SERIES' AND contextKey = :contextKey) AND (:key = '' OR c.nameKey LIKE '%' || :key || '%')" +
        ") ORDER BY top DESC, nk, linked, a, b, d, e, so, nm, id"

/**
 * One membership row joined to its content row's stable identity, for the per-source re-sync
 * snapshot ([CustomCategoryDao.exportRowsForSource]). Mirrors [ContentOrderExportRow]; the shape is
 * identical because the table is modeled on content_order.
 */
/** One custom category's member count, for the Move to… dialog badges. */
data class CustomCategoryCount(val contextKey: String, val count: Int)

data class CustomCategoryMemberExportRow(
    val profileId: Long,
    val mediaType: MediaType,
    val itemId: Long,
    val contextKey: String,
    val position: Int,
    val sourceId: Long,
    val remoteId: String?,
    val name: String?,
)
