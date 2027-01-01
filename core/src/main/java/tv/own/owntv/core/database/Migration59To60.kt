package tv.own.owntv.core.database

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * v59 → v60: seventeen more indexes go that repeat the first columns of a unique index, a primary key or a
 * longer index of the same table. Each one was kept up to date by every write and served no query of its
 * own; the longer one answers the same queries and covers the same foreign key.
 *
 * No row is written. No transaction is opened here: Room already runs the chain inside one. Last hop, so it
 * carries [OwnTVDatabase.healSchema] (standing rule).
 */
val MIGRATION_59_60 = object : Migration(59, 60) {
    override fun migrate(connection: SQLiteConnection) {
        REPEATED_INDEXES.forEach { connection.execSQL("DROP INDEX IF EXISTS `$it`") }
        OwnTVDatabase.healSchema(connection)
    }
}

private val REPEATED_INDEXES = listOf(
    "index_categories_sourceId",
    "index_categories_sourceId_mediaType",
    "index_episodes_seriesId",
    "index_content_order_profileId_mediaType_contextKey",
    "index_custom_category_members_profileId",
    "index_custom_category_members_profileId_mediaType_contextKey",
    "index_series_sort_order_profileId",
    "index_user_data_tombstones_profileId",
    "index_downloads_profileId",
    "index_recordings_profileId",
    "index_recording_rules_profileId",
    "index_catalog_backfill_sourceId",
    "index_programme_reminders_profileId",
    "index_tv_provider_programs_profileId",
    "index_subtitle_selection_profileId",
    "index_subtitle_timing_profileId",
    "index_subtitle_link_profileId",
)
