package tv.own.owntv.core.download

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.RequestBody
import okio.buffer
import okio.sink
import tv.own.owntv.core.model.DownloadReason

internal class SmbAddress private constructor(val host: String, val share: String, val base: List<String>, val encrypted: Boolean) {
    fun path(parts: List<String>): String {
        require(parts.all(::valid))
        return (base + parts).joinToString("\\")
    }

    companion object {
        fun valid(value: String) = DownloadServer.validSegment(value) &&
            value.none { it in ":*?\"<>|" } && !value.endsWith('.') && !value.endsWith(' ')

        fun parse(root: String): SmbAddress {
            val prefix = root.substringBefore("://").lowercase()
            require(prefix == "smb" || prefix == "smb3")
            val raw = root.substringAfter("://")
            require('\\' !in raw && '@' !in raw.substringBefore('/') && ':' !in raw.substringBefore('/'))
            val url = requireNotNull(("https://" + raw).toHttpUrlOrNull())
            val parts = url.pathSegments.dropLastWhile(String::isEmpty)
            require(url.query == null && url.fragment == null && parts.isNotEmpty() && parts.all(::valid))
            require(raw.trimEnd('/').count { it == '/' } == parts.size)
            return SmbAddress(url.host, parts.first(), parts.drop(1), prefix == "smb3")
        }
    }
}

internal class SmbStorage(private val profile: DownloadServerProfile, private val password: String?) {
    private val address = SmbAddress.parse(profile.root)

    companion object {
        /**
         * Throws [DownloadServer.Failure] unless [profile]'s host takes a connection within [seconds].
         * The SMB library opens its socket with no connect timeout, so a host that is off waits for the
         * system's own, minutes on some networks.
         */
        suspend fun reach(profile: DownloadServerProfile, seconds: Long) = kotlinx.coroutines.withContext(Dispatchers.IO) {
            val host = SmbAddress.parse(profile.root).host
            try {
                runInterruptible {
                    java.net.Socket().use { it.connect(java.net.InetSocketAddress(host, SMB_PORT), (seconds * 1000).toInt()) }
                }
            } catch (_: IOException) {
                throw DownloadServer.Failure(DownloadReason.CONNECTION_LOST)
            }
        }

        private const val SMB_PORT = 445
    }

    suspend fun <T> access(block: SmbFolder.() -> T): T = connected {
        runInterruptible { block() }
    }

    suspend fun <T> connected(block: suspend SmbFolder.() -> T): T = kotlinx.coroutines.withContext(Dispatchers.IO) {
        // Set once the session's protection is checked: a failure after that is the network or the
        // server, never "the protection this share needs is unavailable".
        var protectedSession = false
        try {
            open { protectedSession = true }.use { it.folder.block() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: DownloadServer.Failure) {
            throw e
        } catch (e: SMBApiException) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            android.util.Log.w("SmbStorage", "SMB request failed: status=0x" + java.lang.Long.toHexString(e.statusCode))
            val code = when (e.statusCode) {
                0xc000006dL -> 401
                0xc0000022L -> 403
                0xc0000034L, 0xc000003aL -> 404
                0xc000007fL -> 507
                else -> 400
            }
            throw DownloadServer.Failure(if (code == 507) DownloadReason.NO_SPACE else DownloadReason.FOLDER_UNAVAILABLE, code)
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            // A cancel interrupts the blocking call, which smbj reports as its own error: it stays a cancel.
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (e is com.hierynomus.smbj.common.SMBRuntimeException && address.encrypted && !protectedSession) {
                throw DownloadServer.Failure(DownloadReason.REFUSED, 426)
            }
            throw DownloadServer.Failure(DownloadReason.CONNECTION_LOST)
        }
    }

    /**
     * Blocking: connects, signs in, checks the session's protection and opens the share. [checked] runs
     * once that protection has been accepted. The caller closes what it gets back.
     */
    fun open(checked: () -> Unit = {}): Opened {
        val client = SMBClient(SmbSecurity.config(address.encrypted))
        val closeables = ArrayList<AutoCloseable>()
        closeables += client
        try {
            val connection = client.connect(address.host).also { closeables += it }
            val user = profile.username
            val secret = password.orEmpty().toCharArray()
            val session = try {
                connection.authenticate(AuthenticationContext(user.substringAfter('\\'), secret, user.substringBefore('\\', "")))
            } finally {
                secret.fill('\u0000')
            }
            closeables += session
            val encrypted = session.shouldEncryptData() && connection.negotiatedProtocol.dialect.isSmb3x
            if (!SmbSecurity.accept(address.encrypted, session.isSigningRequired, encrypted)) {
                throw DownloadServer.Failure(DownloadReason.REFUSED, 426)
            }
            checked()
            val share = (session.connectShare(address.share) as DiskShare).also { closeables += it }
            return Opened(SmbFolder(share, address), connection, closeables)
        } catch (e: Throwable) {
            closeables.asReversed().forEach { runCatching { it.close() } }
            throw e
        }
    }

    /** An open share: closing it closes the share, the session, the connection and the client, in that order. */
    class Opened internal constructor(
        internal val folder: SmbFolder,
        private val connection: com.hierynomus.smbj.connection.Connection,
        private val closeables: List<AutoCloseable>,
    ) : java.io.Closeable {
        val connected: Boolean get() = connection.isConnected
        override fun close() = closeables.asReversed().forEach { runCatching { it.close() } }
    }
}

internal class SmbFolder(private val disk: DiskShare, private val address: SmbAddress) {
    fun entries(path: List<String>) = disk.list(address.path(path)).mapNotNull { item ->
        if (!SmbAddress.valid(item.fileName) || item.fileAttributes and 1024L != 0L) return@mapNotNull null
        val folder = item.fileAttributes and 16L != 0L
        DownloadServer.Entry(item.fileName, folder, item.endOfFile.takeUnless { folder }, item.lastWriteTime.toEpochMillis())
    }

    fun mkdir(parts: List<String>) = disk.mkdir(address.path(parts))

    fun open(parts: List<String>) = disk.openFile(address.path(parts), setOf(AccessMask.GENERIC_READ),
        null, SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, setOf(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE))

    private fun create(parts: List<String>) = disk.openFile(address.path(parts),
        setOf(AccessMask.GENERIC_WRITE, AccessMask.FILE_READ_ATTRIBUTES, AccessMask.DELETE), null, emptySet(),
        SMB2CreateDisposition.FILE_CREATE, setOf(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE))

    fun probe(path: List<String>) {
        val name = ".owntv-" + UUID.randomUUID()
        create(path + name).use { file ->
            try {
                file.rename(address.path(path + "$name.test"), false)
            } finally {
                file.deleteOnClose()
            }
        }
        if (disk.fileExists(address.path(path + "$name.test"))) throw DownloadServer.Failure(DownloadReason.REFUSED, 403)
    }

    fun deleteRecording(parts: List<String>, bytes: Long) {
        val path = address.path(parts)
        if (!disk.fileExists(path)) return
        disk.openFile(path, setOf(AccessMask.FILE_READ_ATTRIBUTES, AccessMask.DELETE), null, emptySet(),
            SMB2CreateDisposition.FILE_OPEN, setOf(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE,
                SMB2CreateOptions.FILE_OPEN_REPARSE_POINT)).use { file ->
            val info = file.fileInformation
            if (info.standardInformation.endOfFile != bytes || info.basicInformation.fileAttributes and 1024L != 0L)
                throw DownloadServer.Failure(DownloadReason.REFUSED, 412)
            file.deleteOnClose()
        }
    }

    fun remove(parts: List<String>) {
        val path = address.path(parts)
        if (disk.fileExists(path)) disk.rm(path)
    }

    /**
     * The unfinished file of a recording. Shared with everyone: when the network drops, the server keeps the
     * file open for the lost connection for minutes, and an exclusive one could then neither be written on
     * nor get its final name.
     */
    fun recording(target: ServerDownloadTarget, existing: Boolean) = disk.openFile(
        address.path(target.folders + target.partialName),
        setOf(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE, AccessMask.DELETE),
        null, SMB2ShareAccess.ALL,
        if (existing) SMB2CreateDisposition.FILE_OPEN else SMB2CreateDisposition.FILE_OPEN_IF,
        setOf(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE, SMB2CreateOptions.FILE_OPEN_REPARSE_POINT),
    )

    fun capacity() = disk.shareInformation.callerFreeSpace

    fun publish(target: ServerDownloadTarget): Pair<String, Long> {
        val name = freeName(target)
        return recording(target, existing = true).use { file ->
            val length = file.fileInformation.standardInformation.endOfFile
            if (length < tv.own.owntv.core.recording.RecordingRules.MIN_PLAYABLE_BYTES) throw IOException()
            file.rename(address.path(target.folders + name), false)
            name to length
        }
    }

    private fun freeName(target: ServerDownloadTarget): String {
        val dirs = target.folders
        val wanted = target.fileName
        val dot = wanted.lastIndexOf('.').takeIf { it > 0 } ?: wanted.length
        val name = (1..50).asSequence().map { n ->
            if (n == 1) wanted else wanted.take(dot) + " ($n)" + wanted.drop(dot)
        }.firstOrNull { !disk.fileExists(address.path(dirs + it)) }
            ?: throw DownloadServer.Failure(DownloadReason.FOLDER_UNAVAILABLE)
        return name
    }

    fun upload(target: ServerDownloadTarget, length: Long?, body: RequestBody): String {
        val dirs = target.folders
        for (i in 1..dirs.size) {
            val path = address.path(dirs.take(i))
            if (!disk.folderExists(path)) disk.mkdir(path)
        }
        if (length != null && capacity() < length) throw DownloadServer.Failure(DownloadReason.NO_SPACE, 507)
        val name = freeName(target)
        val partial = dirs + target.partialName
        remove(partial)
        try {
            create(partial).use { file ->
                file.outputStream.sink().buffer().use { sink ->
                    body.writeTo(sink)
                    sink.flush()
                }
                file.flush()
                if (length != null && file.fileInformation.standardInformation.endOfFile != length) throw IOException()
                file.rename(address.path(dirs + name), false)
            }
        } catch (e: Exception) {
            // A failed transfer leaves no hidden partial behind on the share; a retry sends it again.
            runCatching { remove(partial) }
            throw e
        }
        return name
    }
}
