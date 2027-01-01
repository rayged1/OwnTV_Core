package tv.own.owntv.core.goback

import android.app.Application
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.room.useWriterConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import tv.own.owntv.core.backup.BackupManager
import tv.own.owntv.core.database.DatabaseUpgrade
import tv.own.owntv.core.database.OwnTVDatabase
import tv.own.owntv.core.goback.GoBackDatabase.Companion.deleteWithLog
import java.io.File

/**
 * Going back one version without losing data. Android installs only a higher version number, so the older
 * version is built once more with one ([isGoBackBuild]), and it cannot read a newer database, so the
 * database and the settings are copied before an update changes them.
 *
 * Every version carries both ends: it copies when it finds itself after an update ([beforeStart], [driver]),
 * and it puts the copy back and merges what the user did since when it finds a way back that was asked for
 * ([beforeStart], [driver], [merge]). [GoBackManager] is the button.
 */
object GoBack {
    private const val TAG = GoBackDatabase.TAG

    /** A database copy can be hundreds of megabytes; after this long nobody goes back any more. */
    private const val KEEP_MS = 30L * 24 * 60 * 60 * 1000

    /** An installer prompt still open after this long was forgotten. */
    private const val PENDING_MS = 24L * 60 * 60 * 1000
    private const val MERGE_TRIES = 3

    /** Before this, the clock of a box without a battery was not set yet. */
    private const val CLOCK_SET_MS = 1_700_000_000_000L

    internal fun files(context: Context) =
        GoBackFiles(File(context.noBackupFilesDir, "goback"), File(context.filesDir, "datastore/owntv_settings.preferences_pb"))

    /** Release numbers end in 0; the older version built again for going back ends in 5. */
    fun isGoBackBuild(versionCode: Int): Boolean = versionCode % 10 == 5

    /** The version this one was reached from by going back; an update to it cannot be installed. */
    fun leftVersion(context: Context): String? = files(context).left

    /**
     * First line of each app's `Application.attachBaseContext`: before anything reads a setting. Only small
     * files are touched here; the database follows when it is first opened ([driver]).
     */
    fun beforeStart(context: Context) {
        if (processName(context) != context.packageName) return
        // Never the reason the app does not start.
        runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            @Suppress("DEPRECATION")
            val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
            beforeStart(files(context), GoBackFiles.Version(code, info.versionName.orEmpty()), context.getDatabasePath(OwnTVDatabase.NAME), System.currentTimeMillis())
        }.onFailure { Log.w(TAG, "start check failed", it) }
        if (files(context).pending?.phase.let { it == GoBackFiles.Phase.SWAP || it == GoBackFiles.Phase.MERGE }) DatabaseUpgrade.hold()
    }

    internal fun beforeStart(files: GoBackFiles, now: GoBackFiles.Version, database: File, time: Long) {
        // Between the two renames both copies are in the backup folder. Put the live file
        // back before version checks can discard either copy. A pending swap can retry.
        if (!database.exists() && files.newerDatabase.exists() && files.databaseCopy.exists()) {
            files.newerDatabase.moveTo(database)
        }
        val pending = files.pending
        if (files.installed?.code == now.code) {
            if (pending?.phase == GoBackFiles.Phase.READY && time - pending.at !in 0..PENDING_MS) files.deletePending()
            files.previous?.let { previous ->
                when {
                    previous.at < CLOCK_SET_MS && time >= CLOCK_SET_MS -> files.previous = previous.copy(at = time)
                    time - previous.at > KEEP_MS -> {
                        files.previous = null
                        files.deleteSettingsCopy()
                        deleteWithLog(files.databaseCopy)
                        deleteWithLog(files.newerDatabase)
                    }
                }
            }
            return
        }
        files.starts = 0
        if (pending != null && pending.target == now.code && pending.phase != GoBackFiles.Phase.MERGE) {
            files.pending = pending.copy(phase = GoBackFiles.Phase.SWAP)
            files.left = pending.left
            // Without a copy the older version reads the database as it is, and the settings with it.
            if (files.databaseCopy.exists()) files.restoreSettings()
        } else {
            // A merge that is not done yet goes on in this version, also one given up in the last.
            if (pending?.phase == GoBackFiles.Phase.MERGE) {
                files.pending = pending.copy(tries = 0)
            } else {
                files.deletePending()
                deleteWithLog(files.newerDatabase)
            }
            files.left = null
            files.previous = null
            if (database.exists()) {
                files.copySettings()
                files.previous = GoBackFiles.Previous(at = time)
            } else {
                files.deleteSettingsCopy()
                deleteWithLog(files.databaseCopy)
            }
        }
        files.installed = now
    }

    /** [real], with the copy or the swap done before the app's database is opened for the first time. */
    fun driver(context: Context, real: SQLiteDriver): SQLiteDriver = object : SQLiteDriver by real {
        private var done = false

        override fun open(fileName: String): SQLiteConnection {
            synchronized(this) {
                if (!done && File(fileName).name == OwnTVDatabase.NAME && processName(context) == context.packageName) {
                    try {
                        GoBackDatabase(files(context), real, OwnTVDatabase.VERSION, onWork = DatabaseUpgrade::working).beforeOpen(File(fileName))
                    } catch (e: Exception) {
                        DatabaseUpgrade.release()
                        throw e
                    }
                    done = true
                }
            }
            return real.open(fileName)
        }
    }

    /**
     * After Koin has started: brings what the user did since the update into the older database, behind the
     * migration screen. The newer database is deleted only when that has worked; a merge that keeps failing
     * is given up, so the app does not stay behind that screen.
     */
    suspend fun merge(context: Context, database: () -> OwnTVDatabase, backup: () -> BackupManager) {
        val files = files(context)
        if (files.pending?.phase.let { it == null || it == GoBackFiles.Phase.READY }) return
        try {
            database().useWriterConnection { } // the swap happens on the way
            val pending = files.pending ?: return
            if (files.changes.exists() && pending.tries < MERGE_TRIES) {
                val tries = pending.tries + 1
                files.pending = pending.copy(tries = tries)
                val result = backup().import(files.changes, backupPassword = pending.password, mode = BackupManager.ImportMode.MERGE)
                result.exceptionOrNull()?.let {
                    Log.w(TAG, "merge failed, try $tries", it)
                    return
                }
                Log.i(TAG, "merged ${result.getOrNull()?.items} items")
            }
            // Given up: what the user did since stays on the drive, and the next update tries again.
            if (files.changes.exists() && pending.tries >= MERGE_TRIES) return
            files.deletePending()
            deleteWithLog(files.newerDatabase)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "merge not possible yet", e)
        } finally {
            DatabaseUpgrade.release()
        }
    }

    internal fun processName(context: Context): String =
        if (Build.VERSION.SDK_INT >= 28) Application.getProcessName()
        else runCatching { File("/proc/self/cmdline").readText().substringBefore('\u0000') }.getOrDefault(context.packageName)
}
