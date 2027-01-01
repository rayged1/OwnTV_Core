package tv.own.owntv.core.goback

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import tv.own.owntv.core.CoreBuildInfo
import tv.own.owntv.core.backup.BackupManager
import tv.own.owntv.core.database.OwnTVDatabase
import tv.own.owntv.core.update.UpdateManager
import java.io.File
import java.util.UUID

/**
 * "Go back to the previous version": finds the older version among this release's files, downloads and
 * checks it, saves what the user did since the update, and hands the older version to the installer.
 * Nothing the app uses is changed here, so a cancelled installer needs no clean-up; the rest happens when
 * the older version starts ([GoBack]).
 */
class GoBackManager(
    private val context: Context,
    private val updates: UpdateManager,
    private val backup: BackupManager,
) {
    enum class Offer {
        /** Nothing to go back to: a first installation, too long ago, or gone back already. */
        NONE,

        POSSIBLE,

        /** The update changed the database and there was no room to keep the one before. */
        NO_ROOM,
    }

    sealed interface State {
        data object Idle : State
        data object Looking : State

        /** This release has no older version among its files. */
        data object NotOffered : State
        data class Found(val version: String, internal val url: String) : State
        data class Downloading(val percent: Int) : State
        data object Saving : State

        /** The older version is there, but the user's data could not be saved. */
        data class NotSaved(val version: String, internal val url: String) : State
        data class Failed(val failure: UpdateManager.Failure) : State
    }

    private val files = GoBack.files(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    val offer: Offer get() = offer(files, CoreBuildInfo.versionCode)

    private val busy get() = _state.value.let { it is State.Looking || it is State.Downloading || it is State.Saving }

    /** Asks GitHub which version this release can go back to. */
    fun look() {
        if (busy) return
        _state.value = State.Looking
        scope.launch {
            _state.value = try {
                val asset = goBackAsset(updates.releaseAssets("tags/v${CoreBuildInfo.versionName}"), UpdateManager.wantsX86())
                if (asset == null) State.NotOffered else State.Found(asset.first, asset.second)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "older version not found: ${e.message}")
                val failure = updates.failureFor(e, checking = true)
                if ((failure as? UpdateManager.Failure.CheckHttp)?.code == 404) State.NotOffered else State.Failed(failure)
            }
        }
    }

    /**
     * Downloads the version found, saves the user's data and opens the installer. [withoutData] goes on
     * although the data could not be saved: only for an app that does not start any more.
     */
    fun goBack(withoutData: Boolean = false) {
        val (version, url) = when (val s = _state.value) {
            is State.Found -> s.version to s.url
            is State.NotSaved -> s.version to s.url
            else -> return
        }
        _state.value = State.Downloading(0)
        scope.launch {
            var apk: File? = null
            try {
                apk = updates.fetch(url) { _state.value = State.Downloading(it) }
                val target = updates.versionCodeOf(apk)
                if (target <= CoreBuildInfo.versionCode) throw UpdateManager.DamagedDownloadException("version $target is not above this one")
                files.deletePending()
                dropStaleCopy(files)
                // Without a copy the older version reads this very database: there is nothing to bring back.
                val password = if (files.databaseCopy.exists() && !withoutData) {
                    _state.value = State.Saving
                    save() ?: run {
                        apk.delete()
                        _state.value = State.NotSaved(version, url)
                        return@launch
                    }
                } else null
                files.pending = GoBackFiles.Pending(target, CoreBuildInfo.versionName, GoBackFiles.Phase.READY, password, System.currentTimeMillis())
                updates.install(apk) { failure ->
                    files.deletePending()
                    _state.value = State.Failed(failure)
                }
                _state.value = State.Found(version, url)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "going back failed: ${e.message}", e)
                apk?.delete()
                files.deletePending()
                _state.value = State.Failed(updates.failureFor(e, checking = false))
            }
        }
    }

    /** Everything a backup holds, sealed with a password of its own; null when it could not be written. */
    private suspend fun save(): String? {
        // Still there: the app went down in the middle of this last time, and would do so again.
        val trying = File(files.folder, "saving")
        if (trying.exists()) { trying.delete(); return null }
        val folder = File(files.folder, "export")
        try {
            trying.createNewFile()
            val password = UUID.randomUUID().toString()
            // Beside this coroutine: a database that hangs does not answer a cancel.
            val export = scope.async { backup.export(folder, backupPassword = password, recordAsBackup = false, storage = true) }
            val path = withTimeoutOrNull(SAVE_LIMIT_MS) { export.await() }?.getOrThrow() ?: return null
            return if (File(path).renameTo(files.changes)) password else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "the data was not saved", e)
            return null
        } finally {
            trying.delete()
            folder.deleteRecursively()
        }
    }

    fun reset() {
        if (!busy) _state.value = State.Idle
    }

    internal companion object {
        const val TAG = GoBackDatabase.TAG
        const val SAVE_LIMIT_MS = 180_000L

        /**
         * The older version among a release's files and its version. It does not end in `.apk`: the updater
         * of older versions takes the first such file and would install this one instead of the update.
         */
        private val NAME = Regex("OwnTV-(?:Mobile-)?goback-(x86_64-)?v([0-9.]+)\\.bin")

        fun goBackAsset(assets: List<UpdateManager.Asset>, x86: Boolean): Pair<String, String>? = assets.firstNotNullOfOrNull { asset ->
            NAME.matchEntire(asset.name)?.takeIf { it.groupValues[1].isNotEmpty() == x86 }?.let { it.groupValues[2] to asset.url }
        }

        /**
         * This version never opened the database, so a copy still here is from the update before: the older
         * version would put data of two versions ago in place of what it wrote itself.
         */
        fun dropStaleCopy(files: GoBackFiles) {
            if (files.previous?.schema == null) GoBackDatabase.deleteWithLog(files.databaseCopy)
        }

        fun offer(files: GoBackFiles, versionCode: Int): Offer {
            val previous = files.previous
            return when {
                previous == null || GoBack.isGoBackBuild(versionCode) -> Offer.NONE
                // The same format, or not opened (so not changed) yet: the older version reads it as it is.
                files.databaseCopy.exists() || previous.schema == null || previous.schema == OwnTVDatabase.VERSION -> Offer.POSSIBLE
                else -> Offer.NO_ROOM
            }
        }
    }
}
