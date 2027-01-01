package tv.own.owntv.core.database.dao

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import tv.own.owntv.core.catalog.withProviderCatalogMetadata
import tv.own.owntv.core.content.pagedInPlaylistOrder
import tv.own.owntv.core.database.entity.ContentHashProjection
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.nameKeyOf

/** One category's current item count for a source (re-sync delta check). */
data class CategoryItemCount(val categoryId: Long, val itemCount: Int)

@Dao
interface MovieDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAllNormalized(movies: List<MovieEntity>)

    suspend fun upsertAll(movies: List<MovieEntity>) =
        upsertAllNormalized(movies.map(MovieEntity::withProviderCatalogMetadata))

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAllNormalized(movies: List<MovieEntity>)

    suspend fun insertAll(movies: List<MovieEntity>) =
        insertAllNormalized(movies.map(MovieEntity::withProviderCatalogMetadata))

    @Update
    suspend fun updateAllNormalized(movies: List<MovieEntity>)

    suspend fun updateAll(movies: List<MovieEntity>) =
        updateAllNormalized(movies.map(MovieEntity::withProviderCatalogMetadata))

    @Query("DELETE FROM movies WHERE sourceId = :sourceId")
    suspend fun clearSource(sourceId: Long)

    @Query("SELECT * FROM movies WHERE id = :id")
    suspend fun getById(id: Long): MovieEntity?

    @Query("SELECT * FROM movies WHERE id IN (:ids)")
    suspend fun getByIds(ids: List<Long>): List<MovieEntity>

    /** Fills the fields the film list left empty with the provider's own details; a field it has is kept. */
    @Query(
        "UPDATE movies SET plot = CASE WHEN plot IS NULL OR plot = '' THEN :plot ELSE plot END, " +
            "year = COALESCE(year, :year), rating = COALESCE(rating, :rating), " +
            "durationSecs = COALESCE(durationSecs, :durationSecs), " +
            "backdropUrl = CASE WHEN backdropUrl IS NULL OR backdropUrl = '' THEN :backdropUrl ELSE backdropUrl END, " +
            "posterUrl = CASE WHEN posterUrl IS NULL OR posterUrl = '' THEN :posterUrl ELSE posterUrl END " +
            "WHERE id = :id",
    )
    suspend fun fillDetails(id: Long, plot: String?, year: Int?, rating: Double?, durationSecs: Int?, backdropUrl: String?, posterUrl: String?)

    // --- Stable-key lookups (Backup & Restore resolution: content ids change on re-sync) ---
    @Query("SELECT * FROM movies WHERE sourceId = :sourceId AND remoteId = :remoteId LIMIT 1")
    suspend fun findByRemote(sourceId: Long, remoteId: String): MovieEntity?

    @Query("SELECT * FROM movies WHERE sourceId = :sourceId AND remoteId IN (:remoteIds)")
    suspend fun findByRemoteIds(sourceId: Long, remoteIds: List<String>): List<MovieEntity>

    @Query("SELECT remoteId FROM movies WHERE sourceId = :sourceId AND remoteId IS NOT NULL")
    suspend fun remoteIdsForSource(sourceId: Long): List<String>

    @Query("SELECT remoteId, id, contentHash, sortOrder FROM movies WHERE sourceId = :sourceId AND remoteId IS NOT NULL")
    suspend fun contentHashesForSource(sourceId: Long): List<ContentHashProjection>

    /**
     * Write only the position of a row whose content did not change.
     *
     * The whole point is what it does *not* touch. Room's `@Update` writes every column and, on
     * this table's insert path, re-derives the provider-catalogue metadata from the title — all for
     * a row that is byte-identical and has merely slid down the list because the provider removed
     * something above it. One measured resync had 1,397 real changes producing 255,775 of those.
     */
    @Query("UPDATE movies SET sortOrder = :sortOrder WHERE id = :id")
    suspend fun setSortOrder(id: Long, sortOrder: Int)

    /** One transaction for the whole batch; without it each statement pays its own commit. */
    @Transaction
    suspend fun applyPositionMoves(ids: List<Long>, sortOrders: List<Int>) {
        for (i in ids.indices) setSortOrder(ids[i], sortOrders[i])
    }

    /**
     * Shift every row of this source whose position lies in a span.
     *
     * Removing two channels near the top of a 30,000-channel list moves all 30,000 below them by
     * exactly -2. That is one statement, not 30,000 writes. The caller has already proved that the
     * span contains nothing but the rows it means to move — see `collapsePositionRuns`.
     */
    @Query("UPDATE movies SET sortOrder = sortOrder + :delta WHERE sourceId = :sourceId AND sortOrder BETWEEN :fromSortOrder AND :toSortOrder")
    suspend fun shiftSortOrders(sourceId: Long, fromSortOrder: Int, toSortOrder: Int, delta: Int)

    /** Takes [PARKED_SORT_ORDER] off the rows [applyPositionRanges] parked. */
    @Query("UPDATE movies SET sortOrder = sortOrder - :parked WHERE sourceId = :sourceId AND sortOrder >= :parked / 2")
    suspend fun unparkSortOrders(sourceId: Long, parked: Int = PARKED_SORT_ORDER)

    /** Every range parks its rows (see [PARKED_SORT_ORDER]), so no range shifts a row twice. */
    @Transaction
    suspend fun applyPositionRanges(sourceId: Long, froms: List<Int>, tos: List<Int>, deltas: List<Int>) {
        for (i in froms.indices) shiftSortOrders(sourceId, froms[i], tos[i], deltas[i] + PARKED_SORT_ORDER)
        unparkSortOrders(sourceId)
    }


    @Query("DELETE FROM movies WHERE sourceId = :sourceId AND remoteId IN (:remoteIds)")
    suspend fun deleteByRemoteIds(sourceId: Long, remoteIds: List<String>)

    /** One-time cleanup of pre-stable-key M3U rows (remoteId was always NULL under clear-then-insert). */
    @Query("DELETE FROM movies WHERE sourceId = :sourceId AND remoteId IS NULL")
    suspend fun deleteNullRemoteIds(sourceId: Long)

    // --- Re-sync delta check (Stalker paged catalogs): skip categories whose item count is unchanged ---
    @Query("SELECT categoryId, COUNT(*) AS itemCount FROM movies WHERE sourceId = :sourceId AND categoryId IS NOT NULL GROUP BY categoryId")
    suspend fun countsByCategoryOnce(sourceId: Long): List<CategoryItemCount>

    @Query("SELECT remoteId FROM movies WHERE sourceId = :sourceId AND categoryId = :categoryId AND remoteId IS NOT NULL")
    suspend fun remoteIdsForCategory(sourceId: Long, categoryId: Long): List<String>

    /** Prune scope for the per-category sync fallback: rows in the categories that were fetched
     *  successfully. Rows with no category are never returned by a per-category request, so they
     *  must stay out of scope or a fallback pass would delete them all. */
    @Query("SELECT remoteId FROM movies WHERE sourceId = :sourceId AND categoryId IN (:categoryIds) AND remoteId IS NOT NULL")
    suspend fun remoteIdsInCategories(sourceId: Long, categoryIds: List<Long>): List<String>

    /** Exact name, read through the `(sourceId, nameKey)` index. */
    suspend fun findByName(sourceId: Long, name: String): MovieEntity? = findByNameByKey(sourceId, nameKeyOf(name), name)

    @Query("SELECT * FROM movies WHERE sourceId = :sourceId AND nameKey = :key AND name = :name LIMIT 1")
    suspend fun findByNameByKey(sourceId: Long, key: String, name: String): MovieEntity?

    @Query("SELECT * FROM movies WHERE categoryId = :categoryId ORDER BY sortOrder ASC, name ASC")
    fun pagingByCategory(categoryId: Long): PagingSource<Int, MovieEntity>

    @Query("SELECT * FROM movies WHERE categoryId = :categoryId ORDER BY nameKey ASC, name ASC")
    fun pagingByCategoryAlpha(categoryId: Long): PagingSource<Int, MovieEntity>

    @Query("SELECT * FROM movies WHERE sourceId IN (:sourceIds) ORDER BY nameKey ASC, name ASC")
    fun pagingAll(sourceIds: List<Long>): PagingSource<Int, MovieEntity>

    /** Playlist by playlist in the order of [sourceIds], each in its provider's own order. */
    fun pagingAllOriginal(sourceIds: List<Long>): PagingSource<Int, MovieEntity> =
        pagedInPlaylistOrder(sourceIds, ::pagingAllBySource)

    @Query("SELECT * FROM movies WHERE sourceId IN (:sourceIds) ORDER BY sourceId ASC, sortOrder ASC, name ASC")
    fun pagingAllBySource(sourceIds: List<Long>): PagingSource<Int, MovieEntity>

    // Highest provider rating first; unrated (NULL) sink to the bottom (SQLite sorts NULL last in DESC).
    // Index-served by (sourceId, rating, name) / (categoryId, rating, name) — see MIGRATION_10_11.
    @Query("SELECT * FROM movies WHERE sourceId IN (:sourceIds) ORDER BY rating DESC, name ASC")
    fun pagingAllRating(sourceIds: List<Long>): PagingSource<Int, MovieEntity>

    @Query("SELECT * FROM movies WHERE categoryId = :categoryId ORDER BY rating DESC, name ASC")
    fun pagingByCategoryRating(categoryId: Long): PagingSource<Int, MovieEntity>

    // Date added / last modification (newest first). NULLs sort lowest in SQLite, so unknown
    // dates land last and fall through to sortOrder DESC (reverse playlist order).
    @Query("SELECT * FROM movies WHERE sourceId IN (:sourceIds) ORDER BY addedAt DESC, sortOrder DESC, id DESC")
    fun pagingAllDateAdded(sourceIds: List<Long>): PagingSource<Int, MovieEntity>

    @Query("SELECT * FROM movies WHERE categoryId = :categoryId ORDER BY addedAt DESC, sortOrder DESC, id DESC")
    fun pagingByCategoryDateAdded(categoryId: Long): PagingSource<Int, MovieEntity>

    @Query("SELECT * FROM movies WHERE sourceId IN (:sourceIds) AND nameKey LIKE '%' || :key || '%' ORDER BY addedAt DESC, sortOrder DESC, id DESC")
    fun searchAllDateAdded(key: String, sourceIds: List<Long>): PagingSource<Int, MovieEntity>

    @Query("SELECT * FROM movies WHERE categoryId = :categoryId AND nameKey LIKE '%' || :key || '%' ORDER BY addedAt DESC, sortOrder DESC, id DESC")
    fun searchInCategoryDateAdded(key: String, categoryId: Long): PagingSource<Int, MovieEntity>

    // --- Manual order (Move) — see ChannelDao for the join shape. ---
    /** Moved rows keep their saved position; the rest follow [alpha] (A–Z) or the playlist order
     *  around them — the same rule as `placePinned` for categories. */
    @Query(
            "WITH base AS (SELECT m.id AS id, m.sortOrder AS so, m.name AS nm, m.nameKey AS nk, 0 AS mp, o.position AS pos " +
            "FROM movies m " +
            "LEFT JOIN content_order o ON o.itemId = m.id AND o.profileId = :profileId AND o.mediaType = 'MOVIE' AND o.contextKey = :contextKey " +
            "WHERE m.categoryId = :categoryId), " +
            "slots AS (SELECT id, pos - (ROW_NUMBER() OVER (ORDER BY pos, id) - 1) AS slot, 0 AS grp, pos AS tie FROM base WHERE pos IS NOT NULL " +
            "UNION ALL SELECT id, ROW_NUMBER() OVER (ORDER BY CASE WHEN :alpha THEN nk END, mp, so, nm) - 1 AS slot, 1 AS grp, 0 AS tie FROM base WHERE pos IS NULL) " +
            "SELECT m.* FROM movies m INNER JOIN slots sl ON sl.id = m.id ORDER BY sl.slot, sl.grp, sl.tie",
    )
    fun pagingByCategoryManual(categoryId: Long, profileId: Long, contextKey: String, alpha: Boolean): PagingSource<Int, MovieEntity>


    @Query(
        "SELECT m.* FROM movies m " +
            "INNER JOIN favorites f ON f.itemId = m.id AND f.mediaType = 'MOVIE' " +
            "LEFT JOIN content_order o ON o.itemId = m.id AND o.profileId = :profileId AND o.mediaType = 'MOVIE' AND o.contextKey = :contextKey " +
            "WHERE f.profileId = :profileId AND m.sourceId IN (:sourceIds) " +
            "ORDER BY (CASE WHEN o.position IS NULL THEN 1 ELSE 0 END), o.position, f.addedAt DESC",
    )
    fun pagingFavoritesManual(profileId: Long, contextKey: String, sourceIds: List<Long>): PagingSource<Int, MovieEntity>

    /** Moved rows keep their saved position; the rest follow [alpha] (A–Z) or the playlist order
     *  around them — the same rule as `placePinned` for categories. */
    @Query(
            "WITH base AS (SELECT m.id AS id, m.sortOrder AS so, m.name AS nm, m.nameKey AS nk, 0 AS mp, o.position AS pos " +
            "FROM movies m " +
            "LEFT JOIN content_order o ON o.itemId = m.id AND o.profileId = :profileId AND o.mediaType = 'MOVIE' AND o.contextKey = :contextKey " +
            "WHERE m.categoryId = :categoryId), " +
            "slots AS (SELECT id, pos - (ROW_NUMBER() OVER (ORDER BY pos, id) - 1) AS slot, 0 AS grp, pos AS tie FROM base WHERE pos IS NOT NULL " +
            "UNION ALL SELECT id, ROW_NUMBER() OVER (ORDER BY CASE WHEN :alpha THEN nk END, mp, so, nm) - 1 AS slot, 1 AS grp, 0 AS tie FROM base WHERE pos IS NULL) " +
            "SELECT m.* FROM movies m INNER JOIN slots sl ON sl.id = m.id ORDER BY sl.slot, sl.grp, sl.tie LIMIT :limit",
    )
    suspend fun snapshotByCategoryManual(categoryId: Long, profileId: Long, contextKey: String, alpha: Boolean, limit: Int): List<MovieEntity>

    @Query(
        "SELECT m.* FROM movies m " +
            "INNER JOIN favorites f ON f.itemId = m.id AND f.mediaType = 'MOVIE' " +
            "LEFT JOIN content_order o ON o.itemId = m.id AND o.profileId = :profileId AND o.mediaType = 'MOVIE' AND o.contextKey = :contextKey " +
            "WHERE f.profileId = :profileId AND m.sourceId IN (:sourceIds) " +
            "ORDER BY (CASE WHEN o.position IS NULL THEN 1 ELSE 0 END), o.position, f.addedAt DESC LIMIT :limit",
    )
    suspend fun snapshotFavoritesManual(profileId: Long, contextKey: String, sourceIds: List<Long>, limit: Int): List<MovieEntity>

    @Query("SELECT COUNT(*) FROM movies WHERE categoryId = :categoryId")
    fun countByCategory(categoryId: Long): Flow<Int>

    /** [countByCategory] for every category of [sourceIds] at once — the counts beside each Movies category. */
    @Query(
        "SELECT categoryId, COUNT(*) AS itemCount FROM movies " +
            "WHERE sourceId IN (:sourceIds) AND categoryId IS NOT NULL GROUP BY categoryId",
    )
    fun observeCountsByCategory(sourceIds: List<Long>): Flow<List<CategoryItemCount>>

    @Query("SELECT COUNT(*) FROM movies WHERE sourceId IN (:sourceIds)")
    fun countAll(sourceIds: List<Long>): Flow<Int>

    /** "All Movies" count with hidden categories excluded (matches the filtered ALL list). */
    @Query(
        "SELECT COUNT(*) FROM movies WHERE sourceId IN (:sourceIds) " +
            "AND (categoryId IS NULL OR categoryId NOT IN (:excludedCategoryIds))",
    )
    fun countAllExcluding(sourceIds: List<Long>, excludedCategoryIds: List<Long>): Flow<Int>

    @Query("SELECT COUNT(*) FROM movies WHERE sourceId = :sourceId")
    suspend fun countForSourceOnce(sourceId: Long): Int

    @Query("SELECT * FROM movies WHERE sourceId = :sourceId AND titleSignature = '' LIMIT :limit")
    suspend fun trendingMetadataBackfill(sourceId: Long, limit: Int): List<MovieEntity>

    @Query("SELECT COUNT(*) FROM movies WHERE sourceId = :sourceId AND titleSignature = ''")
    suspend fun trendingMetadataBackfillCount(sourceId: Long): Int

    @Query(
        "SELECT id, sourceId, categoryId, name, year, remoteId, sortOrder, canonicalTitle, " +
            "titleSignature, parsedYear, providerLanguage, qualityRank, advertisedCapabilities FROM movies " +
            "WHERE sourceId = :sourceId AND titleSignature IN (:titleSignatures) " +
            "ORDER BY sortOrder ASC, name ASC, id ASC",
    )
    suspend fun trendingExact(sourceId: Long, titleSignatures: List<String>): List<TrendingCatalogRow>

    @Query(
        "SELECT id, sourceId, categoryId, name, year, remoteId, sortOrder, canonicalTitle, " +
            "titleSignature, parsedYear, providerLanguage, qualityRank, advertisedCapabilities FROM movies " +
            "WHERE sourceId = :sourceId AND id IN " +
            "(SELECT rowid FROM movies_fts WHERE movies_fts MATCH :ftsQuery) " +
            "ORDER BY sortOrder ASC, name ASC, id ASC LIMIT :limit",
    )
    suspend fun trendingFts(sourceId: Long, ftsQuery: String, limit: Int): List<TrendingCatalogRow>

    @Query(
        "SELECT * FROM movies WHERE sourceId IN (:sourceIds) " +
            "AND id IN (SELECT rowid FROM movies_fts WHERE movies_fts MATCH :query) ORDER BY nameKey ASC, name ASC",
    )
    fun search(query: String, sourceIds: List<Long>): PagingSource<Int, MovieEntity>

    // --- Inline folder-scoped search (substring) ---
    @Query("SELECT * FROM movies WHERE sourceId IN (:sourceIds) AND nameKey LIKE '%' || :key || '%' ORDER BY nameKey ASC, name ASC")
    fun searchAll(key: String, sourceIds: List<Long>): PagingSource<Int, MovieEntity>

    @Query("SELECT * FROM movies WHERE categoryId = :categoryId AND nameKey LIKE '%' || :key || '%' ORDER BY sortOrder ASC, name ASC")
    fun searchInCategory(key: String, categoryId: Long): PagingSource<Int, MovieEntity>

    /** Bounded list for global search (across all of a profile's sources). */
    @Query("SELECT * FROM movies WHERE sourceId IN (:sourceIds) AND nameKey LIKE '%' || :key || '%' ORDER BY nameKey ASC, name ASC LIMIT :limit")
    suspend fun searchList(key: String, sourceIds: List<Long>, limit: Int): List<MovieEntity>

    /** FTS-backed bounded list for global as-you-type search: index-served prefix-token match instead
     *  of the leading-wildcard LIKE above, which scans all ~170k rows per keystroke. [ftsQuery] must be
     *  a sanitized FTS MATCH expression (see SearchViewModel.ftsQueryFor). */
    @Query(
        "SELECT * FROM movies WHERE sourceId IN (:sourceIds) " +
            "AND id IN (SELECT rowid FROM movies_fts WHERE movies_fts MATCH :ftsQuery) ORDER BY nameKey ASC, name ASC LIMIT :limit",
    )
    suspend fun searchListFts(ftsQuery: String, sourceIds: List<Long>, limit: Int): List<MovieEntity>

    @Query(
        "SELECT m.* FROM movies m INNER JOIN favorites f ON f.itemId = m.id AND f.mediaType = 'MOVIE' " +
            "WHERE f.profileId = :profileId AND m.sourceId IN (:sourceIds) AND m.nameKey LIKE '%' || :key || '%' ORDER BY f.addedAt DESC",
    )
    fun searchFavorites(key: String, profileId: Long, sourceIds: List<Long>): PagingSource<Int, MovieEntity>

    @Query(
        "SELECT m.* FROM movies m INNER JOIN watch_history h ON h.itemId = m.id AND h.mediaType = 'MOVIE' " +
            "WHERE h.profileId = :profileId AND m.sourceId IN (:sourceIds) AND m.nameKey LIKE '%' || :key || '%' ORDER BY h.watchedAt DESC",
    )
    fun searchHistory(key: String, profileId: Long, sourceIds: List<Long>): PagingSource<Int, MovieEntity>

    @Query(
        "SELECT m.* FROM movies m " +
            "INNER JOIN favorites f ON f.itemId = m.id AND f.mediaType = 'MOVIE' " +
            "WHERE f.profileId = :profileId ORDER BY f.addedAt DESC",
    )
    fun pagingFavorites(profileId: Long): PagingSource<Int, MovieEntity>

    @Query(
        "SELECT COUNT(*) FROM favorites f INNER JOIN movies m ON m.id = f.itemId " +
            "WHERE f.profileId = :profileId AND f.mediaType = 'MOVIE' AND m.sourceId IN (:sourceIds)",
    )
    fun countFavorites(profileId: Long, sourceIds: List<Long>): Flow<Int>

    /** History rail count, joined to movies so it can honor the active-playlist filter. */
    @Query(
        "SELECT COUNT(*) FROM watch_history h INNER JOIN movies m ON m.id = h.itemId " +
            "WHERE h.profileId = :profileId AND h.mediaType = 'MOVIE' AND m.sourceId IN (:sourceIds)",
    )
    fun countHistory(profileId: Long, sourceIds: List<Long>): Flow<Int>

    /** [countFavorites] without the films filed under [excluded] (locked categories). */
    @Query(
        "SELECT COUNT(*) FROM favorites f INNER JOIN movies m ON m.id = f.itemId WHERE f.profileId = :profileId " +
            "AND f.mediaType = 'MOVIE' AND m.sourceId IN (:sourceIds) AND (m.categoryId IS NULL OR m.categoryId NOT IN (:excluded))",
    )
    fun countFavoritesExcluding(profileId: Long, sourceIds: List<Long>, excluded: List<Long>): Flow<Int>

    /** [countHistory] without the films filed under [excluded] (locked categories). */
    @Query(
        "SELECT COUNT(*) FROM watch_history h INNER JOIN movies m ON m.id = h.itemId WHERE h.profileId = :profileId " +
            "AND h.mediaType = 'MOVIE' AND m.sourceId IN (:sourceIds) AND (m.categoryId IS NULL OR m.categoryId NOT IN (:excluded))",
    )
    fun countHistoryExcluding(profileId: Long, sourceIds: List<Long>, excluded: List<Long>): Flow<Int>

    @Query(
        "SELECT m.* FROM movies m " +
            "INNER JOIN watch_history h ON h.itemId = m.id AND h.mediaType = 'MOVIE' " +
            "WHERE h.profileId = :profileId AND m.sourceId IN (:sourceIds) ORDER BY h.watchedAt DESC",
    )
    fun pagingHistory(profileId: Long, sourceIds: List<Long>): PagingSource<Int, MovieEntity>

    /** Recently-watched / continue-watching row at the top of Movies. */
    @Query(
        "SELECT m.* FROM movies m " +
            "INNER JOIN watch_history h ON h.itemId = m.id AND h.mediaType = 'MOVIE' " +
            "WHERE h.profileId = :profileId ORDER BY h.watchedAt DESC LIMIT :limit",
    )
    fun recentlyWatched(profileId: Long, limit: Int): Flow<List<MovieEntity>>

    /** Search "Continue" chip: recently-watched snapshot (one-shot), scoped to the active sources. */
    @Query(
        "SELECT m.* FROM movies m " +
            "INNER JOIN watch_history h ON h.itemId = m.id AND h.mediaType = 'MOVIE' " +
            "WHERE h.profileId = :profileId AND m.sourceId IN (:sourceIds) ORDER BY h.watchedAt DESC LIMIT :limit",
    )
    suspend fun recentlyWatchedSnapshot(profileId: Long, sourceIds: List<Long>, limit: Int): List<MovieEntity>

    /** Search "Unwatched" chip: favourite movies with no watch-history row (bounded by favourites). */
    @Query(
        "SELECT m.* FROM movies m " +
            "INNER JOIN favorites f ON f.itemId = m.id AND f.mediaType = 'MOVIE' AND f.profileId = :profileId " +
            "LEFT JOIN watch_history h ON h.itemId = m.id AND h.mediaType = 'MOVIE' AND h.profileId = :profileId " +
            "WHERE m.sourceId IN (:sourceIds) AND h.itemId IS NULL ORDER BY f.addedAt DESC LIMIT :limit",
    )
    suspend fun unwatchedFavorites(profileId: Long, sourceIds: List<Long>, limit: Int): List<MovieEntity>
}
