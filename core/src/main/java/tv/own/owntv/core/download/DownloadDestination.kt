package tv.own.owntv.core.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import tv.own.owntv.core.R
import tv.own.owntv.core.model.DownloadReason

/**
 * Shared destination picker for future downloads and recordings. Browsing alone changes nothing.
 */
class DownloadDestination(
    private val manager: DownloadManager,
    private val server: DownloadServer,
    private val profiles: DownloadServerProfileStore,
) {
    sealed interface Step {
        /** This device, each saved server, and Add server. */
        data object Choose : Step

        /** The saved servers, to edit or remove (Settings › Downloads). */
        data object Manage : Step

        /** Adding a server ([original] null) or editing one; [from] null = opened on its own (Sources, Files), closed by Back and Save. */
        data class Edit(val original: DownloadServerProfile?, val from: Step?) : Step

        /** Folders inside [path] on [server]. */
        data class Browse(val server: DownloadServerProfile, val path: List<String>, val folders: List<String>) : Step

    }

    /** A line under the panel; [error] is drawn in the error colour. */
    data class Message(val text: Int, val error: Boolean)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _step = MutableStateFlow<Step?>(null)
    val step: StateFlow<Step?> = _step.asStateFlow()
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()
    private val _message = MutableStateFlow<Message?>(null)
    val message: StateFlow<Message?> = _message.asStateFlow()
    private var work: Job? = null
    /** The parent of the folder shown could not be read, so the next Back leaves the folders. */
    private var parentFailed = false

    val servers = profiles.profiles
    val selectedServer = profiles.destinationFlow.map { it?.serverId }
    private var devicePicker: (() -> Unit)? = null
    /** Null selects device storage. An empty label means the configured share is unavailable. */
    val locationLabel = kotlinx.coroutines.flow.combine(profiles.destinationFlow, servers) { target, available ->
        target?.let {
            val profile = available.firstOrNull { it.id == target.serverId }
            if (profile == null || !profiles.matches(target)) ""
            else (listOf(profile.title) + target.folders).joinToString(" / ")
        }
    }

    /** Server downloads stopped by an offline server, waiting for [answerFallback]. */
    val fallback = manager.serverFallback

    /** Saves the stopped server downloads on this device ([local]), or leaves them failed for a later Retry. */
    fun answerFallback(local: Boolean) = manager.chooseFallback(local)

    /** Set while the picker is open for the stopped server downloads: the folder chosen in it is where they go. */
    private var moving = false

    /**
     * The third answer: the download folder picker, and the stopped downloads go to the folder chosen
     * there. Closed without a choice, the question is asked again.
     */
    fun answerFallbackElsewhere() {
        chooseLocation()
        moving = true
    }

    fun chooseLocation(onDevice: (() -> Unit)? = null) {
        devicePicker = onDevice
        go(Step.Choose)
    }

    fun manage() {
        devicePicker = null
        go(Step.Manage)
    }

    private fun go(step: Step?) {
        work?.cancel()
        parentFailed = false
        _busy.value = false
        _message.value = null
        _step.value = step
    }

    /** One step back: a folder to its parent, a form to where it was opened from, the first step closes. */
    fun back() {
        when (val step = _step.value) {
            is Step.Browse -> if (step.path.isEmpty() || parentFailed) go(Step.Choose) else run {
                try {
                    openNow(step.server, step.path.dropLast(1), fallbackToRoot = false)
                } catch (e: DownloadServer.Failure) {
                    parentFailed = true
                    throw e
                }
            }
            is Step.Edit -> go(step.from)
            Step.Choose, Step.Manage, null -> close()
        }
    }

    fun close() {
        devicePicker = null
        moving = false
        go(null)
    }

    fun chooseDevice() {
        val pick = devicePicker
        val move = moving
        close()
        if (pick != null) pick() else profiles.setDestination(null, emptyList())
        if (move) manager.moveFallback()
    }

    fun chooseServer(profile: DownloadServerProfile) {
        val active = profiles.destination()?.takeIf { it.serverId == profile.id }
        open(profile, active?.folders ?: profiles.lastFolder(profile.id), fallbackToRoot = true)
    }

    fun addServer() = edit(null)

    /** Opens the form over the step shown; with the panel closed, the form stands alone and Back or Save closes it. */
    fun edit(profile: DownloadServerProfile?) {
        go(Step.Edit(profile, _step.value?.takeUnless { it is Step.Edit }))
    }

    /** Credentials sent to a plain `http://` address travel unencrypted. */
    fun plainHttpCredentials(root: String, username: String): Boolean =
        root.trim().startsWith("http://", ignoreCase = true) && username.isNotBlank()

    /** Checks the form against the server: it answers, the account may write, a test file can be renamed. */
    fun test(name: String, root: String, username: String, password: String, readOnly: Boolean = false) {
        val editing = (_step.value as? Step.Edit)?.original
        run {
            checked(editing, name, root, username, password, readOnly)
            _message.value = Message(R.string.settings_sources_test_ok, error = false)
        }
    }

    /** Tests and saves the form; open a new writable server when choosing a folder. */
    fun save(name: String, root: String, username: String, password: String, readOnly: Boolean = false) {
        val step = _step.value as? Step.Edit ?: return
        run {
            val saved = store(step.original, password, checked(step.original, name, root, username, password, readOnly))
            if (step.from == null) go(null)
            else if (step.from == Step.Manage) go(Step.Manage)
            else if (saved.readOnly) go(Step.Choose)
            else openNow(saved, emptyList(), fallbackToRoot = false)
        }
    }

    fun remove(profile: DownloadServerProfile) {
        run {
            profiles.remove(profile.id)
            manager.serverRemoved(profile.id)
            go((_step.value as? Step.Edit)?.let { if (it.from == null) null else Step.Manage } ?: Step.Manage)
        }
    }

    /** Opens the folder named [folder] inside the one shown. */
    fun open(folder: String) {
        val step = _step.value as? Step.Browse ?: return
        open(step.server, step.path + folder)
    }

    fun createFolder(name: String) {
        val step = _step.value as? Step.Browse ?: return
        val folder = name.trim()
        if (!DownloadServer.validSegment(folder)) return
        run {
            server.createFolder(step.server, step.path, folder)
            load(step.server, step.path + folder)
        }
    }

    /** Validate the folder before making it the shared destination. */
    fun useFolder() {
        val step = _step.value as? Step.Browse ?: return
        run {
            if (step.server.readOnly) throw DownloadServer.Failure(DownloadReason.REFUSED, 403)
            server.test(step.server, profiles.password(step.server), step.path)
            profiles.rememberFolder(step.server.id, step.path)
            profiles.setDestination(step.server, step.path)
            if (moving) manager.moveFallback()
            close()
        }
    }

    private fun open(profile: DownloadServerProfile, path: List<String>, fallbackToRoot: Boolean = false) {
        run { openNow(profile, path, fallbackToRoot) }
    }

    private suspend fun openNow(profile: DownloadServerProfile, path: List<String>, fallbackToRoot: Boolean) {
        try {
            load(profile, path)
        } catch (e: DownloadServer.Failure) {
            // The folder used last time is gone: start at the root.
            if (!fallbackToRoot || e.status != 404 || path.isEmpty()) throw e
            load(profile, emptyList())
        }
    }

    private suspend fun load(profile: DownloadServerProfile, path: List<String>) {
        val folders = server.folders(profile, path)
        parentFailed = false
        _step.value = Step.Browse(profile, path, folders)
    }

    /**
     * The same test, and with [save] the same save, for a form outside this panel (Add source). A new
     * server is saved without becoming the download folder. Returns the line to show under the form,
     * or null once saved.
     */
    suspend fun submit(name: String, root: String, username: String, password: String, readOnly: Boolean, save: Boolean): Message? =
        try {
            val tested = checked(null, name, root, username, password, readOnly)
            if (save) {
                store(null, password, tested)
                null
            } else {
                Message(R.string.settings_sources_test_ok, error = false)
            }
        } catch (e: DownloadServer.Failure) {
            Message(messageOf(e), error = true)
        } catch (_: IllegalArgumentException) {
            Message(R.string.download_server_bad_address, error = true)
        }

    /** The form's profile and password once the server has accepted them. */
    private suspend fun checked(
        original: DownloadServerProfile?, name: String, root: String, username: String, password: String, readOnly: Boolean,
    ): Pair<DownloadServerProfile, String?> {
        val profile = profileOf(original, name, root, username).copy(readOnly = readOnly)
        val pass = passwordFor(original, root, username, password)
        server.test(profile, pass)
        return profile to pass
    }

    /** An empty password field on an edit keeps the saved one. */
    private suspend fun store(original: DownloadServerProfile?, typed: String, tested: Pair<DownloadServerProfile, String?>): DownloadServerProfile {
        val (profile, pass) = tested
        return profiles.save(profile, if (typed.isNotEmpty() || original == null || pass == null) pass.orEmpty() else null,
            selectForDownloads = false)
    }

    private fun profileOf(original: DownloadServerProfile?, name: String, root: String, username: String) =
        DownloadServerProfile(original?.id.orEmpty(), name.trim(), root.trim(), username.trim())

    /** An empty password field keeps the saved password, as long as the address and user are unchanged. */
    private suspend fun passwordFor(original: DownloadServerProfile?, root: String, username: String, typed: String): String? =
        typed.takeIf { it.isNotEmpty() }
            ?: original?.takeIf { it.root == root.trim().trimEnd('/') && it.username == username.trim() }?.let { profiles.password(it) }

    /** One action at a time; its failure becomes the message under the panel. */
    private fun run(block: suspend () -> Unit) {
        if (_busy.value) return
        work = scope.launch {
            _busy.value = true
            _message.value = null
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: DownloadServer.Failure) {
                _message.value = Message(messageOf(e), error = true)
            } catch (_: IllegalArgumentException) {
                _message.value = Message(R.string.download_server_bad_address, error = true)
            } finally {
                _busy.value = false
            }
        }
    }

    internal companion object {
        fun messageOf(e: DownloadServer.Failure): Int = when {
            e.status == 426 -> R.string.server_protection_failed
            e.status == 401 -> R.string.download_server_auth_failed
            e.status == 403 -> R.string.download_server_no_permission
            e.reason == DownloadReason.NO_SPACE -> R.string.download_server_full
            e.reason == DownloadReason.CONNECTION_LOST -> R.string.sync_error_unreachable
            else -> R.string.download_server_no_folder
        }
    }
}
