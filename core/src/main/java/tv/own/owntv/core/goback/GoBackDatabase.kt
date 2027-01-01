package tv.own.owntv.core.goback

import android.util.Log
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.execSQL
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * The two moments the database file itself is touched, both before Room opens it: the copy before an update
 * changes its format, and the swap after going back. Every step can be cut off by a power failure and is
 * then done again, or found done, at the next start.
 */
internal class GoBackDatabase(
    private val files: GoBackFiles,
    private val driver: SQLiteDriver,
    /** The format this version works with. */
    private val schema: Int,
    private val freeSpace: (File) -> Long = File::getUsableSpace,
    /** Told before anything that takes long. */
    private val onWork: () -> Unit = {},
) {

    fun beforeOpen(database: File) {
        val pending = files.pending
        if (pending?.phase == GoBackFiles.Phase.SWAP) {
            onWork()
            if (files.databaseCopy.exists()) swap(database)
            files.pending = pending.copy(phase = GoBackFiles.Phase.MERGE)
            files.previous = null
            files.deleteSettingsCopy()
            return
        }
        val previous = files.previous ?: return
        if (previous.schema != null || !database.exists()) return
        val found = driver.open(database.path).use(::schemaOf)
        // An older version installed by hand over a newer one: without the copy it could not start at all.
        if (found > schema && files.databaseCopy.exists()) {
            onWork()
            swap(database)
            files.previous = null
            return
        }
        files.databaseCopy.delete()
        files.previous = previous.copy(schema = found, noRoom = found < schema && !copy(database))
    }

    /** False when there is no room for it, or it failed: the update goes on, only the way back is gone. */
    private fun copy(database: File): Boolean {
        onWork()
        val part = File(files.folder, "owntv.db.part")
        return try {
            driver.open(database.path).use(::checkpoint)
            if (File(database.path + "-wal").length() > 0) throw IOException("the log was not written back")
            val size = database.length()
            // The migration that follows rewrites most of the file and needs about as much again.
            if (freeSpace(files.folder) < size * 2 + SPARE_BYTES) {
                Log.i(TAG, "no room for a copy of ${size / 1_048_576} MB")
                return false
            }
            val started = System.nanoTime()
            files.folder.mkdirs()
            database.inputStream().channel.use { from ->
                FileOutputStream(part).use { out ->
                    var at = 0L
                    while (at < size) {
                        val moved = from.transferTo(at, size - at, out.channel)
                        if (moved <= 0) throw IOException("copy stopped at $at of $size")
                        at += moved
                    }
                    out.fd.sync()
                }
            }
            part.moveTo(files.databaseCopy)
            Log.i(TAG, "copied ${size / 1_048_576} MB in ${(System.nanoTime() - started) / 1_000_000} ms")
            true
        } catch (e: Exception) {
            Log.w(TAG, "no copy of the database: ${e.javaClass.simpleName} ${e.message}")
            part.delete()
            false
        }
    }

    private fun swap(database: File) {
        if (database.exists()) {
            // A newer database that cannot be read must not keep the older version from starting.
            runCatching { carryOver(database) }.onFailure { Log.w(TAG, "nothing taken over: ${it.message}") }
            runCatching { driver.open(database.path).use(::checkpoint) }.onFailure { Log.w(TAG, "the log was not written back: ${it.message}") }
            deleteWithLog(files.newerDatabase)
            database.moveTo(files.newerDatabase)
        }
        File(database.path + "-wal").delete()
        File(database.path + "-shm").delete()
        files.databaseCopy.moveTo(database)
        File(files.databaseCopy.path + "-wal").delete()
        File(files.databaseCopy.path + "-shm").delete()
        Log.i(TAG, "the older database is back")
    }

    /**
     * Takes the lists that only exist on this device, and in no backup, from the newer database into the
     * copy: the files they stand for are on the drive as they are now, not as they were at the update.
     * Columns only one of the two versions has are left out.
     */
    private fun carryOver(newer: File) = driver.open(files.databaseCopy.path).use { db ->
        db.prepare("ATTACH DATABASE ? AS newer").use { it.bindText(1, newer.path); it.step() }
        // Profiles and playlists deleted since: a merge only ever adds. Their rows go with them.
        db.execSQL("PRAGMA foreign_keys = ON")
        for (table in listOf("sources", "profiles")) db.execSQL("DELETE FROM main.`$table` WHERE id NOT IN (SELECT id FROM newer.`$table`)")
        // A profile made since the update comes with the merge, after its recordings.
        db.execSQL("PRAGMA foreign_keys = OFF")
        for (table in DEVICE_TABLES) {
            val columns = columnsOf(db, "main", table).intersect(columnsOf(db, "newer", table)).joinToString(", ") { "`$it`" }
            if (columns.isEmpty()) continue
            db.execSQL("BEGIN IMMEDIATE")
            try {
                db.execSQL("DELETE FROM main.`$table`")
                db.execSQL("INSERT INTO main.`$table` ($columns) SELECT $columns FROM newer.`$table`")
                db.execSQL("COMMIT")
            } catch (e: Exception) {
                runCatching { db.execSQL("ROLLBACK") }
                Log.w(TAG, "$table stays as it was at the update: ${e.message}")
            }
        }
        db.execSQL("DETACH DATABASE newer")
        checkpoint(db)
    }

    private fun columnsOf(db: SQLiteConnection, schemaName: String, table: String): Set<String> =
        db.prepare("PRAGMA $schemaName.table_info(`$table`)").use { s -> buildSet { while (s.step()) add(s.getText(1)) } }

    private fun schemaOf(db: SQLiteConnection): Int = db.prepare("PRAGMA user_version").use { it.step(); it.getLong(0).toInt() }

    private fun checkpoint(db: SQLiteConnection) { db.prepare("PRAGMA wal_checkpoint(TRUNCATE)").use { it.step() } }

    internal companion object {
        const val TAG = "OwnTVGoBack"
        const val SPARE_BYTES = 200L * 1024 * 1024
        val DEVICE_TABLES = listOf("downloads", "recording_rules", "recordings", "programme_reminders", "local_file_progress")

        fun deleteWithLog(database: File) {
            for (suffix in listOf("", "-wal", "-shm")) File(database.path + suffix).delete()
        }
    }
}
