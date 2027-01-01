package tv.own.owntv.core.database

import androidx.room.Room
import androidx.room.useWriterConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Migration58To59Test {

    private val context get() = RuntimeEnvironment.getApplication()
    private val file: File get() = context.getDatabasePath(NAME)

    @Before
    fun create() {
        file.parentFile!!.mkdirs()
        BundledSQLiteDriver().open(file.absolutePath).use { db ->
            createExportedSchema(db, 58)
            seed(db)
        }
    }

    @After
    fun delete() {
        context.deleteDatabase(NAME)
    }

    @Test
    fun `an upgraded database opens with every row kept`() {
        val before = raw { db -> KEPT.mapValues { (_, sql) -> db.rows(sql) } }
        openWithRoom()
        raw { db ->
            KEPT.forEach { (table, sql) ->
                assertTrue("$table was seeded", before.getValue(table).isNotEmpty())
                assertEquals(table, before.getValue(table), db.rows(sql))
            }
            assertEquals(emptyList<String>(), db.rows("PRAGMA foreign_key_check"))
            assertEquals(listOf("trending"), db.rows("SELECT DISTINCT feed FROM trending_snapshots"))
            assertEquals(listOf("trending"), db.rows("SELECT DISTINCT feed FROM trending_items"))
            assertEquals(listOf("-|-|-|-|-"), db.rows("SELECT categories, year, rating, lengthMin, episode FROM recordings"))
        }
    }

    @Test
    fun `playlists keep their order, oldest first and by id when made together`() {
        openWithRoom { db ->
            assertEquals(listOf(12L, 10L, 11L), db.sourceDao().getAllOnce().map { it.id })
            assertEquals(3, db.sourceDao().nextSortOrder())
        }
        raw { assertEquals(listOf("12|0", "10|1", "11|2"), it.rows("SELECT id, sortOrder FROM sources ORDER BY sortOrder")) }
    }

    @Test
    fun `a second list of the same playlist fits, and both go with the playlist`() {
        openWithRoom()
        raw { db ->
            db.execSQL("PRAGMA foreign_keys = ON")
            db.execSQL(
                "INSERT INTO trending_snapshots (sourceId, feed, status, metadataLanguage, refreshedAt, candidateFetchedAt, generationId, itemCount) " +
                    "VALUES (10, 'popular', 'ELIGIBLE', 'en-US', 1, 1, 'g2', 1)",
            )
            db.execSQL("INSERT INTO trending_items (sourceId, feed, $ITEM_COLUMNS) SELECT sourceId, 'popular', $ITEM_COLUMNS FROM trending_items WHERE sourceId = 10 AND position = 0")
            assertEquals(listOf("popular|1", "trending|2"), db.rows("SELECT feed, COUNT(*) FROM trending_items WHERE sourceId = 10 GROUP BY feed"))
            db.execSQL("DELETE FROM sources WHERE id = 10")
            assertEquals(listOf("0"), db.rows("SELECT COUNT(*) FROM trending_snapshots"))
            assertEquals(listOf("0"), db.rows("SELECT COUNT(*) FROM trending_items"))
        }
    }

    @Test
    fun `it also runs with foreign keys enforced and rows whose playlist is gone`() {
        raw { db ->
            db.execSQL(
                "INSERT INTO trending_snapshots (sourceId, status, metadataLanguage, refreshedAt, candidateFetchedAt, generationId, itemCount) " +
                    "VALUES (99, 'ELIGIBLE', 'en-US', 1, 1, 'gone', 0)",
            )
            db.execSQL("PRAGMA foreign_keys = ON")
            MIGRATION_58_59.migrate(db)
            assertEquals(listOf("10|2"), db.rows("SELECT sourceId, COUNT(*) FROM trending_items GROUP BY sourceId"))
            assertEquals(listOf("10"), db.rows("SELECT sourceId FROM trending_snapshots"))
        }
    }

    @Test
    fun `the dropped indexes are not missed, neither by a query nor by the repair`() {
        openWithRoom()
        raw { db ->
            for ((table, column) in REPEATED) {
                assertEquals(0, db.rows("PRAGMA index_list(`$table`)").count { "index_${table}_$column|" in it })
                val plan = db.rows("EXPLAIN QUERY PLAN SELECT * FROM `$table` WHERE `$column` = 1").joinToString()
                assertTrue("$table: $plan", "SEARCH" in plan && "$column=?" in plan)
            }
            assertFalse("the repair must agree with the new schema", OwnTVDatabase.healSchemaIfDrifted(db))
        }
    }

    @Test
    fun `an index lost before the upgrade is back after it`() {
        raw { db ->
            db.execSQL("DROP INDEX index_epg_channels_normName")
            db.execSQL("DROP INDEX index_channels_sourceId_nameKey")
        }
        openWithRoom()
        raw { db ->
            assertEquals(
                listOf("2"),
                db.rows("SELECT COUNT(*) FROM sqlite_master WHERE name IN ('index_epg_channels_normName', 'index_channels_sourceId_nameKey')"),
            )
        }
    }

    @Test
    fun `what deleted playlists left behind goes, a downloaded film keeps its position`() {
        raw { db ->
            listOf(
                "INSERT INTO favorites (profileId, mediaType, itemId, addedAt) VALUES (1, 'LIVE', 99, 9), (1, 'MOVIE', 99, 9), (1, 'EPISODE', 99, 9)",
                "INSERT INTO watch_history (profileId, mediaType, itemId, watchedAt) VALUES (1, 'SERIES', 99, 9)",
                "INSERT INTO playback_progress (profileId, mediaType, itemId, positionMs, durationMs, updatedAt) VALUES (1, 'MOVIE', 98, 1, 2, 9), (1, 'MOVIE', 99, 1, 2, 9)",
                "INSERT INTO downloads (id, profileId, mediaType, itemId, title, streamUrl, status, downloadedBytes, totalBytes, createdAt, updatedAt) " +
                    "VALUES (1, 1, 'MOVIE', 98, 'Kept', 'http://h/98.mp4', 'COMPLETED', 1, 1, 1, 1)",
                "INSERT INTO subtitle_cache (id, source, hearingImpaired, fileName, cachedPath, lastUsedAt) VALUES (1, 'LOCAL', 0, 'a.srt', '/a.srt', 5), (2, 'LOCAL', 0, 'b.srt', '/b.srt', 9000000000000)",
            ).forEach(db::execSQL)
        }
        val before = System.currentTimeMillis() - 1_000
        openWithRoom()
        raw { db ->
            assertEquals(listOf("EPISODE|99", "LIVE|30"), db.rows("SELECT mediaType, itemId FROM favorites ORDER BY mediaType"))
            assertEquals(listOf("40"), db.rows("SELECT itemId FROM watch_history"))
            assertEquals(listOf("40", "98"), db.rows("SELECT itemId FROM playback_progress ORDER BY itemId"))
            assertTrue("a kept subtitle counts as used now", db.rows("SELECT lastUsedAt FROM subtitle_cache WHERE id = 1").single().toLong() >= before)
            assertEquals("a date ahead of the clock stays", 9000000000000, db.rows("SELECT lastUsedAt FROM subtitle_cache WHERE id = 2").single().toLong())
        }
    }

    /** Room runs the migration and compares the result with the schema the app expects. */
    private fun openWithRoom(block: suspend (OwnTVDatabase) -> Unit = {}) {
        val db = Room.databaseBuilder(context, OwnTVDatabase::class.java, NAME)
            .addMigrations(*OwnTVDatabase.ALL_MIGRATIONS)
            .setDriver(BundledSQLiteDriver())
            .allowMainThreadQueries()
            .build()
        try {
            runBlocking {
                db.useWriterConnection { }
                block(db)
            }
        } finally {
            db.close()
        }
    }

    private fun <T> raw(block: (SQLiteConnection) -> T): T = BundledSQLiteDriver().open(file.absolutePath).use(block)

    private fun seed(db: SQLiteConnection) {
        listOf(
            "INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, createdAt) VALUES (1, 'Main', 1, 0, 0, 1)",
            source(10, 200), source(11, 200), source(12, 100),
            "INSERT INTO profile_source VALUES (1, 10), (1, 11), (1, 12)",
            "INSERT INTO recordings (id, profileId, sourceId, channelId, channelName, streamUrl, title, description, programmeStartMs, programmeStopMs, startMs, stopMs, status, failure, bytes, createdAt, updatedAt) " +
                "VALUES (5, 1, 10, 30, 'News', 'http://h/1.ts', 'Nine', 'Text', 1, 2, 0, 3, 'COMPLETED', 'NONE', 77, 1, 1)",
            "INSERT INTO trending_snapshots (sourceId, $SNAPSHOT_COLUMNS) VALUES (10, 'ELIGIBLE', 'de-DE', 5, 4, 'g1', 2, 3, 6, 'FAILED', 'details')",
            "INSERT INTO trending_items (sourceId, $ITEM_COLUMNS) VALUES " +
                "(10, 0, 900, 'MOVIE', 1, 40, 'r40', 'r40', 'Raw', 'Canon', 'DE', 'FHD', 'HDR10', 'Titel', 'Title', 2024, 'Plot', '/p', '/b', 7.5, 'yt', 'g1', 5), " +
                "(10, 1, 901, 'SERIES', 2, 50, NULL, 's', 'Raw2', 'Canon2', NULL, NULL, NULL, 'Titel2', NULL, NULL, NULL, NULL, NULL, NULL, NULL, 'g1', 5)",
            "INSERT INTO channels (id, sourceId, name, streamUrl, sortOrder, catchup, catchupDays) VALUES (30, 10, 'News', 'http://h/1.ts', 0, 0, 0)",
            "INSERT INTO movies (id, sourceId, name, streamUrl, sortOrder) VALUES (40, 10, 'Film', 'http://h/1.mp4', 0)",
            "INSERT INTO favorites (id, profileId, mediaType, itemId, addedAt) VALUES (1, 1, 'LIVE', 30, 9)",
            "INSERT INTO watch_history (id, profileId, mediaType, itemId, watchedAt) VALUES (1, 1, 'MOVIE', 40, 9)",
            "INSERT INTO playback_progress (id, profileId, mediaType, itemId, positionMs, durationMs, updatedAt) VALUES (1, 1, 'MOVIE', 40, 60, 600, 9)",
            "INSERT INTO content_order (id, profileId, mediaType, contextKey, itemId, position) VALUES (1, 1, 'LIVE', '__fav__', 30, 0)",
            "INSERT INTO playback_prefs (profileId, contentKey, zoomMode, volumeBoost, updatedAt, sourceId) VALUES (1, '10:LIVE:a', 'FILL', 120, 9, 10)",
            "INSERT INTO epg_channels (id, sourceId, epgChannelId, displayName) VALUES (1, -3, 'a.de', 'A'), (2, -3, 'b.de', 'B')",
        ).forEach(db::execSQL)
    }

    private fun source(id: Long, createdAt: Long) =
        "INSERT INTO sources (id, name, type, url, syncLive, syncMovies, syncSeries, hlsSupported, preferHls, livePrerollSecs, " +
            "liveLatencyCustomSecs, maxConnections, maxConnectionsProbedAt, createdAt) " +
            "VALUES ($id, 'P$id', 'M3U', 'http://h/$id', 1, 1, 1, 0, 0, -1, -1, 0, 0, $createdAt)"

    private companion object {
        const val NAME = "migration-59.db"
        const val SNAPSHOT_COLUMNS = "status, metadataLanguage, refreshedAt, candidateFetchedAt, generationId, itemCount, " +
            "matchedItemCount, lastAttemptAt, lastAttemptStatus, failureStage"
        const val ITEM_COLUMNS = "position, tmdbId, mediaType, trendingRank, providerItemId, providerRemoteId, providerStableKey, " +
            "providerRawName, canonicalTitle, providerLanguage, advertisedQuality, advertisedCapabilities, localizedTitle, " +
            "originalTitle, year, overview, posterPath, backdropPath, rating, trailerKey, generationId, refreshedAt"

        /** What each touched table must still hold afterwards, in the columns version 58 has. */
        val KEPT = mapOf(
            "sources" to "SELECT id, name, type, url, createdAt FROM sources ORDER BY id",
            "profile_source" to "SELECT * FROM profile_source ORDER BY sourceId",
            "recordings" to "SELECT id, title, description, channelName, bytes, status FROM recordings",
            "trending_snapshots" to "SELECT sourceId, $SNAPSHOT_COLUMNS FROM trending_snapshots",
            "trending_items" to "SELECT sourceId, $ITEM_COLUMNS FROM trending_items ORDER BY position",
            "favorites" to "SELECT * FROM favorites",
            "watch_history" to "SELECT * FROM watch_history",
            "playback_progress" to "SELECT * FROM playback_progress",
            "content_order" to "SELECT * FROM content_order",
            "playback_prefs" to "SELECT * FROM playback_prefs",
            "epg_channels" to "SELECT * FROM epg_channels ORDER BY id",
        )
        val REPEATED = listOf(
            "watch_history" to "profileId",
            "playback_progress" to "profileId",
            "favorites" to "profileId",
            "playback_prefs" to "profileId",
            "content_order" to "profileId",
            "epg_channels" to "sourceId",
        )
    }
}
