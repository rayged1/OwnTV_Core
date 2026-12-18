package tv.own.owntv.core.download

import android.content.Context
import tv.own.owntv.core.model.DownloadReason
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/** The ID survives edits. File references also bind the root and account to prevent redirection. */
data class DownloadServerProfile(val id: String, val name: String, val root: String, val username: String, val readOnly: Boolean = false) {
    val smb: Boolean get() = root.startsWith("smb://", true) || root.startsWith("smb3://", true)
    internal fun fileKey(parts: List<String>): String {
        val identity = JSONArray(listOf(id, root, username)).put(JSONArray(parts))
        return "remote-file:" + UUID.nameUUIDFromBytes(identity.toString().toByteArray())
    }

    override fun toString() = "DownloadServerProfile($id)"
    /** The name the user gave it, or the server's host. */
    val title: String get() = name.ifBlank { if (smb) root.substringAfter("://").substringBefore('/') else root.toHttpUrlOrNull()?.host ?: root }

    /** A password sent over plain `http://` can be read by anything on the network path. */
    val plainHttp: Boolean get() = root.startsWith("http://", ignoreCase = true)
}

/**
 * The saved download servers. Each password lives sealed with an Android Keystore key and travels
 * only in encrypted backups. The last server and folder used are remembered for the next download.
 */
class DownloadServerProfileStore(context: Context) {
    private val prefs = context.getSharedPreferences("download_server", Context.MODE_PRIVATE)
    private val lock = Mutex()
    private val _profiles = MutableStateFlow(readEntries().map(::profileOf))
    val profiles = _profiles.asStateFlow()
    private val _selected = MutableStateFlow(prefs.getString(SELECTED, null) ?: legacySelectedId())
    /** The id of the server used last. */
    val selected = _selected.asStateFlow()

    fun byId(id: String?): DownloadServerProfile? = _profiles.value.firstOrNull { it.id == id }

    private fun legacySelectedId(): String? = prefs.getString(ROOT, null)?.let { idOf(it, prefs.getString(USER, null).orEmpty()) }

    private fun profileOf(entry: JSONObject): DownloadServerProfile {
        val root = entry.getString(ROOT)
        val user = entry.optString(USER)
        return DownloadServerProfile(entry.optString(ID).ifBlank { idOf(root, user) }, entry.optString(NAME), root, user, entry.optBoolean(READ_ONLY))
    }

    private fun readEntries(): List<JSONObject> {
        val raw = prefs.getString(SERVERS, null)
        if (raw != null) {
            val rows = JSONArray(raw)
            return (0 until rows.length()).map(rows::getJSONObject)
        }
        // The first build kept a single server under top-level keys.
        val root = prefs.getString(ROOT, null) ?: return emptyList()
        return listOf(JSONObject().put(ROOT, root).put(USER, prefs.getString(USER, null).orEmpty())
            .put(PASSWORD, prefs.getString(PASSWORD, null)).put(FOLDER, JSONArray(prefs.getString(FOLDER, "[]"))))
    }

    private fun persist(entries: List<JSONObject>, selected: String?) {
        entries.forEach { if (it.optString(ID).isBlank()) it.put(ID, profileOf(it).id) }
        val editor = prefs.edit().putString(SERVERS, JSONArray(entries).toString())
            .remove(ROOT).remove(USER).remove(PASSWORD).remove(FOLDER)
        if (selected == null) editor.remove(SELECTED) else editor.putString(SELECTED, selected)
        check(editor.commit())
        _profiles.value = entries.map(::profileOf)
        _selected.value = selected
    }

    suspend fun select(id: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val rows = readEntries()
            if (rows.any { profileOf(it).id == id }) persist(rows, id)
        }
    }

    suspend fun password(profile: DownloadServerProfile): String? = withContext(Dispatchers.IO) {
        lock.withLock {
            val saved = readEntries().firstOrNull { profileOf(it).id == profile.id }
                ?.optString(PASSWORD)?.takeIf { it.isNotBlank() } ?: return@withLock null
            runCatching { unseal(saved) }.getOrNull()
        }
    }

    /** The folder last chosen on [id], or the root. */
    fun lastFolder(id: String): List<String> = readEntries().firstOrNull { profileOf(it).id == id }
        ?.optJSONArray(FOLDER)?.let(::folderSegments).orEmpty()

    suspend fun rememberFolder(id: String, segments: List<String>) = withContext(Dispatchers.IO) {
        require(segments.all(DownloadServer::validSegment))
        lock.withLock {
            val rows = readEntries()
            rows.firstOrNull { profileOf(it).id == id }?.put(FOLDER, JSONArray(segments))
            persist(rows, id)
        }
    }

    /**
     * Adds [profile], or updates the saved server with its id in place. A null [password] keeps the
     * saved one. A changed address forgets the last folder, which belonged to the old share.
     */
    suspend fun save(profile: DownloadServerProfile, password: String?, selectForDownloads: Boolean = true): DownloadServerProfile = withContext(Dispatchers.IO) {
        val validated = if (profile.smb) {
            SmbAddress.parse(profile.root)
            profile.root
        } else {
            val url = requireNotNull(profile.root.trim().toHttpUrlOrNull())
            require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null)
            url.toString()
        }
        val normalized = profile.copy(
            id = profile.id.ifBlank { UUID.randomUUID().toString() }, name = profile.name.trim(),
            root = validated.trimEnd('/'), username = profile.username.trim(),
        )
        lock.withLock {
            val rows = readEntries()
            val entry = rows.firstOrNull { profileOf(it).id == normalized.id } ?: JSONObject()
            val moved = entry.has(ROOT) && entry.optString(ROOT) != normalized.root
            if (entry.optString(ROOT) != normalized.root) entry.remove(FOLDER)
            entry.put(ID, normalized.id).put(NAME, normalized.name).put(ROOT, normalized.root).put(USER, normalized.username)
            entry.put(READ_ONLY, normalized.readOnly)
            if (password != null) entry.put(PASSWORD, seal(password))
            val selected = when {
                normalized.readOnly -> _selected.value.takeUnless { it == normalized.id }
                selectForDownloads -> normalized.id
                else -> _selected.value
            }
            persist(rows.filterNot { profileOf(it).id == normalized.id } + entry, selected)
            // The shared folder for new downloads and recordings follows the edit: a server made read
            // only, or moved to another address, stops being it, so the picker shows where files go.
            // A changed account on the same address keeps its folder.
            _destination.value?.takeIf { it.serverId == normalized.id }?.let { target ->
                when {
                    normalized.readOnly || moved -> setDestination(null, emptyList())
                    target.endpoint != null && target.endpoint != idOf(normalized.root, normalized.username) ->
                        setDestination(normalized, target.folders)
                }
            }
        }
        normalized
    }

    suspend fun remove(id: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val rows = readEntries().filterNot { profileOf(it).id == id }
            persist(rows, _selected.value.takeUnless { it == id } ?: rows.firstOrNull()?.let { profileOf(it).id })
            if (_destination.value?.serverId == id) setDestination(null, emptyList())
        }
    }

    internal suspend fun export(seal: ((String) -> JSONObject)?): JSONObject? = withContext(Dispatchers.IO) {
        lock.withLock {
            val entries = readEntries()
            val rows = entries.map { entry ->
                JSONObject(entry.toString()).apply {
                    put(ID, profileOf(entry).id)
                    val blob = remove(PASSWORD) as? String
                    // A password the Keystore can no longer open (data copied from another device) is left
                    // out rather than failing the whole backup.
                    if (seal != null && blob != null) runCatching { unseal(blob) }.getOrNull()?.let { put(PASSWORD, seal(it)) }
                }
            }
            val result = JSONObject().put(SERVERS, JSONArray(rows)).put(SELECTED, _selected.value)
            val target = destination()
            if (target == null) result.put("deviceDestination", true)
            else if (matches(target)) result.put("recordingFolder", target.store())
            result
        }
    }

    internal suspend fun restore(data: JSONObject, unseal: (Any?) -> String?) {
        val rows = data.optJSONArray(SERVERS)
        val entries = if (rows == null) listOf(data) else (0 until rows.length()).map(rows::getJSONObject)
        for (entry in entries) {
            val root = entry.optString(ROOT).takeIf { it.isNotBlank() } ?: continue
            val user = entry.optString(USER)
            val saved = save(DownloadServerProfile(entry.optString(ID).ifBlank { idOf(root, user) }, entry.optString(NAME), root, user, entry.optBoolean(READ_ONLY)),
                unseal(entry.opt(PASSWORD)))
            entry.optJSONArray(FOLDER)?.let { rememberFolder(saved.id, folderSegments(it)) }
        }
        if (data.optBoolean("deviceDestination")) {
            setDestination(null, emptyList())
        } else {
            // Previous builds stored the explicit server choice under this same key.
            ServerDownloadTarget.read(data.optString("recordingFolder"))?.takeIf(::matches)?.let {
                setDestination(byId(it.serverId), it.folders)
            }
        }
        data.optString(SELECTED).takeIf { it.isNotBlank() }?.let { select(it) }
    }

    private fun folderSegments(array: JSONArray): List<String> = (0 until array.length()).map(array::getString)
        .takeIf { it.all(DownloadServer::validSegment) }.orEmpty()

    private fun key(): SecretKey = synchronized(javaClass) {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keys.getKey(ALIAS, null) as? SecretKey) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }

    /** Null means local. Preserve the old preference key across upgrades. */
    internal fun destination(): ServerDownloadTarget? = _destination.value

    private fun readDestination(): ServerDownloadTarget? =
        prefs.getString("recordingFolder", null)?.let { encoded ->
            // Losing the keystore key must leave an explicit unavailable server, never a local fallback.
            decodeTarget(encoded) ?: ServerDownloadTarget("", emptyList(), "recording.ts", "")
        }

    private val _destination = MutableStateFlow(readDestination())
    internal val destinationFlow = _destination.asStateFlow()

    internal fun setDestination(profile: DownloadServerProfile?, path: List<String>) {
        val target = profile?.let {
            require(!it.readOnly && byId(it.id) == it && path.all(DownloadServer::validSegment))
            ServerDownloadTarget(it.id, path, "recording.ts", "", endpoint = idOf(it.root, it.username))
        }
        check(prefs.edit().putString("recordingFolder", target?.let(::encodeTarget)).commit())
        _destination.value = target
    }

    internal fun matches(target: ServerDownloadTarget): Boolean {
        val current = byId(target.serverId) ?: return false
        return !current.readOnly && (target.endpoint == null || idOf(current.root, current.username) == target.endpoint)
    }

    /**
     * The opaque reference to [parts] on [profile]. A [listed] file is only remembered in memory until
     * it is first used: a share with thousands of files would otherwise leave one saved entry each.
     */
    internal fun reference(profile: DownloadServerProfile, parts: List<String>, listed: Boolean = false): String {
        val key = profile.fileKey(parts)
        if (prefs.contains(key)) return key
        val row = JSONObject().put(ID, profile.id).put(FOLDER, JSONArray(parts)).toString()
        if (listed) synchronized(listedRefs) { listedRefs[key] = row }
        else prefs.edit().putString(key, row).apply()
        return key
    }

    private val listedRefs = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) = size > MAX_LISTED_REFS
    }

    /** Local lookup for the system save dialog. Never expose the server path or credentials. */
    fun exportFileName(key: String): String? =
        runCatching { resolve(key).second.last() }.getOrNull()

    internal fun resolve(key: String): Pair<DownloadServerProfile, List<String>> {
        require(key.startsWith("remote-file:"))
        val saved = prefs.getString(key, null) ?: synchronized(listedRefs) { listedRefs.remove(key) }?.also {
            // First use of a listed file: from now on history, resume and copies may hold it.
            prefs.edit().putString(key, it).apply()
        }
        val row = JSONObject(saved ?: throw DownloadServer.Failure(DownloadReason.FOLDER_UNAVAILABLE))
        val profile = byId(row.getString(ID))
            ?: throw DownloadServer.Failure(DownloadReason.FOLDER_UNAVAILABLE)
        val parts = folderSegments(row.getJSONArray(FOLDER))
        if (parts.isEmpty() || profile.fileKey(parts) != key) throw DownloadServer.Failure(DownloadReason.FOLDER_UNAVAILABLE)
        return profile to parts
    }

    internal fun encodeTarget(target: ServerDownloadTarget): String {
        val profile = byId(target.serverId)
        val snapshot = if (target.endpoint != null || profile == null) target else
            target.copy(endpoint = idOf(profile.root, profile.username))
        return ServerDownloadTarget.PREFIX + seal(snapshot.store())
    }

    internal fun decodeTarget(value: String?): ServerDownloadTarget? {
        if (!isServerDownload(value)) return null
        val body = requireNotNull(value).removePrefix(ServerDownloadTarget.PREFIX)
        return if (body.startsWith("{")) ServerDownloadTarget.read(value)
        else runCatching { ServerDownloadTarget.read(unseal(body)) }.getOrNull()
    }

    private fun seal(secret: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val bytes = cipher.iv + cipher.doFinal(secret.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    private fun unseal(blob: String): String {
        val bytes = Base64.decode(blob, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        return String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
    }

    private companion object {
        const val ALIAS = "owntv_download_server_auth"
        const val SERVERS = "servers"
        const val SELECTED = "selected"
        const val ID = "id"
        const val NAME = "name"
        const val ROOT = "root"
        const val READ_ONLY = "readOnly"
        const val USER = "username"
        const val PASSWORD = "password"
        const val FOLDER = "folder"
        const val MAX_LISTED_REFS = 4096

        /** A server saved before servers had ids gets one from its address and user, the same every time. */
        fun idOf(root: String, user: String): String = UUID.nameUUIDFromBytes("$root\n$user".toByteArray()).toString()
    }
}
