package tv.own.owntv.core.goback

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.OwnTVDatabase
import tv.own.owntv.core.database.createExportedSchema
import tv.own.owntv.core.database.rows
import tv.own.owntv.core.goback.GoBackFiles.Phase
import tv.own.owntv.core.goback.GoBackFiles.Version
import tv.own.owntv.core.goback.GoBackManager.Offer
import tv.own.owntv.core.update.UpdateManager.Asset
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GoBackTest {
    private val root = Files.createTempDirectory("goback").toFile()
    private val settings = File(root, "datastore/owntv_settings.preferences_pb").apply { parentFile!!.mkdirs(); writeText("old settings") }
    private val database = File(root, "databases/owntv.db").apply { parentFile!!.mkdirs() }
    private val files = GoBackFiles(File(root, "goback"), settings)
    private val driver = BundledSQLiteDriver()
    private val old = Version(50203, "5.2.3")
    private val new = Version(503000, "5.3.0")
    private val back = Version(503005, "5.2.3")
    private val newSchema = OwnTVDatabase.VERSION

    @After fun cleanUp() { root.deleteRecursively() }

    private fun <T> db(file: File = database, block: (SQLiteConnection) -> T): T = driver.open(file.path).use(block)

    private fun oldDatabase() = db {
        it.execSQL("PRAGMA journal_mode=WAL")
        createExportedSchema(it, 58)
        it.execSQL("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, createdAt) VALUES (1, 'Me', 0, 0, 0, 0), (2, 'Gone', 0, 0, 0, 0)")
        recording(it, 1, "before")
    }

    private fun recording(db: SQLiteConnection, id: Int, title: String, failure: String = "NONE") = db.execSQL(
        "INSERT INTO recordings (id, profileId, sourceId, channelId, channelName, streamUrl, title, programmeStartMs, programmeStopMs, startMs, stopMs, status, failure, bytes, createdAt, updatedAt) " +
            "VALUES ($id, 1, 1, $id, 'c', 'u', '$title', 0, 1, 0, 1, 'COMPLETED', '$failure', 0, 0, 0)",
    )

    /** What the update's migration does, as far as this test cares: another format, in the same file. */
    private fun migrate() = db {
        it.execSQL("ALTER TABLE recordings ADD COLUMN episode TEXT")
        it.execSQL("PRAGMA user_version = $newSchema")
    }

    private fun start(version: Version, schema: Int, time: Long = NOW, space: Long = Long.MAX_VALUE) {
        GoBack.beforeStart(files, version, database, time)
        GoBackDatabase(files, driver, schema, { space }).beforeOpen(database)
    }

    private fun schema() = db { it.rows("PRAGMA user_version").single().toInt() }
    private fun offer(version: Version = new) = GoBackManager.offer(files, version.code.toInt())

    private fun updated(space: Long = Long.MAX_VALUE) {
        oldDatabase()
        start(new, newSchema, space = space)
        migrate()
        settings.writeText("new settings")
    }

    private fun askedFor() {
        files.changes.writeText("sealed")
        files.pending = GoBackFiles.Pending(back.code, new.name, Phase.READY, "secret", NOW)
    }

    @Test
    fun `an update is copied, and going back swaps, keeps the device's own lists and drops what was deleted`() {
        updated()
        assertEquals(Offer.POSSIBLE, offer())
        assertEquals(58, db(files.databaseCopy) { it.rows("PRAGMA user_version").single().toInt() })
        db {
            it.execSQL("DELETE FROM profiles WHERE id = 2")
            it.execSQL("DELETE FROM recordings")
            recording(it, 5, "since")
        }
        askedFor()
        start(back, 58)
        assertEquals(58, schema())
        assertEquals("old settings", settings.readText())
        assertEquals(listOf("since"), db { it.rows("SELECT title FROM recordings") })
        assertEquals(listOf("Me"), db { it.rows("SELECT name FROM profiles") })
        assertEquals(Phase.MERGE, files.pending?.phase)
        assertTrue(files.changes.exists())
        assertEquals(newSchema, db(files.newerDatabase) { it.rows("PRAGMA user_version").single().toInt() })
        assertEquals("5.3.0", files.left)
        assertEquals(Offer.NONE, offer(back))
    }

    @Test
    fun `an installer that was cancelled changes nothing`() {
        updated()
        askedFor()
        start(new, newSchema)
        assertEquals(newSchema, schema())
        assertEquals("new settings", settings.readText())
        assertEquals(Offer.POSSIBLE, offer())
        // And a day later the prompt is forgotten.
        start(new, newSchema, NOW + 2 * DAY)
        assertNull(files.pending)
        assertFalse(files.changes.exists())
    }

    @Test
    fun `a newer install between the renames gets the newer database back before opening it`() {
        updated()
        askedFor()
        GoBack.beforeStart(files, back, database, NOW)
        assertTrue(database.renameTo(files.newerDatabase))
        GoBack.beforeStart(files, Version(503010, "5.3.1"), database, NOW)
        assertTrue(database.exists())
        assertEquals(newSchema, schema())
        assertNull(files.pending)
    }

    @Test
    fun `a swap cut off at any point is finished at the next start`() {
        updated()
        askedFor()
        GoBack.beforeStart(files, back, database, NOW)
        // The newer database was set aside, then the power went.
        assertTrue(database.renameTo(files.newerDatabase))
        start(back, 58)
        assertEquals(58, schema())
        // Everything was in place, only the note was missing.
        files.pending = files.pending!!.copy(phase = Phase.SWAP)
        start(back, 58)
        assertEquals(58, schema())
        assertEquals(Phase.MERGE, files.pending?.phase)
        assertEquals(newSchema, db(files.newerDatabase) { it.rows("PRAGMA user_version").single().toInt() })
    }

    @Test
    fun `an update that does not change the format needs no copy, and going back keeps everything as it is`() {
        oldDatabase()
        start(new, 58)
        assertFalse(files.databaseCopy.exists())
        settings.writeText("new settings")
        files.pending = GoBackFiles.Pending(back.code, new.name, Phase.READY, null, NOW)
        start(back, 58)
        assertEquals("new settings", settings.readText())
        assertEquals(listOf("before"), db { it.rows("SELECT title FROM recordings") })
    }

    @Test
    fun `without room there is no copy and no way back, and the update goes on`() {
        updated(space = 1_000)
        assertEquals(newSchema, schema())
        assertEquals(Offer.NO_ROOM, offer())
        assertEquals(emptyList<String>(), files.folder.list().orEmpty().filter { it.startsWith("owntv.db") })
    }

    @Test
    fun `the next update replaces the copy, and a merge that is open goes on in it`() {
        updated()
        askedFor()
        start(back, 58)
        val next = Version(503010, "5.3.1")
        start(next, newSchema)
        assertEquals(Phase.MERGE, files.pending?.phase)
        assertTrue(files.changes.exists() && files.newerDatabase.exists())
        assertNull(files.left)
        assertEquals(58, db(files.databaseCopy) { it.rows("PRAGMA user_version").single().toInt() })
        assertEquals(Offer.POSSIBLE, offer(next))
    }

    @Test
    fun `a merge given up is kept with its password and tried again by the next version`() {
        updated()
        askedFor()
        start(back, 58)
        files.pending = files.pending!!.copy(tries = 3)
        start(back, 58)
        assertEquals("secret", files.pending?.password)
        start(Version(503010, "5.3.1"), newSchema)
        assertEquals("secret", files.pending?.password)
        assertEquals(0, files.pending?.tries)
        assertTrue(files.changes.exists() && files.newerDatabase.exists())
    }

    @Test
    fun `a version that never opened the database goes back to it, not to the copy of the update before`() {
        updated()
        GoBackManager.dropStaleCopy(files)
        assertTrue(files.databaseCopy.exists())
        GoBack.beforeStart(files, Version(503010, "5.3.1"), database, NOW)
        GoBackManager.dropStaleCopy(files)
        assertFalse(files.databaseCopy.exists())
    }

    @Test
    fun `a newer database that cannot be read does not keep the older version from starting`() {
        updated()
        askedFor()
        database.writeBytes(ByteArray(8192) { 7 })
        File(database.path + "-wal").delete()
        File(database.path + "-shm").delete()
        start(back, 58)
        assertEquals(58, schema())
        assertEquals(listOf("before"), db { it.rows("SELECT title FROM recordings") })
        assertEquals(Phase.MERGE, files.pending?.phase)
    }

    @Test
    fun `the copy goes after a month, but not because a clock was set`() {
        updated()
        files.previous = files.previous!!.copy(at = 1_000)
        start(new, newSchema)
        assertTrue(files.databaseCopy.exists())
        start(new, newSchema, NOW + 29 * DAY)
        assertTrue(files.databaseCopy.exists())
        start(new, newSchema, NOW + 31 * DAY)
        assertFalse(files.databaseCopy.exists())
        assertEquals(Offer.NONE, offer())
    }

    @Test
    fun `a first installation has nothing to go back to, and an older version put over a newer one still starts`() {
        start(new, newSchema)
        assertEquals(Offer.NONE, offer())
        files.installed = old
        updated()
        // Installed by hand, without asking the app.
        start(back, 58)
        assertEquals(58, schema())
    }

    @Test
    fun `the older version is found by its own name and never by the updater`() {
        val assets = listOf(
            Asset("OwnTV-goback-x86_64-v5.2.3.bin", "x86"), Asset("OwnTV-goback-v5.2.3.bin", "arm"),
            Asset("OwnTV-v5.3.0.apk", "new"),
        )
        assertEquals("5.2.3" to "arm", GoBackManager.goBackAsset(assets, x86 = false))
        assertEquals("5.2.3" to "x86", GoBackManager.goBackAsset(assets, x86 = true))
        assertEquals("1.1.3" to "m", GoBackManager.goBackAsset(listOf(Asset("OwnTV-Mobile-goback-v1.1.3.bin", "m")), x86 = false))
        assertEquals("new", assets.first { it.name.endsWith(".apk") }.url)
        assertNull(GoBackManager.goBackAsset(assets.takeLast(1), x86 = false))
    }

    private companion object {
        const val DAY = 24L * 60 * 60 * 1000
        const val NOW = 1_800_000_000_000L
    }
}
