package tv.own.owntv.core.database

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * v58 → v59, small tables only: no row of the catalogue or of the programme guide is written.
 *
 * - `sources.sortOrder`, filled so that every list of playlists stays exactly as it was (oldest first).
 * - The programme's details on `recordings`, null for what is already recorded.
 * - `trending_snapshots` and `trending_items` gain the name of the TMDB list in their keys, so a playlist
 *   can hold more than one. SQLite cannot change a primary key, so both are built again and the rows copied:
 *   they are a cache, but the next refresh can be days away and Home would miss the row until then. A row
 *   whose playlist is gone is left behind, or the foreign key would refuse the whole upgrade.
 * - Six indexes go that repeat the first column of a unique index or primary key of the same table. Each
 *   one was kept up to date by every write and served no query of its own.
 * - Favourites, history, positions, manual order and custom-category places whose channel, film or show is
 *   gone: deleting a playlist used to leave them behind, and an item's number is never given out twice, so
 *   nothing can bring them back. A downloaded film keeps its position, Downloads still resumes by it. Episodes are left alone, because a show loads those only when it is opened.
 * - Every kept subtitle counts as used today. Until now the last use was not written down, so its date is
 *   the day of the download, and the clean-up of unused ones would take subtitles that are in use.
 *   A later date stays, for a device whose clock has not been set yet.
 *
 * No transaction is opened here: Room already runs the chain inside one. Last hop, so it carries
 * [OwnTVDatabase.healSchema] (standing rule).
 */
val MIGRATION_58_59 = object : Migration(58, 59) {
    override fun migrate(connection: SQLiteConnection) {
        if (!OwnTVDatabase.hasColumn(connection, "sources", "sortOrder")) {
            connection.execSQL("ALTER TABLE `sources` ADD COLUMN `sortOrder` INTEGER NOT NULL DEFAULT 0")
        }
        connection.execSQL(
            "UPDATE `sources` SET `sortOrder` = (SELECT COUNT(*) FROM `sources` AS `other` " +
                "WHERE `other`.`createdAt` < `sources`.`createdAt` " +
                "OR (`other`.`createdAt` = `sources`.`createdAt` AND `other`.`id` < `sources`.`id`))",
        )
        for ((column, type) in RECORDING_DETAILS) {
            if (!OwnTVDatabase.hasColumn(connection, "recordings", column)) {
                connection.execSQL("ALTER TABLE `recordings` ADD COLUMN `$column` $type")
            }
        }
        if (!OwnTVDatabase.hasColumn(connection, "trending_snapshots", "feed")) addTrendingFeed(connection)
        REPEATED_INDEXES.forEach { connection.execSQL("DROP INDEX IF EXISTS `$it`") }
        ITEM_TABLES.forEach { connection.execSQL("DELETE FROM `$it` WHERE $ITEM_GONE") }
        connection.execSQL(
            "DELETE FROM `playback_progress` WHERE ($ITEM_GONE) AND NOT EXISTS (SELECT 1 FROM `downloads` AS `d` " +
                "WHERE `d`.`profileId` = `playback_progress`.`profileId` AND `d`.`mediaType` = `playback_progress`.`mediaType` " +
                "AND `d`.`itemId` = `playback_progress`.`itemId`)",
        )
        connection.execSQL("DELETE FROM `series_sort_order` WHERE `seriesId` NOT IN (SELECT `id` FROM `series`)")
        connection.execSQL("UPDATE `subtitle_cache` SET `lastUsedAt` = MAX(`lastUsedAt`, CAST(strftime('%s', 'now') AS INTEGER) * 1000)")
        OwnTVDatabase.healSchema(connection)
    }

    private fun addTrendingFeed(connection: SQLiteConnection) {
        connection.execSQL(
            "CREATE TABLE `trending_snapshots_new` (`sourceId` INTEGER NOT NULL, `feed` TEXT NOT NULL, " +
                "`status` TEXT NOT NULL, `metadataLanguage` TEXT NOT NULL, `refreshedAt` INTEGER NOT NULL, " +
                "`candidateFetchedAt` INTEGER NOT NULL, `generationId` TEXT NOT NULL, `itemCount` INTEGER NOT NULL, " +
                "`matchedItemCount` INTEGER NOT NULL DEFAULT 0, `lastAttemptAt` INTEGER NOT NULL DEFAULT 0, " +
                "`lastAttemptStatus` TEXT NOT NULL DEFAULT 'NEVER', `failureStage` TEXT, " +
                "PRIMARY KEY(`sourceId`, `feed`), " +
                "FOREIGN KEY(`sourceId`) REFERENCES `sources`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        )
        connection.execSQL(
            "INSERT INTO `trending_snapshots_new` (`sourceId`, `feed`, $SNAPSHOT_COLUMNS) " +
                "SELECT `sourceId`, 'trending', $SNAPSHOT_COLUMNS FROM `trending_snapshots` " +
                "WHERE `sourceId` IN (SELECT `id` FROM `sources`)",
        )
        // Refers to the new parent by its present name; renaming the parent below renames it here too.
        connection.execSQL(
            "CREATE TABLE `trending_items_new` (`sourceId` INTEGER NOT NULL, `feed` TEXT NOT NULL, " +
                "`position` INTEGER NOT NULL, `tmdbId` INTEGER NOT NULL, `mediaType` TEXT NOT NULL, " +
                "`trendingRank` INTEGER NOT NULL, `providerItemId` INTEGER NOT NULL, `providerRemoteId` TEXT, " +
                "`providerStableKey` TEXT NOT NULL, `providerRawName` TEXT NOT NULL, `canonicalTitle` TEXT NOT NULL, " +
                "`providerLanguage` TEXT, `advertisedQuality` TEXT, `advertisedCapabilities` TEXT, " +
                "`localizedTitle` TEXT NOT NULL, `originalTitle` TEXT, `year` INTEGER, `overview` TEXT, " +
                "`posterPath` TEXT, `backdropPath` TEXT, `rating` REAL, `trailerKey` TEXT, " +
                "`generationId` TEXT NOT NULL, `refreshedAt` INTEGER NOT NULL, " +
                "PRIMARY KEY(`sourceId`, `feed`, `position`), " +
                "FOREIGN KEY(`sourceId`, `feed`) REFERENCES `trending_snapshots_new`(`sourceId`, `feed`) " +
                "ON UPDATE NO ACTION ON DELETE CASCADE )",
        )
        connection.execSQL(
            "INSERT INTO `trending_items_new` (`sourceId`, `feed`, $ITEM_COLUMNS) " +
                "SELECT `sourceId`, 'trending', $ITEM_COLUMNS FROM `trending_items` " +
                "WHERE `sourceId` IN (SELECT `sourceId` FROM `trending_snapshots_new`)",
        )
        // The child first: dropping the parent would empty it through the foreign key.
        connection.execSQL("DROP TABLE `trending_items`")
        connection.execSQL("DROP TABLE `trending_snapshots`")
        connection.execSQL("ALTER TABLE `trending_snapshots_new` RENAME TO `trending_snapshots`")
        connection.execSQL("ALTER TABLE `trending_items_new` RENAME TO `trending_items`")
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_trending_items_sourceId_feed_mediaType_providerItemId` " +
                "ON `trending_items` (`sourceId`, `feed`, `mediaType`, `providerItemId`)",
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_trending_items_mediaType_tmdbId` ON `trending_items` (`mediaType`, `tmdbId`)",
        )
    }
}

private val RECORDING_DETAILS = listOf(
    "categories" to "TEXT",
    "year" to "INTEGER",
    "rating" to "TEXT",
    "lengthMin" to "INTEGER",
    "episode" to "TEXT",
)

private const val SNAPSHOT_COLUMNS =
    "`status`, `metadataLanguage`, `refreshedAt`, `candidateFetchedAt`, `generationId`, `itemCount`, " +
        "`matchedItemCount`, `lastAttemptAt`, `lastAttemptStatus`, `failureStage`"

private const val ITEM_COLUMNS =
    "`position`, `tmdbId`, `mediaType`, `trendingRank`, `providerItemId`, `providerRemoteId`, `providerStableKey`, " +
        "`providerRawName`, `canonicalTitle`, `providerLanguage`, `advertisedQuality`, `advertisedCapabilities`, " +
        "`localizedTitle`, `originalTitle`, `year`, `overview`, `posterPath`, `backdropPath`, `rating`, `trailerKey`, " +
        "`generationId`, `refreshedAt`"

private val ITEM_TABLES = listOf("favorites", "watch_history", "content_order", "custom_category_members")

private const val ITEM_GONE =
    "(`mediaType` = 'LIVE' AND `itemId` NOT IN (SELECT `id` FROM `channels`)) OR " +
        "(`mediaType` = 'MOVIE' AND `itemId` NOT IN (SELECT `id` FROM `movies`)) OR " +
        "(`mediaType` = 'SERIES' AND `itemId` NOT IN (SELECT `id` FROM `series`))"

private val REPEATED_INDEXES = listOf(
    "index_watch_history_profileId",
    "index_playback_progress_profileId",
    "index_favorites_profileId",
    "index_playback_prefs_profileId",
    "index_content_order_profileId",
    "index_epg_channels_sourceId",
)
