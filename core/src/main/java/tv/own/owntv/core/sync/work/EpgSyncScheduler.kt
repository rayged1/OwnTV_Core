package tv.own.owntv.core.sync.work

import android.content.Context
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

class EpgSyncScheduler(private val context: Context) {

    fun enqueueSync(sourceId: Long, reason: String, baseProgrammes: Int = 0, policy: ExistingWorkPolicy = ExistingWorkPolicy.REPLACE) {
        val request = OneTimeWorkRequestBuilder<EpgSyncWorker>()
            .setInputData(
                workDataOf(
                    EpgSyncWorker.KEY_SOURCE_ID to sourceId,
                    EpgSyncWorker.KEY_REASON to reason,
                    EpgSyncWorker.KEY_BASE_PROGRAMMES to baseProgrammes,
                ),
            )
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .addTag(TAG_EPG_SYNC)
            .addTag("epg-source-$sourceId")
            .build()

        WorkManager.getInstance(context)
            .enqueueUniqueWork(workName(sourceId), policy, request)
    }

    /**
     * Queue a sync that reads the guide ids as they are now. One still waiting to start will, so it is
     * kept; one already running read its channel filter when it started, so this one runs after it.
     */
    suspend fun enqueueAfterRunning(sourceId: Long, reason: String, baseProgrammes: Int) {
        val running = WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(workName(sourceId)).first()
            .any { it.state == WorkInfo.State.RUNNING }
        enqueueSync(sourceId, reason, baseProgrammes, if (running) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP)
    }

    fun cancelSync(sourceId: Long) {
        WorkManager.getInstance(context).cancelUniqueWork(workName(sourceId))
    }

    fun observeSync(sourceId: Long): Flow<EpgSyncState> =
        WorkManager.getInstance(context)
            .getWorkInfosForUniqueWorkFlow(workName(sourceId))
            .map { infos ->
                // A running job first: one queued to run after it is unfinished as well.
                val active = infos.firstOrNull { it.state == WorkInfo.State.RUNNING } ?: infos.firstOrNull { !it.state.isFinished }
                epgSyncState(active?.state, active?.progress ?: Data.EMPTY)
            }
            .distinctUntilChanged()

    companion object {
        const val TAG_EPG_SYNC = "epg-sync"

        fun workName(sourceId: Long) = "epg-sync-source-$sourceId"
    }
}

/** What the row of a guide says about its sync job, [state] null when there is none. */
internal fun epgSyncState(state: WorkInfo.State?, progress: Data): EpgSyncState = when {
    state == null || state.isFinished -> EpgSyncState.Idle
    state != WorkInfo.State.RUNNING || progress.getBoolean(EpgSyncWorker.KEY_HELD_BACK, false) -> EpgSyncState.Waiting
    else -> EpgSyncState.Syncing(
        channels = progress.getInt(EpgSyncWorker.KEY_PROGRESS_CHANNELS, 0),
        programmes = progress.getInt(EpgSyncWorker.KEY_PROGRESS_PROGRAMMES, 0),
        baseProgrammes = progress.getInt(EpgSyncWorker.KEY_BASE_PROGRAMMES, 0),
    )
}

sealed interface EpgSyncState {
    data object Idle : EpgSyncState

    /** Queued: no network yet, a retry to come, or held back while something plays. */
    data object Waiting : EpgSyncState
    data class Syncing(val channels: Int = 0, val programmes: Int = 0, val baseProgrammes: Int = 0) : EpgSyncState

    val isActive: Boolean
        get() = this != Idle
}
