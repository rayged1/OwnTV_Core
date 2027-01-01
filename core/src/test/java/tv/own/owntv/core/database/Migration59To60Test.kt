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
class Migration59To60Test {

    private val context get() = RuntimeEnvironment.getApplication()
    private val file: File get() = context.getDatabasePath(NAME)

    @Before
    fun create() {
        file.parentFile!!.mkdirs()
        BundledSQLiteDriver().open(file.absolutePath).use { db ->
            createExportedSchema(db, 59)
            db.execSQL("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, createdAt) VALUES (1, 'Main', 1, 0, 0, 1)")
            db.execSQL("INSERT INTO content_order (id, profileId, mediaType, contextKey, itemId, position) VALUES (1, 1, 'LIVE', '__fav__', 30, 0)")
        }
    }

    @After
    fun delete() {
        context.deleteDatabase(NAME)
    }

    @Test
    fun `every index was there before, so its name is spelled right`() {
        raw { db -> REPEATED.forEach { (table, columns) -> assertEquals("$table $columns", 1, indexes(db, table, columns)) } }
    }

    @Test
    fun `the dropped indexes are not missed, neither by a query nor by the repair`() {
        openWithRoom()
        raw { db ->
            for ((table, columns) in REPEATED) {
                assertEquals("$table $columns", 0, indexes(db, table, columns))
                val where = columns.joinToString(" AND ") { "`$it` = 1" }
                val plan = db.rows("EXPLAIN QUERY PLAN SELECT * FROM `$table` WHERE $where").joinToString()
                assertTrue("$table: $plan", "SEARCH" in plan && columns.all { "$it=?" in plan })
            }
            assertFalse("the repair must agree with the new schema", OwnTVDatabase.healSchemaIfDrifted(db))
            assertEquals(listOf("1|30"), db.rows("SELECT profileId, itemId FROM content_order"))
        }
    }

    private fun indexes(db: SQLiteConnection, table: String, columns: List<String>): Int =
        db.rows("SELECT name FROM sqlite_master WHERE type = 'index' AND name = 'index_${table}_${columns.joinToString("_")}'").size

    /** Room runs the migration and compares the result with the schema the app expects. */
    private fun openWithRoom() {
        val db = Room.databaseBuilder(context, OwnTVDatabase::class.java, NAME)
            .addMigrations(*OwnTVDatabase.ALL_MIGRATIONS)
            .setDriver(BundledSQLiteDriver())
            .allowMainThreadQueries()
            .build()
        try {
            runBlocking { db.useWriterConnection { } }
        } finally {
            db.close()
        }
    }

    private fun <T> raw(block: (SQLiteConnection) -> T): T = BundledSQLiteDriver().open(file.absolutePath).use(block)

    private companion object {
        const val NAME = "migration-60.db"
        val REPEATED = listOf(
            "categories" to listOf("sourceId"),
            "categories" to listOf("sourceId", "mediaType"),
            "episodes" to listOf("seriesId"),
            "content_order" to listOf("profileId", "mediaType", "contextKey"),
            "custom_category_members" to listOf("profileId"),
            "custom_category_members" to listOf("profileId", "mediaType", "contextKey"),
            "series_sort_order" to listOf("profileId"),
            "user_data_tombstones" to listOf("profileId"),
            "downloads" to listOf("profileId"),
            "recordings" to listOf("profileId"),
            "recording_rules" to listOf("profileId"),
            "programme_reminders" to listOf("profileId"),
            "tv_provider_programs" to listOf("profileId"),
            "subtitle_selection" to listOf("profileId"),
            "subtitle_timing" to listOf("profileId"),
            "subtitle_link" to listOf("profileId"),
            "catalog_backfill" to listOf("sourceId"),
        )
    }
}
