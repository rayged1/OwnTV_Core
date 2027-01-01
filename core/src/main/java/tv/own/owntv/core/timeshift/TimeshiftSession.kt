package tv.own.owntv.core.timeshift

import tv.own.owntv.core.recording.DashPosition
import tv.own.owntv.core.recording.HlsPosition
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * One channel's timeshift buffer on disk: a folder of short pieces, the oldest dropped as the
 * newest arrive, and any number of readers following it — each reader is a player watching from some
 * piece onwards, at the live edge or behind it.
 *
 * **Readers block, they never see "the end".** A reader that reaches the piece still being written
 * waits for more, exactly as a network socket waits for the provider; that is what lets a paused player
 * resume from the saved copy and lets the live edge play with no added delay. Only [close] ends a reader.
 *
 * Thread-safe: one writer (the downloader) and blocking readers (the local server's threads) share
 * [lock]. Wall times are the viewer's clock: a piece starts where the previous one ended, re-anchored to
 * arrival after a gap, so a burst of bytes never compresses minutes of television into a second.
 */
class TimeshiftSession(
    /** Unguessable, and part of every URL, so a stale URL can never reach a newer buffer. */
    val token: String,
    /** Which channel this is the buffer of (the controller's key). */
    val channelKey: String,
    private val dir: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    enum class Container(val extension: String, val mimeType: String) {
        TS("ts", "video/mp2t"),
        FMP4("mp4", "video/mp4"),
    }

    class Piece(
        val index: Long,
        val file: File,
        val wallStartMs: Long,
        val arrivedAtMs: Long,
        val gapBefore: Boolean,
    ) {
        @Volatile var bytes: Long = 0
        /** How much of [bytes] the session's running total has already accounted for. */
        @Volatile var countedBytes: Long = 0
        @Volatile var durationMs: Long = 0
        /** When its newest bytes came. */
        @Volatile var lastBytesAtMs: Long = arrivedAtMs
        @Volatile var complete: Boolean = false

        /**
         * A dropped connection closed this piece early, so its tail is whatever bytes happened to be in
         * flight — half a packet, half a frame. Readers still play it if they are already inside it (the
         * head is good and the bytes after it are the only ones that exist), but nothing may *start* here:
         * measured 2026-12-14 7:55 on the Pixel, a rewind landed on a torn piece and ExoPlayer answered
         * `ERROR_CODE_PARSING_CONTAINER_MALFORMED` from its first byte.
         */
        @Volatile var torn: Boolean = false
    }

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN") // wait/notifyAll need a java.lang.Object
    private val lock = Object()
    private val pieces = ArrayDeque<Piece>()
    private var nextIndex = 0L
    private var out: OutputStream? = null
    private var pendingGap = false
    @Volatile private var closed = false
    private var lastGrowthMs: Long? = null
    @Volatile internal var downloading = false
    @Volatile internal var reconnecting = false

    /** Milliseconds without media during a stall, zero while healthy, null without a running copy.
     * The live edge of an open piece keeps moving even when the provider stops sending bytes. */
    fun stalledForMs(): Long? = synchronized(lock) {
        if (closed || !downloading) return@synchronized null
        val age = lastGrowthMs?.let { (clock() - it).coerceAtLeast(0) } ?: return@synchronized null
        // A playlist can be silent for several target durations before its first retry.
        if (reconnecting || age >= 12_000L) age.coerceAtLeast(1L) else 0L
    }

    @Volatile var container: Container = Container.TS
        private set
    private val bytesPulled = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * Every byte this session ever wrote, including pieces already pruned and bytes re-fetched after a
     * rewind. The report's "data pulled" line prints it: on a hotspot, "412 MB in fourteen minutes" and
     * "412 MB in three hours" are different stories and only this counter can tell them apart.
     */
    val totalBytesPulled: Long get() = bytesPulled.get()


    /**
     * The stream clock (MPEG-TS PCR, ms) of the newest saved picture, or null when nothing is saved or the
     * stream has no such clock. A reconnect skips what it already has up to here — see [TsCutter].
     */
    @Volatile var savedPcrMs: Long? = null

    /**
     * Whether the connection that wrote the saved copy flagged random-access keyframes. A stream that
     * never sets the flag cannot wait for one on resume; a stream known to set it keeps waiting.
     */
    @Volatile var savedStreamFlaggedRandomAccess: Boolean = true

    /**
     * How far the channel's HLS playlist has been saved. Kept when the pieces are dropped (a new init
     * segment): it says what the provider was already asked for, not what is still on disk.
     */
    internal val hls = HlsPosition()

    /** The same for a DASH channel. */
    internal val dash = DashPosition()

    private var initFile: File? = null
    private var initBytes: ByteArray? = null

    private val readers = AtomicInteger(0)
    /** Players reading this buffer right now. Zero for a while means nobody is watching (see the manager). */
    val readerCount: Int get() = readers.get()
    @Volatile var lastReaderLeftMs: Long = clock()
        private set

    /** Called on the reader threads when the count changes, so the manager can react without polling. */
    @Volatile var onReadersChanged: (() -> Unit)? = null

    /**
     * Called on a reader's thread when that reader steps over a hole in the chain: the feed dropped, the
     * writer marked a gap, and the only bytes past it are live. [lostMs] is how much broadcast the hole
     * swallowed.
     *
     * This is a report, not a decision — the reader carries on, because the bytes after a hole are the
     * only ones that exist. Without it the picture simply jumps forward by the whole hole with nothing
     * in the log to say why: on 2026-12-08 a 28 s leap took a deliberate 30 s rewind back to the live
     * edge and the exported report still read "0 rejoins · never rejoined the broadcast".
     */
    @Volatile var onGapCrossed: ((lostMs: Long) -> Unit)? = null

    init {
        dir.mkdirs()
    }

    // --- Writer side (the downloader) --------------------------------------------------------------

    /**
     * What the pieces are, and for fragmented MP4 the initialisation segment every reader is given first.
     * A different init mid-buffer (the provider changed codec) cannot be joined to the old pieces, so the
     * buffer starts over.
     */
    fun setContainer(value: Container, init: ByteArray? = null) = synchronized(lock) {
        val changed = container != value || (init != null && initBytes != null && !initBytes!!.contentEquals(init))
        if (changed && pieces.isNotEmpty()) dropAllLocked()
        container = value
        if (init != null && (initBytes == null || changed)) {
            initBytes = init
            initFile = File(dir, "init.mp4").also { it.writeBytes(init) }
        }
        lock.notifyAll()
    }

    /** The connection broke; the next piece follows a hole. */
    fun markGap() = synchronized(lock) { pendingGap = true }

    /** Delete every saved piece but stay open: readers wait for the next piece, as at a new buffer's start. */
    fun discardSaved() = synchronized(lock) {
        dropAllLocked()
        // With nothing kept there is nothing to repeat: the channel starts as if tuned afresh.
        hls.main.restart()
        dash.tracks.forEach { it.restart() }
        lock.notifyAll()
    }

    fun beginPiece() = synchronized(lock) {
        finishOpenPieceLocked(durationMs = null)
        val now = clock()
        val previous = pieces.lastOrNull()
        val gap = pendingGap || previous == null
        val wallStart = if (gap) now else previous.wallStartMs + previous.durationMs
        val index = nextIndex++
        val piece = Piece(
            index = index,
            file = File(dir, index.toString().padStart(10, '0') + "." + container.extension),
            wallStartMs = wallStart,
            arrivedAtMs = now,
            gapBefore = pendingGap && previous != null,
        )
        pendingGap = false
        out = BufferedOutputStream(piece.file.outputStream(), WRITE_BUFFER)
        pieces.addLast(piece)
        lock.notifyAll()
    }

    /** A piece is being written; false after a drop or a park closed it. */
    val hasOpenPiece: Boolean get() = synchronized(lock) { out != null }

    fun write(bytes: ByteArray, offset: Int, length: Int) {
        val stream = synchronized(lock) { out } ?: return
        stream.write(bytes, offset, length)
    }

    /** Make what has been written visible to readers. Called after every network read. */
    fun flush() {
        synchronized(lock) {
            val stream = out ?: return
            stream.flush()
            pieces.lastOrNull()?.let {
                val size = it.file.length()
                it.lastBytesAtMs = clock()
                if (size > it.bytes) {
                    lastGrowthMs = it.lastBytesAtMs
                    reconnecting = false
                }
                it.bytes = size
                countBytesLocked(it)
            }
            lock.notifyAll()
        }
    }

    /** Close the running piece at [durationMs] of television; null measures it on the wall clock. */
    fun endPiece(durationMs: Long?) = synchronized(lock) {
        finishOpenPieceLocked(durationMs)
        lock.notifyAll()
    }

    /**
     * Close the running piece because the connection broke under it, and mark it torn.
     *
     * The bytes already saved are kept — they are real television, and the piece's head plays — but the
     * tail is whatever was in flight, so [Piece.torn] keeps every new reader from starting there. The
     * bytes after it are live, so the next piece follows a hole (see [markGap]).
     */
    fun endTornPiece() = synchronized(lock) {
        val wasOpen = out != null
        finishOpenPieceLocked(durationMs = null)
        // Only a piece that was actually being written can be torn; the last saved one is whole.
        if (wasOpen) pieces.lastOrNull()?.torn = true
        pendingGap = true
        lock.notifyAll()
    }

    private fun finishOpenPieceLocked(durationMs: Long?) {
        val stream = out ?: return
        runCatching { stream.flush(); stream.close() }
        out = null
        pieces.lastOrNull()?.let { piece ->
            piece.bytes = piece.file.length()
            countBytesLocked(piece)
            // Closed without a measured length (a broken connection): the wall clock is all there is, up to
            // the last bytes. The silence before the connection was given up belongs to the hole behind it.
            piece.durationMs = durationMs ?: (piece.lastBytesAtMs - piece.arrivedAtMs).coerceAtLeast(0)
            piece.complete = true
        }
    }

    /**
     * Add what [piece] has grown by to the session's running total.
     *
     * The report prints this as "data pulled": what the stream actually cost on a metered link. It only
     * ever grows — a piece that rolls out of the window does not refund its bytes, and a piece re-fetched
     * after a rewind is paid for twice, because it was. Called with [lock] held.
     */
    private fun countBytesLocked(piece: Piece) {
        val now = piece.bytes
        val counted = piece.countedBytes
        if (now > counted) {
            piece.countedBytes = now
            bytesPulled.addAndGet(now - counted)
        }
    }

    /** Drop what the window and the storage floor no longer allow. Returns how many pieces went. */
    fun trim(windowMs: Long, usableBytes: Long = dir.usableSpace): Int = synchronized(lock) {
        val list = pieces.toList()
        val drop = TimeshiftRules.piecesToDrop(
            durationsMs = list.map { durationOfLocked(it) },
            sizes = list.map { it.bytes },
            windowMs = windowMs,
            usableBytes = usableBytes,
        )
        repeat(drop) { pieces.removeFirst().file.delete() }
        drop
    }

    // --- Timeline ----------------------------------------------------------------------------------

    private fun durationOfLocked(piece: Piece): Long =
        if (piece.complete) piece.durationMs else (clock() - piece.arrivedAtMs).coerceAtLeast(0)

    val isEmpty: Boolean get() = synchronized(lock) { pieces.isEmpty() }

    /** The piece a player at the live edge starts from — the one being written. */
    fun livePieceIndex(): Long? = synchronized(lock) { pieces.lastOrNull()?.index }

    /**
     * The segments a media playlist may list, oldest first, at most [window] of them.
     *
     * Complete pieces only — a piece still being written has a half-packet tail, so listing it would let a
     * player begin inside a broken segment. Torn pieces are skipped for the same reason. [from] null means
     * "the live window"; otherwise the window starts at the first listed piece at or after it.
     */
    fun playlistSegments(from: Long?, window: Int): List<HlsPlaylist.Segment> = synchronized(lock) {
        val complete = pieces.filter { it.complete && !it.torn }
        if (complete.isEmpty()) return emptyList()
        val start = if (from == null) {
            (complete.size - window).coerceAtLeast(0)
        } else {
            complete.indexOfFirst { it.index >= from }.takeIf { it >= 0 } ?: return emptyList()
        }
        complete.drop(start).take(window).map { HlsPlaylist.Segment(it.index, durationOfLocked(it).coerceAtLeast(1)) }
    }

    /**
     * The playlist for [from], waiting up to [timeoutMs] for the first piece to close.
     *
     * A freshly opened copy holds one piece still being written, and a playlist may never list an open
     * piece (its tail is a half-written packet). Handing the player the byte stream until one piece
     * closes and moving it onto the playlist a second later is two loads with a seam between them — the
     * tune opens the growing `.ts`, shows a frame, and then the player is torn down and reopened on the
     * playlist. The player is given the playlist from the start instead, and the server holds the
     * request for the second or two the first cut needs (measured 2026-12-20: 2.0 s from the tune to
     * the first closed piece). Null when nothing closed in [timeoutMs] or the session closed — the
     * caller answers 503 and the player retries.
     *
     * Waits on the session's own monitor, which [beginPiece] and [endPiece] notify, so the cut wakes
     * this the moment it happens; the deadline is real elapsed time, not [clock], so a test's frozen
     * clock cannot spin the wait.
     */
    fun awaitPlaylist(from: Long?, timeoutMs: Long): List<HlsPlaylist.Segment>? {
        val deadlineNs = System.nanoTime() + timeoutMs * 1_000_000L
        synchronized(lock) {
            while (!closed) {
                val segments = playlistSegments(from, HlsPlaylist.WINDOW)
                if (segments.isNotEmpty()) return segments
                val leftMs = (deadlineNs - System.nanoTime()) / 1_000_000L
                if (leftMs <= 0) return null
                lock.wait(leftMs)
            }
            return null
        }
    }

    /** The wall-clock instant the oldest saved picture belongs to. */
    fun oldestWallMs(): Long? = synchronized(lock) { pieces.firstOrNull()?.wallStartMs }

    /** The wall-clock instant of the newest saved picture. */
    fun liveEdgeWallMs(): Long? = synchronized(lock) { pieces.lastOrNull()?.let { it.wallStartMs + durationOfLocked(it) } }

    /**
     * "Live" for this buffer: its newest picture, but never later than now. A provider answers a new
     * connection with a burst of what it already had — often 20–30 s of a `.ts` channel, and the three
     * segments an HLS player starts with — so the saved copy runs that far *ahead* of the clock. An
     * ordinary player plays that burst too and is still called live, so the copy measures behind-live
     * from the clock, not from its own edge.
     */
    fun playableEdgeWallMs(): Long? = liveEdgeWallMs()?.coerceAtMost(clock())

    /** Where piece [index] starts on the wall clock, or null once it has been dropped. */
    fun wallStartOf(index: Long): Long? = synchronized(lock) { pieces.firstOrNull { it.index == index }?.wallStartMs }

    /**
     * The wall-clock instant of the picture at [positionMs] inside the document served from [from].
     *
     * A player's position is measured from the **first segment of the document it loaded**, and that
     * first segment does not stand still: once the ring trims, [playlistSegments] lists from the oldest
     * piece still held, so the same position is handed back against a window that has moved forward.
     * The copy's clock is therefore "the piece under the playhead plus the offset inside it", walked over
     * the window as it is served *now* — never the open's own anchor plus a position that re-bases
     * underneath it. Measured 2026-12-20 on the onn: the window head advanced 1033 → 1059 in 55 s while
     * every document held 40 segments, and the figure built from the open's anchor stood still for the
     * rest of the session (148 metered silences in 5 h) over a picture that never stalled.
     *
     * Null only when nothing is listed, which is the caller's cue to fall back.
     */
    fun wallAt(from: Long?, positionMs: Long): Long? {
        val segments = playlistSegments(from, HlsPlaylist.WINDOW)
        if (segments.isEmpty()) return null
        var walked = 0L
        for (segment in segments) {
            val start = wallStartOf(segment.index) ?: continue
            val offset = positionMs - walked
            if (offset < segment.durationMs) return start + offset.coerceAtLeast(0)
            walked += segment.durationMs
        }
        // Past the last listed segment: the player has not refreshed yet and holds a longer document
        // than the ring lists. Keep counting from the listed edge instead of dropping the figure.
        val last = segments.last()
        val start = wallStartOf(last.index) ?: return null
        return start + last.durationMs + (positionMs - walked)
    }

    /**
     * The piece holding wall-clock instant [wallMs]; the oldest when that has already been dropped.
     *
     * A torn piece is returned as itself on purpose: a rewind aimed at it still lands in the right part
     * of the broadcast, and the reader walks forward to the next playable piece when it opens (see
     * [startIndexLocked]). Walking forward here would name a piece that does not exist yet, and the
     * stream would wait for it.
     */
    fun pieceAt(wallMs: Long, watchingWallMs: Long? = null): Long? = synchronized(lock) {
        val at = pieces.indexOfLast { it.wallStartMs <= wallMs }
        val piece = pieces.getOrNull(at) ?: return pieces.firstOrNull()?.index
        val next = pieces.getOrNull(at + 1)?.takeIf { it.gapBefore } ?: return piece.index
        if (wallMs < piece.wallStartMs + durationOfLocked(piece)) return piece.index
        val stuck = watchingWallMs != null && wallMs < watchingWallMs && watchingWallMs - next.wallStartMs < MIN_STEP_MS
        if (stuck) piece.index else next.index
    }

    /**
     * The piece a **stream may be opened on** for wall-clock instant [wallMs].
     *
     * Different question from [pieceAt], and the one every caller that hands ExoPlayer an address
     * actually needs: a torn piece cannot begin a stream, because its tail is mid-packet and the
     * parser rejects the whole piece (measured 2026-12-14 4:32:20 on the S22: a rejoin aimed at a torn
     * piece answered `ERROR_CODE_PARSING_CONTAINER_MALFORMED` and cost the channel its last rung).
     * This walks forward to the first piece that can start playback; [pieceAt] deliberately does not,
     * because a rewind must still name the right part of the broadcast.
     */
    fun startablePieceAt(wallMs: Long): Long? = synchronized(lock) {
        val wanted = pieces.lastOrNull { it.wallStartMs <= wallMs }?.index
            ?: pieces.firstOrNull()?.index
            ?: return null
        startableFromLocked(wanted)
    }

    /**
     * [index], or the first later piece that can start a stream; null when nothing saved can.
     *
     * Null is the honest answer when every piece from here on was cut off mid-write — the caller has
     * nothing to open and must not name a piece that does not exist yet.
     */
    fun startableFrom(index: Long): Long? = synchronized(lock) { startableFromLocked(index) }

    /**
     * The newest piece at or before [wallMs] that can start a stream — what a *resume* wants.
     *
     * A resume walks backwards rather than forwards: the user asked for where they were, and the newest
     * whole piece before that spot is still "where they were" to within a piece. Walking forward from a torn
     * tail would instead run off the end of the ring and land at the live edge, which on 2026-12-14 was the
     * difference between resuming and losing the position.
     */
    fun startableAtOrBefore(wallMs: Long): Long? {
        synchronized(lock) {
            var index = pieces.lastOrNull { it.wallStartMs <= wallMs }?.index
                ?: pieces.firstOrNull()?.index
                ?: return null
            while (true) {
                val piece = pieces.firstOrNull { it.index == index } ?: return null
                if (!piece.torn) return index
                index = pieces.lastOrNull { it.index < index }?.index ?: return null
            }
        }
    }

    /**
     * The piece a stream may START on: [wanted], or the first later piece that is not torn.
     *
     * A torn piece cannot begin a stream (its tail is mid-packet), so a rewind that lands on one walks
     * forward to the next piece instead — the same walk a reader does when it opens a buffer.
     */
    private fun startIndexLocked(wanted: Long): Long {
        var index = wanted
        while (true) {
            val piece = pieces.firstOrNull { it.index == index } ?: return index
            if (!piece.torn) return index
            index++
        }
    }

    /** [startIndexLocked], but null instead of naming a piece that does not exist yet. */
    private fun startableFromLocked(wanted: Long): Long? {
        var index = wanted
        while (true) {
            val piece = pieces.firstOrNull { it.index == index } ?: return null
            if (!piece.torn) return index
            index++
        }
    }

    /** Wall-clock spans that hold nothing (the connection was down), oldest first. */
    fun gaps(): List<LongRange> = synchronized(lock) {
        val list = pieces.toList()
        list.zipWithNext().mapNotNull { (a, b) ->
            val end = a.wallStartMs + durationOfLocked(a)
            if (b.gapBefore && b.wallStartMs > end) end until b.wallStartMs else null
        }
    }

    /** Wait until the first piece exists, or the session closed. False when closed. */
    fun awaitFirstPiece(timeoutMs: Long): Boolean = synchronized(lock) {
        val until = clock() + timeoutMs
        while (!closed && (pieces.isEmpty() || pieces.last().bytes == 0L && !pieces.last().complete)) {
            val left = until - clock()
            if (left <= 0) return false
            lock.wait(minOf(left, WAIT_SLICE_MS))
        }
        !closed
    }

    // --- Reader side (the local server) ------------------------------------------------------------

    /**
     * A stream of this buffer from piece [fromIndex] onwards — null is the live edge, resolved now, so a
     * player that reconnects by itself rejoins the edge rather than where it first started — blocking at
     * the live edge. For fragmented MP4 the initialisation segment comes first. A piece already dropped
     * starts at the oldest instead.
     */
    fun open(fromIndex: Long?): InputStream = Reader(fromIndex)

    /**
     * Where the newest reader's stream starts on the wall clock. The player's position counts from
     * there, whichever way it (re)opened the buffer — which makes "what is on screen" exact even after an
     * engine reconnects on its own.
     */
    @Volatile var readingFromWallMs: Long? = null
        private set

    private inner class Reader(fromIndex: Long?) : InputStream() {
        private var index = synchronized(lock) {
            val first = pieces.firstOrNull()?.index ?: 0L
            // After a hole (a parked buffer, a dropped connection) the live edge is the piece still to
            // come. Starting on the last saved one would play it and then jump by the whole hole in the
            // stream's own timestamps, which a player counts as buffered and waits out with no picture.
            val live = if (pendingGap) nextIndex else pieces.lastOrNull()?.let { newest ->
                val edge = minOf(newest.wallStartMs + durationOfLocked(newest), clock())
                pieces.lastOrNull { it.wallStartMs <= edge }?.index ?: newest.index
            }
            val start = startIndexLocked((fromIndex ?: live ?: 0L).coerceAtLeast(first))
            readingFromWallMs = pieces.firstOrNull { it.index == start }?.wallStartMs ?: clock()
            start
        }
        private var input: FileInputStream? = null
        private var readInPiece = 0L
        /** Whether this reader has been given any picture yet — a reader that STARTS after a hole is not
         *  crossing one, it simply begins on the far side of it. */
        private var readAny = false
        /** A piece opened under [lock] whose hole is reported on the next loop turn, outside the lock. */
        private var justOpened: Piece? = null
        private var init: ByteArray? = synchronized(lock) { if (container == Container.FMP4) initBytes else null }
        private var initPos = 0
        private var done = false

        init {
            readers.incrementAndGet()
            onReadersChanged?.invoke()
        }

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            init?.let { head ->
                val n = minOf(len, head.size - initPos)
                System.arraycopy(head, initPos, b, off, n)
                initPos += n
                if (initPos >= head.size) init = null
                return n
            }
            while (!done) {
                justOpened?.let { piece ->
                    // Outside the lock on purpose: the handler reads the session back.
                    justOpened = null
                    reportHole(piece)
                }
                val stream = input ?: openPiece() ?: return -1
                val n = stream.read(b, off, len)
                if (n > 0) {
                    readInPiece += n
                    readAny = true
                    return n
                }
                // At the end of what is on disk: the next piece, or wait for this one to grow.
                synchronized(lock) {
                    val piece = pieces.firstOrNull { it.index == index }
                    when {
                        closed -> return -1
                        piece == null -> advance() // dropped under us while we were reading it
                        piece.complete && readInPiece >= piece.bytes -> advance()
                        piece.bytes > readInPiece -> Unit // grew since our read — read again
                        else -> lock.wait(WAIT_SLICE_MS)
                    }
                }
            }
            return -1
        }

        /** Open piece [index], or the oldest if it is gone; waits while it does not exist yet. */
        private fun openPiece(): FileInputStream? = synchronized(lock) {
            while (!closed && !done) {
                val first = pieces.firstOrNull()
                if (first != null && index < first.index) index = first.index
                val piece = pieces.firstOrNull { it.index == index }
                if (piece != null) {
                    readInPiece = 0
                    justOpened = piece
                    val stream = runCatching { FileInputStream(piece.file) }.getOrNull()
                    if (stream != null) {
                        input = stream
                        return stream
                    }
                    index++ // dropped between the lookup and the open
                    continue
                }
                lock.wait(WAIT_SLICE_MS)
            }
            null
        }

        private fun advance() {
            runCatching { input?.close() }
            input = null
            index++
        }

        /**
         * This reader has just stepped into a piece that follows a hole: say how much broadcast the hole
         * swallowed. Called outside [lock] so the handler can read the session back.
         */
        private fun reportHole(piece: Piece) {
            if (!readAny || !piece.gapBefore) return
            val lost = synchronized(lock) {
                val previous = pieces.lastOrNull { it.index < piece.index } ?: return
                (piece.wallStartMs - (previous.wallStartMs + durationOfLocked(previous))).coerceAtLeast(0L)
            }
            if (lost > 0) onGapCrossed?.invoke(lost)
        }

        override fun close() {
            if (done) return
            done = true
            runCatching { input?.close() }
            input = null
            if (readers.decrementAndGet() == 0) lastReaderLeftMs = clock()
            onReadersChanged?.invoke()
        }
    }

    // --- Lifetime ----------------------------------------------------------------------------------

    val isClosed: Boolean get() = closed

    /** Stop everything and delete the folder. Readers get end-of-stream. */
    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            runCatching { out?.close() }
            out = null
            dropAllLocked()
            initFile?.delete()
            runCatching { dir.deleteRecursively() } // the walk throws if the folder vanishes under it
            lock.notifyAll()
        }
    }

    private fun dropAllLocked() {
        savedPcrMs = null
        savedStreamFlaggedRandomAccess = true
        runCatching { out?.close() }
        out = null
        pieces.forEach { it.file.delete() }
        pieces.clear()
    }

    private companion object {
        const val WRITE_BUFFER = 64 * 1024
        const val WAIT_SLICE_MS = 250L
        /** A step back that would move the picture by less than this does nothing the viewer can see. */
        const val MIN_STEP_MS = 3_000L
    }
}
