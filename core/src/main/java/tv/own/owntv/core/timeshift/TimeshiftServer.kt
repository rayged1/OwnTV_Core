package tv.own.owntv.core.timeshift

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Serves timeshift buffers to the players over loopback HTTP.
 *
 * Both engines already play a live `.ts` (or fragmented-MP4) stream over HTTP better than anything
 * else, so the saved copy is handed to them in exactly that shape: `GET /<token>/<piece>` streams the
 * buffer from that piece onwards and never ends while the channel is saved. A rewind is a new request
 * at an earlier piece — the same "open the stream at a point" the catch-up rewind already does.
 *
 * Bound to 127.0.0.1 only and every URL carries the session's unguessable token, so nothing else on the
 * network, and no stale URL, can read a buffer. One thread per request; there are at most a handful
 * (the player, its occasional reopen).
 */
object TimeshiftServer {

    private val sessions = ConcurrentHashMap<String, TimeshiftSession>()
    @Volatile private var socket: ServerSocket? = null

    fun register(session: TimeshiftSession) {
        sessions[session.token] = session
        ensureStarted()
    }

    fun unregister(session: TimeshiftSession) {
        sessions.remove(session.token, session)
    }

    /** The address a player opens to watch [session] from piece [fromIndex], or from the live edge (null). */
    fun urlFor(session: TimeshiftSession, fromIndex: Long?): String {
        val port = ensureStarted()
        return "http://$HOST:$port/${session.token}/${fromIndex ?: LIVE}.${session.container.extension}"
    }

    /**
     * The media-playlist address for [session], starting at [fromIndex] or at the live window.
     *
     * This is what ExoPlayer is given: a document whose segments have declared durations, instead of one
     * growing file whose duration it believes is frozen (androidx/media #320).
     */
    fun playlistUrlFor(session: TimeshiftSession, fromIndex: Long?): String {
        val port = ensureStarted()
        return "http://$HOST:$port/${session.token}/${fromIndex ?: LIVE}.m3u8"
    }

    /** True for an address this server hands out — so a proxy or a URL rewrite leaves it alone. */
    fun isLocal(url: String?): Boolean = url != null && url.startsWith("http://$HOST:")

    /** Two addresses of the same buffer (different start pieces) — one channel continuing, not a zap. */
    fun sameBuffer(a: String?, b: String?): Boolean =
        isLocal(a) && isLocal(b) && a!!.substringBeforeLast('/') == b!!.substringBeforeLast('/')

    @Synchronized
    private fun ensureStarted(): Int {
        socket?.takeIf { !it.isClosed }?.let { return it.localPort }
        val server = ServerSocket(0, BACKLOG, InetAddress.getByName(HOST))
        socket = server
        thread(name = "owntv-timeshift-server", isDaemon = true) {
            // However the loop ends, the socket is closed with it: left open, its port was handed out for
            // the rest of the run with nothing accepting on it. The next [urlFor] starts a new one.
            try {
                while (!server.isClosed) {
                    val client = try {
                        server.accept()
                    } catch (_: IOException) {
                        break
                    }
                    thread(name = "owntv-timeshift-client", isDaemon = true) { serve(client) }
                }
            } finally {
                runCatching { server.close() }
            }
        }
        return server.localPort
    }

    private fun serve(client: Socket) {
        client.use { s ->
            runCatching {
                s.tcpNoDelay = true
                // Bounds the wait for the request only: after it, this side only writes. A connection that
                // never sends one would otherwise hold its thread for the rest of the run.
                s.soTimeout = requestTimeoutMs
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
                val requestLine = reader.readLine() ?: return
                // Drain the headers; nothing in them changes the answer (a Range is answered with the whole stream).
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }
                val parts = requestLine.split(' ')
                val out = s.getOutputStream()
                val target = parts.getOrNull(1)?.trim('/')?.split('/')
                val session = target?.getOrNull(0)?.let { sessions[it] }
                val file = target?.getOrNull(1) ?: ""
                val name = file.substringBefore('.')
                // A playlist request asks for the document ExoPlayer can seek in, not for a byte stream. It was
                // answered with MPEG-TS here, which is why the app's own retry produced "Input does not start
                // with the #EXTM3U header" (Pixel, 2026-12-14 7:55:41). The extension was already the only
                // difference between the two requests.
                val wantsPlaylist = file.endsWith(".m3u8", ignoreCase = true)
                val from = name?.toLongOrNull()
                if (parts.firstOrNull() !in METHODS || session == null || (from == null && name != LIVE) || session.isClosed) {
                    out.write(NOT_FOUND.toByteArray(Charsets.ISO_8859_1))
                    return
                }
                if (wantsPlaylist) {
                    // A cold copy has no closed piece yet: hold the playlist request for the second or
                    // two the first cut needs instead of handing the player a growing `.ts` and pulling
                    // it onto the playlist a moment later. One open, no seam; the cost is a slower first
                    // picture. Nothing closed in the hold still answers 503 (the player retries).
                    val segments = session.awaitPlaylist(from, playlistHoldMs)
                    if (segments == null) {
                        // Nothing complete yet: a live player must retry rather than be handed a document with
                        // no segments, which some players treat as the end of the stream.
                        out.write(BUSY.toByteArray(Charsets.ISO_8859_1))
                        return
                    }
                    val body = HlsPlaylist.text(segments).toByteArray(Charsets.UTF_8)
                    val playlistHeader =
                        "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${body.size}\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n"
                    out.write(playlistHeader.toByteArray(Charsets.ISO_8859_1))
                    if (parts[0] != HEAD_METHOD) out.write(body)
                    out.flush()
                    return
                }
                val header = "HTTP/1.1 200 OK\r\nContent-Type: ${session.container.mimeType}\r\n" +
                    "Cache-Control: no-cache\r\nConnection: close\r\n\r\n"
                out.write(header.toByteArray(Charsets.ISO_8859_1))
                if (parts[0] == HEAD_METHOD) return
                session.open(from).use { input ->
                    val buffer = ByteArray(COPY_BYTES)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        out.flush()
                    }
                }
            }
            // A player that closes its socket (a seek, a zap, a stop) ends here with a broken pipe: normal.
        }
    }

    /** How long a connection may take to send its request; a player sends it at once. */
    @Volatile internal var requestTimeoutMs = 10_000

    /**
     * How long a playlist request waits for a cold copy's first piece to close.
     *
     * The first piece is cut at [TsCutter.FIRST_PIECE_MS] (1.2 s of stream clock) on the next
     * keyframe; measured 2026-12-20 at 2.0 s from the tune to the closed piece. 3 s covers a 2 s GOP
     * with margin and stays well inside the streaming client's 10 s read timeout. It runs out only on
     * a copy that never sent enough to close a piece — the answer is still 503 and the player retries.
     */
    @Volatile internal var playlistHoldMs = 3_000L

    private const val HOST = "127.0.0.1"
    private const val LIVE = "live"
    private const val BACKLOG = 8
    private const val COPY_BYTES = 64 * 1024
    private const val HEAD_METHOD = "HEAD"
    private val METHODS = setOf("GET", HEAD_METHOD)
    private const val NOT_FOUND = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"

    /** Nothing complete to list yet. A live player must come back rather than be given an empty playlist. */
    private const val BUSY = "HTTP/1.1 503 Service Unavailable\r\nRetry-After: 1\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
}
