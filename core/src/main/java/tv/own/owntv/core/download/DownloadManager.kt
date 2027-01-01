package tv.own.owntv.core.download

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import tv.own.owntv.core.database.dao.DownloadDao
import tv.own.owntv.core.database.entity.DownloadEntity
import tv.own.owntv.core.model.DownloadReason
import tv.own.owntv.core.model.DownloadStatus
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.storage.MediaRoot
import tv.own.owntv.core.storage.MediaTarget
import tv.own.owntv.core.storage.PickedFolder
import tv.own.owntv.core.storage.StorageAccess
import tv.own.owntv.core.settings.SettingsRepository

/** Free/total bytes of the volume backing the download root. */
data class DownloadStorageInfo(
    val freeBytes: Long,
    val totalBytes: Long,
    /** The chosen folder is missing (USB removed, permission withdrawn), so the app's own folder is in use. */
    val usingFallback: Boolean = false,
)

/**
 * Downloads movies & series episodes for offline playback. Files go under the user-chosen
 * download folder, organised as `Movies/<name>.<ext>` and `Series/<show>/Season N/<episode>.<ext>`.
 *
 * This is the queue-control half only: it writes [DownloadDao] rows and hands the actual transfers
 * to [DownloadWorker]/[DownloadEngine], which run in a foreground service and therefore survive the
 * user leaving the app. [DownloadDao] remains the single source of truth, and
 * downloads still run strictly one at a time (each one possibly over several connections).
 */
class DownloadManager(
    private val context: Context,
    private val downloadDao: DownloadDao,
    private val settings: SettingsRepository,
    private val engine: DownloadEngine,
    private val watchSession: tv.own.owntv.core.live.WatchSession,
    private val downloadServer: DownloadServer,
    private val seriesDao: tv.own.owntv.core.database.dao.SeriesDao,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private data class Request(val row: DownloadEntity, val fileName: String)

    private val queueLock = Mutex()

    /**
     * Make [path] the folder downloads and recordings go to, after really writing a file there. A folder
     * that refuses it is not taken and the old choice stays: found out later, it would only show as
     * every download quietly going somewhere else. The caller shows [PickedFolder.message].
     */
    suspend fun setDeviceRoot(path: String): PickedFolder = withContext(Dispatchers.IO) {
        val appFolder = StorageAccess.appFolderFor(context, path)
        val stored = appFolder?.absolutePath ?: path
        if (!MediaRoot.at(context, stored).acceptsFiles()) {
            android.util.Log.w(TAG, "picked folder refused a test file")
            return@withContext PickedFolder.REFUSED
        }
        settings.setDownloadRoot(stored)
        downloadServer.useDevice()
        if (appFolder == null) PickedFolder.USED else PickedFolder.APP_FOLDER
    }

    private val _serverFallback = MutableStateFlow<List<DownloadEntity>>(emptyList())

    /** Server downloads that stopped because their server went offline, waiting for the user's choice. */
    val serverFallback: StateFlow<List<DownloadEntity>> = _serverFallback

    init {
        scope.launch {
            engine.serverUnavailable.collect { offline -> _serverFallback.update { list -> list.filterNot { it.id == offline.id } + offline } }
        }
    }

    init {
        // Anything left QUEUED — or RUNNING when the process was killed — is picked up again.
        engine.markQueued()
        scope.launch { DownloadWorker.kick(context, settings.downloadsWifiOnlyNow()) }
        // Turning "Wi-Fi only" on has to reach a transfer that is already running on mobile data, and
        // the queue's own work is KEEP — it would keep the constraint it was enqueued with. So the
        // switch replaces the work instead: the running row stays RUNNING, and the replacement worker
        // resumes it from the partial file once the network it is now waiting for arrives.
        scope.launch {
            settings.downloadsWifiOnly.drop(1).distinctUntilChanged().collect { wifiOnly ->
                DownloadWorker.kick(context, wifiOnly, replace = true)
            }
        }
        // A download waiting for the user to stop watching a one-stream playlist starts once they have.
        scope.launch {
            var before = emptySet<Long>()
            watchSession.watching.collect { now ->
                if ((before - now).isNotEmpty()) kick()
                before = now
            }
        }
    }

    fun observe(profileId: Long): Flow<List<DownloadEntity>> = downloadDao.observeForProfile(profileId)

    /** Episode downloads for one series (poster-panel aggregate status). */
    fun observeForSeries(seriesId: Long): Flow<List<DownloadEntity>> = downloadDao.observeForSeries(seriesId)

    /** Free/total space of the volume holding the current download root (for the Downloads storage bar). */
    suspend fun storageInfo(): DownloadStorageInfo = withContext(Dispatchers.IO) {
        val configured = settings.downloadRoot.first()
        val space = runCatching { MediaRoot.of(context, configured).space() }
            .getOrNull() ?: MediaRoot.Path(StorageAccess.defaultRoot(context)).space()
        DownloadStorageInfo(
            freeBytes = space.freeBytes,
            totalBytes = space.totalBytes,
            usingFallback = runCatching { MediaRoot.isFallback(context, configured) }.getOrDefault(false),
        )
    }

    /**
     * Queue a download into `<root>/<relativeDir>/<fileName>`.
     *
     * The destination is made now rather than when the transfer starts, because that is the moment
     * the row's `filePath` has to name something real — a SAF document has to be created before it
     * has a URI at all, where a path could simply be written down.
     *
     * A chosen folder that is missing right now falls back to the app's own folder ([MediaRoot.of]).
     * A root that still cannot produce a file — the volume went away mid-way — still gets a row, with no path. The engine then fails it in the ordinary way and the user sees
     * a failed download saying so, which is what happened before this could fail at all. Queuing
     * nothing would leave the Download button looking broken.
     *
     * A profile with downloads switched off queues nothing: the apps hide every Download action for
     * it, and this is the guard behind them, so a path that was missed still cannot fill the box.
     */
    fun enqueue(
        profileId: Long, mediaType: MediaType, itemId: Long, title: String, posterUrl: String?,
        streamUrl: String, relativeDir: String, fileName: String,
    ) {
        val remote = downloadServer.destination()
        val request = Request(DownloadEntity(profileId = profileId, mediaType = mediaType, itemId = itemId,
            title = title, posterUrl = posterUrl, streamUrl = streamUrl), fileName)
        scope.launch {
            queueLock.withLock {
                if (!settings.downloadsAllowed(profileId).first()) return@launch
                val existing = downloadDao.find(profileId, mediaType, itemId)
                if (existing != null && existing.status != DownloadStatus.FAILED) return@launch
                existing?.let { discardPartial(it) }
                val target = if (remote == null) {
                    MediaRoot.of(context, settings.downloadRoot.first()).child(relativeDir, fileName)?.stored
                } else {
                    val name = episodeFileName(request) ?: fileName
                    downloadServer.store(remote.forDownload(relativeDir, name))
                }
                downloadDao.upsert(request.row.copy(id = existing?.id ?: 0, filePath = target, status = DownloadStatus.QUEUED))
            }
            kick()
        }
    }

    /** `S01E03 - Name.ext`, the form media servers recognise an episode by. */
    private suspend fun episodeFileName(request: Request): String? {
        if (request.row.mediaType != MediaType.EPISODE) return null
        val episode = seriesDao.getEpisodeById(request.row.itemId) ?: return null
        val code = "S%02dE%02d".format(java.util.Locale.ROOT, episode.seasonNumber, episode.episodeNumber)
        return StorageAccess.sanitize("$code - ${request.fileName}").takeIf(DownloadServer::validSegment)
    }

    /**
     * The user's answer for every download in [serverFallback]: [local] saves them on this device
     * instead, in the folder they would have had there; otherwise they stay failed, still pointing at
     * the server, and Retry tries the server again. The saved servers are not changed either way.
     */
    fun chooseFallback(local: Boolean) {
        val offline = _serverFallback.getAndUpdate { emptyList() }
        if (local) relocate(offline, toDestination = false)
    }

    /**
     * Every download in [serverFallback] goes to the folder the user has just chosen as the download
     * folder — this device or another server — under the same name, and starts again from the beginning.
     */
    fun moveFallback() = relocate(_serverFallback.getAndUpdate { emptyList() }, toDestination = true)

    private fun relocate(offline: List<DownloadEntity>, toDestination: Boolean) {
        scope.launch {
            val remote = if (toDestination) downloadServer.destination() else null
            val root = MediaRoot.of(context, settings.downloadRoot.first())
            for (download in offline) {
                val server = downloadServer.target(download.filePath) ?: continue
                engine.suspendTransfer(download.id)
                try {
                    val dir = server.localDir.ifBlank {
                        if (download.mediaType == MediaType.EPISODE) tv.own.owntv.core.storage.MediaFolders.SERIES
                        else tv.own.owntv.core.storage.MediaFolders.MOVIES
                    }
                    val path = if (remote == null) root.child(dir, server.fileName)?.stored
                        else downloadServer.store(remote.forDownload(dir, server.fileName))
                    downloadDao.upsert(download.copy(filePath = path, downloadedBytes = 0,
                        status = DownloadStatus.QUEUED, updatedAt = System.currentTimeMillis(), reason = null, httpCode = null))
                } finally {
                    engine.release(download.id)
                }
            }
            kick()
        }
    }

    /** A saved server was removed: its unfinished downloads stop, failed, and can be downloaded again elsewhere. */
    fun serverRemoved(id: String) {
        scope.launch {
            for (status in listOf(DownloadStatus.QUEUED, DownloadStatus.RUNNING, DownloadStatus.PAUSED)) {
                downloadDao.byStatus(status).filter { downloadServer.target(it.filePath)?.serverId == id }.forEach { d ->
                    engine.suspendTransfer(d.id)
                    try {
                        downloadDao.updateProgress(d.id, DownloadStatus.FAILED, 0, d.totalBytes, System.currentTimeMillis(),
                            DownloadReason.FOLDER_UNAVAILABLE, null)
                    } finally {
                        engine.release(d.id)
                    }
                }
            }
            _serverFallback.update { list -> list.filterNot { downloadServer.target(it.filePath)?.serverId == id } }
        }
    }

    /** Removes what a failed or deleted download left behind: its device file, or its partial file on the server. */
    private suspend fun discardPartial(download: DownloadEntity) {
        val server = downloadServer.target(download.filePath)
        if (server == null) MediaTarget.of(context, download.filePath)?.delete()
        else try { downloadServer.discard(server) } catch (_: java.io.IOException) { /* nothing to clean while it is offline */ }
    }

    fun retry(download: DownloadEntity) {
        if (isServerDownload(download.filePath)) {
            scope.launch {
                val target = downloadServer.target(download.filePath) ?: return@launch
                try {
                    downloadServer.available(target)
                } catch (e: DownloadServer.Failure) {
                    if (e.reason == DownloadReason.CONNECTION_LOST) {
                        _serverFallback.update { list -> list.filterNot { it.id == download.id } + download }
                        return@launch
                    }
                }
                resumeNow(download.id)
            }
            return
        }
        scope.launch {
            // Stop a still-running attempt BEFORE deleting its file — otherwise the writer keeps
            // streaming into the unlinked file and "completes" a download that no longer exists.
            engine.suspendTransfer(download.id)
            try {
                // Start fresh. Truncated rather than deleted: dropping a SAF document would throw
                // away the entry the user's folder grant points at, and the retry would then have
                // nowhere to write at all. For an ordinary file the two are the same thing.
                MediaTarget.of(context, download.filePath)?.truncate()
                downloadDao.updateProgress(download.id, DownloadStatus.QUEUED, 0, download.totalBytes, System.currentTimeMillis(), null, null)
            } finally {
                engine.release(download.id)
            }
            kick()
        }
    }

    /** Stop the running download but keep the partial file so it can resume. */
    fun pause(download: DownloadEntity) {
        scope.launch { pauseNow(download.id, null) }
    }

    /**
     * Pause [id] because the user is watching on a playlist that allows one stream
     * ([DownloadWatchGuard]). The row says so; it does not resume by itself.
     */
    internal suspend fun pauseForWatching(id: Long) = pauseNow(id, DownloadReason.PAUSED_FOR_WATCHING)

    private suspend fun pauseNow(id: Long, reason: DownloadReason?) {
        // Wait for the writer to actually stop before recording how far it got — cancel()
        // alone returns while the transfer is still appending bytes.
        engine.suspendTransfer(id)
        try {
            val d = downloadDao.getById(id) ?: return
            downloadDao.pause(d.id, bytesOf(d), System.currentTimeMillis(), reason)
        } finally {
            engine.release(id)
        }
    }

    /** What is really written: the file is always a clean prefix of the download. */
    private fun bytesOf(d: DownloadEntity): Long =
        if (isServerDownload(d.filePath)) 0L // a server transfer starts again from the beginning
        else DownloadResume.bytesOnDisk(MediaTarget.of(context, d.filePath), d.downloadedBytes)

    /** Continue a paused download from where it stopped (HTTP Range). */
    fun resume(download: DownloadEntity) {
        scope.launch { resumeNow(download.id) }
    }

    internal suspend fun resumeNow(id: Long) {
        val d = downloadDao.getById(id) ?: return
        downloadDao.updateProgress(d.id, DownloadStatus.QUEUED, bytesOf(d), d.totalBytes, System.currentTimeMillis(), null, null)
        kick()
    }

    fun delete(download: DownloadEntity) {
        scope.launch {
            engine.suspendTransfer(download.id)
            try {
                // A finished file on a server is the user's to keep; only an unfinished one is removed.
                if (download.status != DownloadStatus.COMPLETED || !isServerDownload(download.filePath)) discardPartial(download)
                downloadDao.delete(download)
            } finally {
                engine.release(download.id)
            }
            kick()
        }
    }

    private fun kick() {
        engine.markQueued()
        scope.launch { DownloadWorker.kick(context, settings.downloadsWifiOnlyNow()) }
    }

    private companion object {
        const val TAG = "DownloadManager"
    }
}
