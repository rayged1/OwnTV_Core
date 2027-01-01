package tv.own.owntv.core.goback

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * What "go back one version" keeps on the drive, and nothing else: plain files in the app's private,
 * never backed up folder, readable before Koin, the settings or the database exist.
 *
 * - `installed.json`: the version that ran last, which is how an update is noticed;
 * - `previous.json`: the update to this version, and what became of the copy;
 * - `owntv.db` and `settings.copy`: the database and the settings as the version before left them. The other
 *   stores (customizations, guides, paired devices, unsent positions) belong to the ids of both databases and
 *   to no version, so they simply stay;
 * - `pending.json` and `changes.own`: a way back that was asked for, and what the user did since the update;
 * - `newer.db`: the database that was swapped out, kept until the merge has worked;
 * - `left.json`: the version that was left, which the updater must not offer again.
 */
internal class GoBackFiles(val folder: File, private val settings: File) {

    val databaseCopy = File(folder, "owntv.db")
    val newerDatabase = File(folder, "newer.db")
    val changes = File(folder, "changes.own")
    private val settingsCopy = File(folder, "settings.copy")
    private val installedFile = File(folder, "installed.json")
    private val previousFile = File(folder, "previous.json")
    private val pendingFile = File(folder, "pending.json")
    private val leftFile = File(folder, "left.json")
    private val startsFile = File(folder, "starts")

    data class Version(val code: Long, val name: String)

    /** [schema] is null until the database was looked at; [noRoom] says the copy did not fit. */
    data class Previous(val at: Long, val schema: Int? = null, val noRoom: Boolean = false)

    enum class Phase {
        /** Asked for: the installer has the older version, nothing has changed yet. */
        READY,

        /** The older version has started; its database is not in place yet. */
        SWAP,

        /** The older database is in place; what the user did since is not in it yet. */
        MERGE,
    }

    data class Pending(val target: Long, val left: String, val phase: Phase, val password: String?, val at: Long, val tries: Int = 0)

    var installed: Version?
        get() = read(installedFile) { Version(it.getLong("code"), it.optString("name")) }
        set(value) = write(installedFile, value?.let { JSONObject().put("code", it.code).put("name", it.name) })

    var previous: Previous?
        get() = read(previousFile) {
            Previous(it.getLong("at"), if (it.has("schema")) it.getInt("schema") else null, it.optBoolean("noRoom"))
        }
        set(value) = write(
            previousFile,
            value?.let { JSONObject().put("at", it.at).put("noRoom", it.noRoom).apply { it.schema?.let { s -> put("schema", s) } } },
        )

    var pending: Pending?
        get() = read(pendingFile) {
            Pending(
                it.getLong("target"), it.getString("left"), Phase.valueOf(it.getString("phase")),
                it.optString("password").ifEmpty { null }, it.getLong("at"), it.optInt("tries"),
            )
        }
        set(value) = write(
            pendingFile,
            value?.let {
                JSONObject().put("target", it.target).put("left", it.left).put("phase", it.phase.name)
                    .put("password", it.password.orEmpty()).put("at", it.at).put("tries", it.tries)
            },
        )

    /** The version this one came back from, null for any other. */
    var left: String?
        get() = read(leftFile) { it.getString("name") }
        set(value) = write(leftFile, value?.let { JSONObject().put("name", it) })

    /** Starts in a row that have not got as far as a working app. */
    var starts: Int
        get() = runCatching { startsFile.readText().trim().toInt() }.getOrDefault(0)
        set(value) {
            if (value == 0) startsFile.delete() else runCatching { folder.mkdirs(); startsFile.writeText(value.toString()) }
        }

    /** The settings, copied before this version has written to them. */
    fun copySettings() {
        folder.mkdirs()
        settingsCopy.delete()
        val part = File(folder, "settings.part")
        if (!settings.exists()) return
        settings.copyTo(part, overwrite = true)
        part.moveTo(settingsCopy)
    }

    /** Puts the copied settings back, whole or not at all. */
    fun restoreSettings() {
        if (!settingsCopy.exists()) return
        val part = File(settings.path + ".part")
        settingsCopy.copyTo(part, overwrite = true)
        part.moveTo(settings)
    }

    fun deleteSettingsCopy() { settingsCopy.delete() }

    fun deletePending() {
        pendingFile.delete()
        changes.delete()
    }

    /** Whole or not at all: a file cut off by a power failure would lose the way back. */
    private fun write(file: File, content: JSONObject?) {
        if (content == null) { file.delete(); return }
        folder.mkdirs()
        val part = File(folder, file.name + ".part")
        FileOutputStream(part).use { it.write(content.toString().toByteArray()); it.fd.sync() }
        part.moveTo(file)
    }

    private fun <T> read(file: File, parse: (JSONObject) -> T): T? =
        if (!file.isFile) null else runCatching { parse(JSONObject(file.readText())) }.getOrNull()
}

/** A rename that takes the place of [target], and says why when it fails. */
internal fun File.moveTo(target: File) { Files.move(toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING) }
