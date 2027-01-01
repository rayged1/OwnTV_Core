package tv.own.owntv.core.files

import android.content.Context
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tv.own.owntv.core.R
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.download.DownloadServer
import tv.own.owntv.core.download.DownloadServerProfile
import tv.own.owntv.core.download.DownloadServerProfileStore
import tv.own.owntv.core.jellyfin.JellyfinClient
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.storage.StorageAccess

/**
 * Files' Manage panel, one copy for both apps: the folders the active profile added, removing one,
 * and adding more — pick a kind, a server (a Jellyfin playlist or a saved WebDAV server), then browse
 * to a folder and add it, as many in a row as the user likes. Each app only draws [step]; the phone
 * adds a device folder through the system picker and [addDevice] instead of browsing here.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FilePlacePicker(
    context: Context,
    private val settings: SettingsRepository,
    sources: SourceDao,
    servers: DownloadServerProfileStore,
    private val jellyfin: JellyfinClient,
    private val webdav: DownloadServer,
) {
    private val app = context.applicationContext

    /** A folder while browsing: [id] is a path (device), an item id (Jellyfin) or a folder name (WebDAV). */
    data class Folder(val id: String, val name: String)

    sealed interface Step {
        /** The added folders, each with Remove, and Add. */
        data object Places : Step

        /** This device, Jellyfin or WebDAV. */
        data object Kinds : Step

        /** The Jellyfin playlists or WebDAV servers to add a folder from, and adding a new one. */
        data class Servers(val kind: FilePlaceKind) : Step

        /**
         * Folders inside the last of [trail] on [server] (a Jellyfin playlist's row id, a WebDAV server's
         * id, empty for this device); [trail] empty is the top — libraries, the server's top folder, or
         * this device's storage.
         */
        data class Browse(
            val kind: FilePlaceKind,
            val server: String,
            val serverName: String,
            val trail: List<Folder>,
            val folders: List<Folder>,
        ) : Step
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _step = MutableStateFlow<Step?>(null)
    val step: StateFlow<Step?> = _step.asStateFlow()
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()
    /** A string resource under the panel when the last action failed. */
    private val _error = MutableStateFlow<Int?>(null)
    val error: StateFlow<Int?> = _error.asStateFlow()
    private val _selected = MutableStateFlow<Set<String>>(emptySet())
    /** The ticked folders of the list shown, by [Folder.id]; cleared on every move, so ticks never cross folders. */
    val selected: StateFlow<Set<String>> = _selected.asStateFlow()
    private var work: Job? = null
    /** The parent of the folder shown could not be read, so the next Back leaves the folders. */
    private var parentFailed = false

    val places: Flow<FilePlaces> = settings.activeFilePlaces

    /** The active profile's signed-in Jellyfin playlists. */
    val jellyfinSources: Flow<List<SourceEntity>> = settings.activeProfileId.flatMapLatest { profile ->
        sources.observeForProfile(profile).map { list -> list.filter { it.type == SourceType.JELLYFIN && !it.password.isNullOrBlank() } }
    }

    val webdavServers: StateFlow<List<DownloadServerProfile>> = servers.profiles

    fun open() = go(Step.Places)

    fun close() = go(null)

    fun add() = go(Step.Kinds)

    /** Device folders are browsed here on the TV; the phone uses the system picker and [addDevice]. */
    fun choose(kind: FilePlaceKind) {
        if (kind == FilePlaceKind.DEVICE) browse(Step.Browse(kind, "", app.getString(R.string.download_to_device), emptyList(), emptyList()))
        else go(Step.Servers(kind))
    }

    fun chooseJellyfin(source: SourceEntity) =
        browse(Step.Browse(FilePlaceKind.JELLYFIN, source.id.toString(), source.name, emptyList(), emptyList()))

    fun chooseWebdav(server: DownloadServerProfile) =
        browse(Step.Browse(FilePlaceKind.WEBDAV, server.id, server.title, emptyList(), emptyList()))

    /** Opens [folder] inside the one shown. */
    fun open(folder: Folder) {
        val step = _step.value as? Step.Browse ?: return
        browse(step.copy(trail = step.trail + folder))
    }

    /** One step back: a folder to its parent, the top of a server to the server list, the rest to the list of places. */
    fun back() {
        when (val step = _step.value) {
            is Step.Browse -> when {
                step.trail.isNotEmpty() && !parentFailed -> browse(step.copy(trail = step.trail.dropLast(1)))
                step.kind == FilePlaceKind.DEVICE -> go(Step.Kinds)
                else -> go(Step.Servers(step.kind))
            }
            is Step.Servers -> go(Step.Kinds)
            Step.Kinds -> go(Step.Places)
            Step.Places, null -> close()
        }
    }

    /**
     * The place "Add this folder" adds for [step], or null where there is nothing to add: the top of
     * this device's storage list and of a Jellyfin account (its libraries) are lists, not folders.
     */
    fun placeOf(step: Step.Browse): FilePlace? {
        val current = step.trail.lastOrNull()
        return when (step.kind) {
            FilePlaceKind.DEVICE -> current?.let { FilePlace(FilePlaceKind.DEVICE, it.id, it.name) }
            FilePlaceKind.JELLYFIN -> current?.let { folder ->
                val source = jellyfinSource ?: return null
                FilePlace(FilePlaceKind.JELLYFIN, folder.id, folder.name, source.url, source.username.orEmpty())
            }
            FilePlaceKind.WEBDAV -> FilePlace(FilePlaceKind.WEBDAV, step.trail.joinToString("/") { it.id },
                current?.name ?: step.serverName, step.server)
        }
    }

    /** Adds the folder shown; the panel stays open so more can be added. */
    fun addThis() {
        val step = _step.value as? Step.Browse ?: return
        val place = placeOf(step) ?: return
        scope.launch { settings.updateFilePlaces { it.plus(place) } }
    }

    /** The place a folder listed in [step] would be, so a list can show which ones are already in Files. */
    fun placeFor(step: Step.Browse, folder: Folder): FilePlace? = when (step.kind) {
        FilePlaceKind.DEVICE -> FilePlace(FilePlaceKind.DEVICE, folder.id, folder.name)
        FilePlaceKind.JELLYFIN -> jellyfinSource?.let { FilePlace(FilePlaceKind.JELLYFIN, folder.id, folder.name, it.url, it.username.orEmpty()) }
        FilePlaceKind.WEBDAV -> FilePlace(FilePlaceKind.WEBDAV, (step.trail + folder).joinToString("/") { it.id }, folder.name, step.server)
    }

    /** Ticks or unticks a folder of the list shown. */
    fun toggle(folder: Folder) {
        _selected.value = _selected.value.let { if (folder.id in it) it - folder.id else it + folder.id }
    }

    /** Ticks every folder shown that is not in Files yet — or, when they all are ticked, clears the ticks. */
    fun toggleAll(places: FilePlaces) {
        val step = _step.value as? Step.Browse ?: return
        val open = step.folders.filter { folder -> placeFor(step, folder)?.let { place -> places.places.none { it.sameAs(place) } } == true }
            .map { it.id }.toSet()
        _selected.value = if (open.isNotEmpty() && _selected.value.containsAll(open)) emptySet() else open
    }

    /** Adds every ticked folder in one go; the panel stays where it is. */
    fun addSelected() {
        val step = _step.value as? Step.Browse ?: return
        val picked = step.folders.filter { it.id in _selected.value }.mapNotNull { placeFor(step, it) }
        _selected.value = emptySet()
        if (picked.isEmpty()) return
        scope.launch { settings.updateFilePlaces { places -> picked.fold(places) { all, place -> all.plus(place) } } }
    }

    /** The phone's system picker granted [location]; it is added as a device folder named [name]. */
    fun addDevice(location: String, name: String) {
        scope.launch { settings.updateFilePlaces { it.plus(FilePlace(FilePlaceKind.DEVICE, location, name)) } }
    }

    fun remove(place: FilePlace) {
        scope.launch { settings.updateFilePlaces { it.minus(place) } }
    }

    private var jellyfinSource: SourceEntity? = null

    private fun browse(target: Step.Browse) {
        work?.cancel()
        _error.value = null
        _selected.value = emptySet()
        _busy.value = true
        work = scope.launch {
            try {
                val folders = when (target.kind) {
                    FilePlaceKind.DEVICE -> deviceFolders(target.trail.lastOrNull()?.id)
                    FilePlaceKind.JELLYFIN -> {
                        val source = settingsSource(target.server) ?: throw IOException("Jellyfin playlist is gone")
                        jellyfinSource = source
                        jellyfin.children(source, target.trail.lastOrNull()?.id).filter { it.isFolder }.map { Folder(it.id, it.name) }
                    }
                    FilePlaceKind.WEBDAV -> {
                        val server = webdavServers.value.firstOrNull { it.id == target.server } ?: throw IOException("WebDAV server is gone")
                        webdav.folders(server, target.trail.map { it.id }).map { Folder(it, it) }
                    }
                }
                parentFailed = false
                _step.value = target.copy(folders = folders)
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                unavailable(target)
            } catch (_: SecurityException) {
                unavailable(target)
            } finally {
                _busy.value = false
            }
        }
    }

    private fun unavailable(target: Step.Browse) {
        _error.value = R.string.files_folder_unavailable
        val shown = _step.value
        if (shown !is Step.Browse) _step.value = target
        else if (target.trail.size < shown.trail.size) parentFailed = true
    }

    private suspend fun settingsSource(id: String): SourceEntity? {
        val rowId = id.toLongOrNull() ?: return null
        return jellyfinSourcesNow().firstOrNull { it.id == rowId }
    }

    private suspend fun jellyfinSourcesNow(): List<SourceEntity> = jellyfinSources.first()

    /** [path] null = this device's storage (internal, USB, …); otherwise the visible subfolders of [path]. */
    private suspend fun deviceFolders(path: String?): List<Folder> = withContext(Dispatchers.IO) {
        if (path == null) {
            val access = StorageAccess.hasStorageAccess(app)
            return@withContext StorageAccess.storageRoots(app).filter { access || it.kind == StorageAccess.RootKind.APP }.map { root ->
                Folder(root.file.path, when (root.kind) {
                    StorageAccess.RootKind.INTERNAL -> app.getString(R.string.content_storage_internal)
                    StorageAccess.RootKind.REMOVABLE -> root.volumeName ?: app.getString(R.string.content_storage_removable)
                    StorageAccess.RootKind.APP -> app.getString(R.string.content_storage_app)
                })
            }
        }
        val children = File(path).listFiles() ?: throw IOException("Folder unavailable")
        children.filter { it.isDirectory && !it.name.startsWith('.') }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
            .map { Folder(it.path, it.name) }
    }

    private fun go(step: Step?) {
        work?.cancel()
        parentFailed = false
        _busy.value = false
        _error.value = null
        _selected.value = emptySet()
        _step.value = step
    }
}
