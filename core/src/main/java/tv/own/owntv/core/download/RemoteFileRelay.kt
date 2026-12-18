package tv.own.owntv.core.download

import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking

/** One listener and one revocable capability for exactly one open file. */
class RemoteFileRelay internal constructor(
    private val onUnavailable: (RemoteFileRelay) -> Unit = {},
    private val onGone: (RemoteFileRelay) -> Unit = {},
    private val onClose: () -> Unit = {},
    private val serve: (Request) -> Unit,
) : Closeable {
    private val unavailable = java.util.concurrent.atomic.AtomicBoolean()
    private val listener = ServerSocket(0, 6, InetAddress.getByName("127.0.0.1"))
    private val path = "/" + UUID.randomUUID()
    val url = "http://127.0.0.1:" + listener.localPort + path
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val pool = ThreadPoolExecutor(0, 4, 10, TimeUnit.SECONDS, SynchronousQueue()) { run ->
        Thread(run, "file-read").apply { isDaemon = true }
    }

    init {
        thread(isDaemon = true, name = "file-listener") {
            try {
                while (!listener.isClosed) {
                    val socket = listener.accept()
                    clients.add(socket)
                    try {
                        pool.execute {
                            try {
                                socket.use { handle(it) }
                            } catch (_: Exception) {
                                // The client may abort a range read when seeking.
                            } finally {
                                clients.remove(socket)
                            }
                        }
                    } catch (_: java.util.concurrent.RejectedExecutionException) {
                        // Every reader is busy: an answer lets the player retry instead of seeing a reset.
                        clients.remove(socket)
                        runCatching {
                            socket.getOutputStream().write(BUSY)
                            socket.shutdownOutput()
                        }
                        socket.close()
                    }
                }
            } catch (_: IOException) {
                close()
            }
        }
    }

    override fun close() {
        listener.close()
        pool.shutdownNow()
        clients.forEach { runCatching { it.close() } }
        onClose()
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = 5000
        val input = socket.getInputStream().buffered()
        val out = socket.getOutputStream()
        var budget = 16384
        fun line(): String {
            val text = StringBuilder()
            while (--budget >= 0) {
                val b = input.read()
                if (b == -1) throw IOException()
                if (b == 10) return text.toString().removeSuffix("\r")
                text.append(b.toChar())
            }
            throw IOException()
        }
        val fields = line().split(' ')
        if (fields.size != 3 || fields[1] != path || fields[0] !in listOf("GET", "HEAD")) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }
        var range: String? = null
        while (true) {
            val header = line()
            if (header.isEmpty()) break
            if (header.substringBefore(':').equals("Range", true)) {
                range = if (range == null) header.substringAfter(':').trim() else "invalid"
            }
        }
        val request = Request(out, fields[0] == "HEAD", range)
        try {
            serve(request)
            unavailable.set(false)
        } catch (_: Gone) {
            // The server answered, and the file is not there: moved or deleted. Not an outage, so the
            // player is told so instead of retrying a file that will not come back by waiting.
            if (!request.sent) {
                if (!listener.isClosed) onGone(this)
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            }
        } catch (_: Exception) {
            // Players routinely abort a successful range while seeking. Only signal failed opens.
            if (!request.sent && !listener.isClosed && unavailable.compareAndSet(false, true)) onUnavailable(this)
            if (!request.sent) out.write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        }
    }

    internal class Request(private val out: OutputStream, private val head: Boolean, private val range: String?) {
        var sent = false
            private set
        fun respond(size: Long, read: (ByteArray, Long, Int) -> Int) {
            require(size >= 0)
            val bounds = if (range == null) 0L until size else bounds(range, size)
            val count = bounds?.let { it.last - it.first + 1 } ?: 0L
            val status = when {
                bounds == null -> "416 Range Not Satisfiable"
                range == null -> "200 OK"
                else -> "206 Partial Content"
            }
            val headers = buildString {
                append("HTTP/1.1 $status\r\nAccept-Ranges: bytes\r\nContent-Length: $count\r\n")
                if (bounds == null) append("Content-Range: bytes */$size\r\n")
                else if (range != null) append("Content-Range: bytes ${bounds.first}-${bounds.last}/$size\r\n")
                append("Connection: close\r\n\r\n")
            }
            sent = true
            out.write(headers.toByteArray())
            if (head || bounds == null || count == 0L) return
            val data = ByteArray(256 * 1024)
            var offset = bounds.first
            while (offset <= bounds.last) {
                if (Thread.currentThread().isInterrupted) throw IOException()
                val limit = minOf(data.size.toLong(), bounds.last - offset + 1).toInt()
                val n = read(data, offset, limit)
                if (n !in 1..limit) throw IOException()
                out.write(data, 0, n)
                offset += n
            }
        }
    }

    /** The server is reachable and the file is not on it any more. */
    internal class Gone : IOException()

    companion object {
        fun isRemote(value: String?) = value?.startsWith("remote-file:") == true

        private val BUSY = "HTTP/1.1 503 Service Unavailable\r\nRetry-After: 1\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()

        internal fun bounds(range: String, size: Long): LongRange? {
            val match = Regex("bytes=([0-9]*)-([0-9]*)", RegexOption.IGNORE_CASE).matchEntire(range) ?: return null
            val (left, right) = match.destructured
            if (size <= 0) return null
            if (left.isEmpty()) {
                val suffix = right.toLongOrNull()?.takeIf { it > 0 } ?: return null
                return (size - suffix).coerceAtLeast(0) until size
            }
            val start = left.toLongOrNull()?.takeIf { it < size } ?: return null
            val end = if (right.isEmpty()) size - 1 else right.toLongOrNull() ?: return null
            return if (end < start) null else start..minOf(end, size - 1)
        }

        fun open(
            reference: String,
            onUnavailable: (RemoteFileRelay) -> Unit = {},
            onGone: (RemoteFileRelay) -> Unit = {},
        ): RemoteFileRelay {
            val smb = KeptConnection<Pair<DownloadServerProfile, String?>, SmbStorage.Opened>(
                open = { (profile, password) -> SmbStorage(profile, password).open() },
                alive = { it.connected },
            )
            return RemoteFileRelay(onUnavailable, onGone, onClose = smb::close) { request ->
                val (profile, parts, password) = runBlocking {
                    // The app's one store: it also knows files just listed in Files, before they are saved.
                    val koin = org.koin.core.context.GlobalContext.get()
                    val store = koin.get<DownloadServerProfileStore>()
                    val (profile, parts) = store.resolve(reference)
                    if (!profile.smb) {
                        koin.get<DownloadServer>().relay(profile, parts, request)
                        return@runBlocking null
                    }
                    Triple(profile, parts, store.password(profile))
                } ?: return@RemoteFileRelay
                smb.use(profile to password, sent = { request.sent }) { share ->
                    val opened = try {
                        share.folder.open(parts)
                    } catch (e: com.hierynomus.mssmb2.SMBApiException) {
                        // Object name or path not found.
                        if (e.statusCode == 0xc0000034L || e.statusCode == 0xc000003aL) throw Gone()
                        throw e
                    }
                    opened.use { file ->
                        request.respond(file.fileInformation.standardInformation.endOfFile) { bytes, offset, count ->
                            file.read(bytes, offset, 0, count)
                        }
                    }
                }
            }
        }
    }
}

/**
 * One connection kept for the life of a relay. Each player request — every seek is a new one — reuses it
 * instead of paying a fresh connect, negotiate and sign-in on the server. Requests that arrive together
 * wait for one connect rather than opening one each. A connection found dead is replaced; a request that
 * failed on a reused connection which died under it, before anything was answered, gets one fresh try, so
 * a server that closed an idle session (a film left paused) does not read as the file being unavailable.
 */
internal class KeptConnection<K, C : Closeable>(
    private val open: (K) -> C,
    private val alive: (C) -> Boolean,
) : Closeable {
    private var key: K? = null
    private var held: C? = null
    private var closed = false

    fun <T> use(key: K, sent: () -> Boolean, block: (C) -> T): T {
        val (connection, reused) = take(key)
        try {
            return block(connection)
        } catch (e: Exception) {
            if (alive(connection)) throw e
            drop(connection)
            if (!reused || sent() || Thread.currentThread().isInterrupted) throw e
        }
        val fresh = take(key).first
        try {
            return block(fresh)
        } catch (e: Exception) {
            if (!alive(fresh)) drop(fresh)
            throw e
        }
    }

    // Opens one at a time, so requests that arrive together share one connect. [close] does not take this
    // lock: the player closes the relay on its main thread, which must never wait for a slow connect.
    private val opening = Any()

    private fun take(key: K): Pair<C, Boolean> {
        synchronized(opening) { return openedOrReused(key) }
    }

    private fun openedOrReused(key: K): Pair<C, Boolean> {
        val stale = synchronized(this) {
            if (closed) throw IOException("closed")
            val current = held
            if (current != null && this.key == key && alive(current)) return current to true
            held = null
            current
        }
        stale?.let { runCatching { it.close() } }
        val opened = open(key)
        synchronized(this) {
            if (!closed) {
                this.key = key
                held = opened
                return opened to false
            }
        }
        runCatching { opened.close() }
        throw IOException("closed")
    }

    private fun drop(connection: C) {
        synchronized(this) { if (held === connection) held = null }
        runCatching { connection.close() }
    }

    override fun close() {
        val current = synchronized(this) {
            closed = true
            held.also { held = null }
        }
        current?.let { runCatching { it.close() } }
    }
}
