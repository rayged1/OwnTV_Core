package tv.own.owntv.core.files

import android.content.Context
import tv.own.owntv.core.download.RemoteFileRelay
import androidx.core.content.edit
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import tv.own.owntv.core.database.OwnTVDatabase
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.download.DownloadManager
import tv.own.owntv.core.download.DownloadNotifications
import tv.own.owntv.core.download.DownloadProgress
import tv.own.owntv.core.download.DownloadServer
import tv.own.owntv.core.download.DownloadServerProfile
import tv.own.owntv.core.download.DownloadServerProfileStore
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.jellyfin.JellyfinClient
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.network.StreamHeaders
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.storage.MediaFolders
import tv.own.owntv.core.storage.MediaRoot
import tv.own.owntv.core.storage.StorageAccess

/**
 * "Download" on a Jellyfin or WebDAV file in Files. A Jellyfin film or episode that is in the
 * catalogue is queued like one from Movies or Series — listed in Downloads, played offline with its
 * reports sent later. Anything else (a home video, a track, any WebDAV file) is copied whole into the
 * download folder's `Files` folder, where Files' This device tab shows it. The copy runs in the
 * background with a notification; its sign-in is looked up when it runs and never stored with it.
 */
class FilesDownload(
    private val context: Context,
    private val db: OwnTVDatabase,
    private val manager: DownloadManager,
    private val settings: SettingsRepository,
    private val jellyfin: JellyfinClient,
    private val webdav: DownloadServer,
    private val servers: DownloadServerProfileStore,
    http: OkHttpClient,
) {
    private val transfers = http.newBuilder().callTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS).build()

    /** The file a copy is writing, by its source address, so a copy cut off by the system starts that file again rather than beside it. */
    private val unfinished = context.getSharedPreferences("files_copy", Context.MODE_PRIVATE)

    /** Whether the active profile may download at all; the apps hide the action when not. */
    suspend fun allowed(): Boolean = settings.downloadsAllowed(settings.activeProfileIdNow()).first()

    suspend fun jellyfin(source: SourceEntity, file: LocalFile) {
        val profile = settings.activeProfileIdNow()
        if (!settings.downloadsAllowed(profile).first()) return
        val id = RemoteFiles.jellyfinId(file) ?: return
        val movie = db.movieDao().findByRemote(source.id, id)
        if (movie != null) {
            manager.enqueue(profile, MediaType.MOVIE, movie.id, movie.name, movie.posterUrl, movie.streamUrl, MediaFolders.MOVIES,
                "${StorageAccess.sanitize(movie.name)}.${movie.containerExt ?: StorageAccess.extOf(movie.streamUrl)}")
            return
        }
        val episode = db.seriesDao().findEpisodeBySourceRemote(source.id, id)
        if (episode != null) {
            val show = db.seriesDao().getSeriesById(episode.seriesId)
            manager.enqueue(profile, MediaType.EPISODE, episode.id, episode.name.ifBlank { show?.name.orEmpty() }, show?.posterUrl,
                episode.streamUrl, MediaFolders.seasonDir(StorageAccess.sanitize(show?.name ?: file.title), episode.seasonNumber),
                "${StorageAccess.sanitize(episode.name.ifBlank { file.title })}.${episode.containerExt ?: StorageAccess.extOf(episode.streamUrl)}")
            return
        }
        copy(KIND_JELLYFIN, source.id.toString(), file)
    }

    suspend fun webdav(server: DownloadServerProfile, file: LocalFile) {
        if (!allowed()) return
        copy(KIND_WEBDAV, server.id, file)
    }

    /**
     * The folder copies land in, once one was made — a path, or a document inside the chosen download
     * folder. The phone lists it under This device, which otherwise shows only folders from the system picker.
     */
    suspend fun copyFolder(): String? = withContext(Dispatchers.IO) {
        when (val root = MediaRoot.of(context, settings.downloadRoot.first())) {
            is MediaRoot.Path -> java.io.File(root.dir, COPY_FOLDER).takeIf { it.isDirectory }?.path
            is MediaRoot.Tree -> runCatching {
                androidx.documentfile.provider.DocumentFile.fromTreeUri(context, root.treeUri)?.findFile(COPY_FOLDER)
                    ?.takeIf { it.isDirectory }?.uri?.toString()
            }.getOrNull()
        }
    }

    private fun copy(kind: String, server: String, file: LocalFile) {
        val work = OneTimeWorkRequestBuilder<FileCopyWorker>()
            .setInputData(workDataOf(KIND to kind, SERVER to server, LOCATION to file.location, NAME to if (RemoteFileRelay.isRemote(file.location)) "" else file.name,
                AUDIO to (file.kind == LocalFileKind.AUDIO)))
            .setConstraints(tv.own.owntv.core.network.ConnectivityObserver.anyNetwork())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("$WORK_PREFIX${file.location.hashCode()}", ExistingWorkPolicy.KEEP, work)
    }

    /**
     * Copies one file into `<download folder>/Files`. A file of that name and size already there is
     * this copy finished before; a different one keeps its name and this one is saved as `Name (2).ext`.
     * A copy that fails leaves nothing behind.
     */
    internal suspend fun run(kind: String, server: String, location: String, name: String, audio: Boolean, progress: (Long, Long) -> Unit) {
        val remote = RemoteFileRelay.isRemote(location)
        val actualName = if (remote) servers.resolve(location).second.last() else name
        val relay = if (remote) RemoteFileRelay.open(location) else null
        try {
            transfer(kind, server, location, actualName, audio, progress, relay)
        } finally {
            relay?.close()
        }
    }

    private suspend fun transfer(kind: String, server: String, location: String, name: String, audio: Boolean,
        progress: (Long, Long) -> Unit, relay: RemoteFileRelay?) {
        val request = Request.Builder()
        when (kind) {
            KIND_JELLYFIN -> {
                val source = server.toLongOrNull()?.let { db.sourceDao().getById(it) } ?: throw IOException("Jellyfin playlist is gone")
                request.url(jellyfin.downloadUrl(source, location))
                StreamHeaders.decode(jellyfin.playbackHeaders(source)).forEach { (key, value) -> request.header(key, value) }
            }
            KIND_WEBDAV -> {
                val profile = servers.byId(server) ?: throw IOException("WebDAV server is gone")
                request.url(relay?.url ?: location)
                if (relay == null) StreamHeaders.decode(webdav.readHeaders(profile)).forEach { (key, value) -> request.header(key, value) }
            }
            else -> throw IOException("Unknown copy")
        }
        withContext(Dispatchers.IO) {
            transfers.newCall(request.build()).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                val length = response.body.contentLength().takeIf { it >= 0 }
                val fileName = StorageAccess.sanitize(fileNameOf(response.header("Content-Disposition"), name, audio))
                val root = MediaRoot.of(context, settings.downloadRoot.first())
                unfinished.getString(location, null)?.let { tv.own.owntv.core.storage.MediaTarget.of(context, it)?.delete() }
                val target = (1..MAX_NAME_TRIES).firstNotNullOfOrNull { n ->
                    val dot = fileName.lastIndexOf('.').takeIf { it > 0 } ?: fileName.length
                    val candidate = if (n == 1) fileName else "${fileName.take(dot)} ($n)${fileName.drop(dot)}"
                    val child = root.child(COPY_FOLDER, candidate) ?: throw IOException("Download folder unavailable")
                    when {
                        !child.exists() || child.length() == 0L -> child
                        child.length() == length -> return@use
                        else -> null
                    }
                } ?: throw IOException("No free name")
                unfinished.edit(commit = true) { putString(location, target.stored) }
                try {
                    target.openOutput(append = false).use { output ->
                        val input = response.body.byteStream()
                        val buffer = ByteArray(BUFFER)
                        var done = 0L
                        while (true) {
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            done += count
                            progress(done, length ?: 0L)
                        }
                    }
                } catch (e: Exception) {
                    target.delete()
                    throw e
                } finally {
                    unfinished.edit(commit = true) { remove(location) }
                }
            }
        }
    }

    internal companion object {
        const val KIND = "kind"
        const val SERVER = "server"
        const val LOCATION = "location"
        const val NAME = "name"
        const val AUDIO = "audio"
        const val KIND_JELLYFIN = "jellyfin"
        const val KIND_WEBDAV = "webdav"
        private const val WORK_PREFIX = "files-copy:"
        private const val COPY_FOLDER = "Files"
        private const val MAX_NAME_TRIES = 50
        private const val BUFFER = 256 * 1024

        /** The server's own file name when it sends one, else [name] with a likely extension when it has none. */
        fun fileNameOf(disposition: String?, name: String, audio: Boolean): String {
            val sent = disposition?.let { Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(it) }
                ?.groupValues?.get(1)?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
                ?.substringAfterLast('/')?.trim()
            if (!sent.isNullOrBlank()) return sent
            return if (name.substringAfterLast('.', "").length in 2..4) name else name + if (audio) ".mp3" else ".mp4"
        }
    }
}

class FileCopyWorker(
    context: Context,
    params: WorkerParameters,
    private val downloads: FilesDownload,
    private val localeStore: LocaleStore,
    /** The shell's status pill, so a copy shows in the app like any download, not only in the shade. */
    private val activity: tv.own.owntv.core.download.DownloadActivityTracker,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val name = inputData.getString(FilesDownload.NAME) ?: return Result.failure()
        // Negative, so it never matches a catalogue download's row id.
        val id = -1L - (inputData.getString(FilesDownload.LOCATION).orEmpty().hashCode().toLong() and 0x7fffffff)
        val progress = { done: Long, total: Long -> DownloadProgress(id, name, done, total) }
        setForeground(DownloadNotifications.foregroundInfo(applicationContext, progress(0, 0), localeStore, notificationId = NOTIFICATION_ID))
        var last = 0L
        var lastPill = 0L
        return try {
            downloads.run(
                inputData.getString(FilesDownload.KIND).orEmpty(), inputData.getString(FilesDownload.SERVER).orEmpty(),
                inputData.getString(FilesDownload.LOCATION).orEmpty(), name, inputData.getBoolean(FilesDownload.AUDIO, false),
            ) { done, total ->
                val now = System.currentTimeMillis()
                // Twice a second, like a catalogue download: a fast copy reports every 256 KB.
                if (now - lastPill > 500) { lastPill = now; activity.progress(progress(done, total)) }
                if (now - last > 1_000) {
                    last = now
                    runCatching { setForegroundAsync(DownloadNotifications.foregroundInfo(applicationContext, progress(done, total), localeStore, notificationId = NOTIFICATION_ID)) }
                }
            }
            Result.success()
        } catch (_: IOException) {
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        } finally {
            activity.finished()
        }
    }

    private companion object {
        const val NOTIFICATION_ID = 4210
    }
}
