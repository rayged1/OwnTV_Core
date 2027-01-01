package tv.own.owntv.core.timeshift

/**
 * Cuts a live MPEG-TS byte stream into timeshift pieces that each play on their own.
 *
 * A piece must be a valid place to *start* a stream, because a rewind opens the buffer at a piece
 * boundary. So a cut is made only where a decoder can begin — on a video packet flagged as a random
 * access point (a keyframe) — and every new piece opens with the most recent PAT and PMT, the two
 * tables a demuxer needs before it can find any stream at all. A piece's length is measured with the
 * stream's own clock (PCR), so a burst of bytes (an HLS segment fetched in half a second) still counts
 * as the six seconds of television it is.
 *
 * **Joining a copy that already has pictures** ([resumeAfterPcrMs]): a provider answers a new connection
 * with a burst of what it already sent — 20–30 s of a `.ts` channel. Saved behind the copy's last piece,
 * that replay makes the stream's clock step backwards, and a player reading across the join fills its
 * buffer with frames it counts as already played and stalls. So everything up to that stream-clock value
 * is dropped, and the first piece starts on the next keyframe after it.
 *
 * Pure: bytes in, packets and cut decisions out through [Sink]. No I/O, no clock of its own except the
 * [wallClock] fallback for a stream that carries no PCR at all.
 */
class TsCutter(
    private val targetMs: Long = TARGET_PIECE_MS,
    /**
     * The first piece is cut sooner than the rest.
     *
     * A copy with nothing in it is served to the player as its raw byte stream until a piece closes, and
     * a stream that arrives slower than realtime runs that read dry: measured on the S22 (2026-12-20) the
     * provider delivered the first 2 s of media in 7 s, the picture drained its 2 s and froze for another
     * 2 s before the piece closed. Cutting the first piece at 1.2 s puts a playlist under the player
     * before that happens, and costs the rest of the session nothing.
     */
    private val firstPieceMs: Long = FIRST_PIECE_MS,
    /** The stream clock (ms) of the newest picture already saved; null for a copy with nothing in it. */
    private val resumeAfterPcrMs: Long? = null,
    /**
     * Whether the saved copy was written from a stream that flagged random-access keyframes. A
     * stream that never flags them cannot be asked to wait for a flag on resume.
     */
    private val savedStreamFlaggedRandomAccess: Boolean = true,
    /**
     * For a source that repeats more than a provider's usual burst: given the first stream-clock value of this
     * connection, the value up to which it is saved already. Null, or null from it: [resumeAfterPcrMs] decides.
     */
    private val savedUntil: ((firstPcrMs: Long) -> Long?)? = null,
    private val wallClock: () -> Long = System::currentTimeMillis,
) {
    /** Where the packets go. [cut] closes the running piece and opens the next. */
    interface Sink {
        fun write(bytes: ByteArray, offset: Int, length: Int)
        /** The running piece is complete and lasted [durationMs]; the next packet starts a new one. */
        fun cut(durationMs: Long)
    }

    private val carry = ByteArray(PACKET)
    private var carried = 0

    /** Pieces handed to the sink so far: the first one is cut at [firstPieceMs]. */
    private var piecesCut = 0

    private var patPacket: ByteArray? = null
    private var pmtPacket: ByteArray? = null
    private var pmtPid = -1
    private var videoPid = -1
    /** Any PES stream, for a radio channel that has no video to cut on. */
    private var firstPesPid = -1
    private var sawRandomAccess = false

    private var pieceStartPcrMs = -1L
    private var lastPcrMs = -1L
    private var pieceStartWallMs = -1L

    /** Still inside the provider's replay of what the copy already holds (see [resumeAfterPcrMs]). */
    private var skippingReplay = resumeAfterPcrMs != null
    private var savedUntilMs: Long? = null
    /** Past the replay, waiting for a place a player can start. */
    private var awaitingStart = false
    /** Packets dropped as already saved — for the join's log line. */
    var packetsSkipped = 0L
        private set
    /** The first stream-clock value this connection carried, -1 before any. */
    var firstPcrMs = -1L
        private set
    private var packetsAwaitingStart = 0L
    /** A hole was passed on this connection (see [afterHole]). */
    private var passedHole = false

    /** The stream clock of the newest packet written to [Sink]; -1 before any. */
    var writtenPcrMs = -1L
        private set

    /** Whether this connection has flagged a video packet as a random-access point. */
    val flaggedRandomAccess: Boolean get() = sawRandomAccess

    /** True once a 0x47 sync pattern has been found — false for a stream that is not TS at all. */
    var synced = false
        private set

    /** Bytes thrown away while hunting for sync. A caller gives up on a stream that is all garbage. */
    var discardedBytes = 0L
        private set

    /**
     * What is fed next comes after a hole. The running piece has been closed by the caller; the next one
     * starts at a place a player can start from, tables first, and its length counts from there. Without
     * this the piece the hole fell into was credited with the whole outage.
     */
    fun afterHole() {
        if (skippingReplay || pieceStartWallMs < 0) return // nothing of this connection is saved yet
        passedHole = true
        awaitingStart = true
        packetsAwaitingStart = 0
        pieceStartPcrMs = -1L
        pieceStartWallMs = -1L
        lastPcrMs = -1L
    }

    fun feed(bytes: ByteArray, offset: Int, length: Int, sink: Sink) {
        var pos = offset
        val end = offset + length
        // Finish a packet left over from the previous call.
        if (carried > 0) {
            val need = PACKET - carried
            val take = minOf(need, end - pos)
            System.arraycopy(bytes, pos, carry, carried, take)
            carried += take
            pos += take
            if (carried < PACKET) return
            carried = 0
            if (carry[0] == SYNC) {
                synced = true
                packet(carry, 0, sink)
            } else {
                discardedBytes += PACKET
            }
        }
        while (pos < end) {
            if (bytes[pos] != SYNC) {
                pos++; discardedBytes++
                continue
            }
            if (end - pos < PACKET) {
                System.arraycopy(bytes, pos, carry, 0, end - pos)
                carried = end - pos
                return
            }
            // A lone 0x47 inside payload is common; only a sync byte one packet later confirms it —
            // unless the packet ends exactly at the end of this chunk, where there is nothing to check.
            if (!synced && pos + PACKET < end && bytes[pos + PACKET] != SYNC) {
                pos++; discardedBytes++
                continue
            }
            synced = true
            packet(bytes, pos, sink)
            pos += PACKET
        }
    }

    private fun packet(b: ByteArray, p: Int, sink: Sink) {
        val pid = ((b[p + 1].toInt() and 0x1F) shl 8) or (b[p + 2].toInt() and 0xFF)
        val pusi = b[p + 1].toInt() and 0x40 != 0
        val afc = (b[p + 3].toInt() shr 4) and 0x03
        var randomAccess = false
        var payloadStart = p + 4
        if (afc and 0x02 != 0) {
            val afLength = b[p + 4].toInt() and 0xFF
            if (afLength > 0) {
                val flags = b[p + 5].toInt() and 0xFF
                randomAccess = flags and 0x40 != 0
                if (flags and 0x10 != 0 && afLength >= 7) {
                    val base = ((b[p + 6].toLong() and 0xFF) shl 25) or
                        ((b[p + 7].toLong() and 0xFF) shl 17) or
                        ((b[p + 8].toLong() and 0xFF) shl 9) or
                        ((b[p + 9].toLong() and 0xFF) shl 1) or
                        ((b[p + 10].toLong() and 0xFF) shr 7)
                    onPcr(base / 90)
                }
            }
            payloadStart = p + 5 + afLength
        }
        val hasPayload = afc and 0x01 != 0 && payloadStart < p + PACKET

        if (pid == PAT_PID && pusi && hasPayload) {
            patPacket = b.copyOfRange(p, p + PACKET)
            parsePat(b, payloadStart, p + PACKET)
        } else if (pid == pmtPid && pusi && hasPayload) {
            pmtPacket = b.copyOfRange(p, p + PACKET)
            parsePmt(b, payloadStart, p + PACKET)
        } else if (pusi && firstPesPid < 0 && pid != PAT_PID && pid != NULL_PID && hasPayload &&
            payloadStart + 3 <= p + PACKET && b[payloadStart].toInt() == 0 && b[payloadStart + 1].toInt() == 0 &&
            b[payloadStart + 2].toInt() == 1
        ) {
            firstPesPid = pid
        }

        // Remember a random-access flag even while replay packets are skipped: whether the stream
        // sets the flag at all tells a later resume whether it may fall back to a picture start.
        // Some HLS/TS encoders never set it.
        if (pid == videoPid && randomAccess) sawRandomAccess = true

        if (skippingReplay || awaitingStart) {
            packetsSkipped++
            // The replay itself is bounded by the clock (MAX_REPLAY_MS), however many megabytes a 4K
            // channel spends on it. Only a stream with no clock, or no keyframe in sight, is cut short:
            // saving something beats saving nothing.
            val noClock = skippingReplay && firstPcrMs < 0 && packetsSkipped > NO_CLOCK_LIMIT_PACKETS
            val noKeyframe = awaitingStart && ++packetsAwaitingStart > NO_KEYFRAME_LIMIT_PACKETS
            if (noClock || noKeyframe) {
                skippingReplay = false; awaitingStart = false
            } else if (skippingReplay || !isStartPoint(pid, pusi, randomAccess)) {
                return
            } else {
                awaitingStart = false
                startPiece()
                patPacket?.let { sink.write(it, 0, PACKET) }
                pmtPacket?.let { sink.write(it, 0, PACKET) }
                writePacket(b, p, sink)
                return
            }
        }
        if (isCutPoint(pid, pusi, randomAccess)) {
            sink.cut(pieceDurationMs())
            piecesCut++
            startPiece()
            // Every piece is a valid start: the tables first, then the keyframe itself.
            patPacket?.let { sink.write(it, 0, PACKET) }
            pmtPacket?.let { sink.write(it, 0, PACKET) }
        } else if (pieceStartWallMs < 0) {
            startPiece()
        }
        writePacket(b, p, sink)
    }

    private fun writePacket(b: ByteArray, p: Int, sink: Sink) {
        sink.write(b, p, PACKET)
        if (lastPcrMs >= 0) writtenPcrMs = lastPcrMs
    }

    /** Where a piece may begin after a replay: a keyframe, the tables known. */
    private fun isStartPoint(pid: Int, pusi: Boolean, randomAccess: Boolean): Boolean {
        if (patPacket == null || pmtPacket == null) return false
        // A saved stream that never flagged random-access keyframes cannot wait for a flag that never
        // comes, so its picture starts are the best boundary. A stream that flagged them keeps the
        // stricter rule; one that starts flagging them now does too once a flag has been seen.
        if (videoPid >= 0) {
            return pid == videoPid &&
                (randomAccess || (pusi && !sawRandomAccess && (passedHole || !savedStreamFlaggedRandomAccess)))
        }
        return pid == firstPesPid && pusi
    }

    private fun isCutPoint(pid: Int, pusi: Boolean, randomAccess: Boolean): Boolean {
        if (pieceStartWallMs < 0) return false // the very first packet opens the first piece, no cut
        if (patPacket == null || pmtPacket == null) return false
        val elapsed = pieceDurationMs()
        // The early first piece is for a cold copy; a resumed one cuts at the normal target.
        val target = if (piecesCut == 0 && resumeAfterPcrMs == null) firstPieceMs else targetMs
        if (videoPid >= 0) {
            if (pid != videoPid) return false
            if (randomAccess) sawRandomAccess = true
            if (randomAccess) return elapsed >= target
            // A stream that never flags keyframes: cut on a picture start once a piece has run long,
            // so the buffer still moves. The first frames after such a cut may show blocks.
            if (!sawRandomAccess) return pusi && elapsed >= target * NO_KEYFRAME_FACTOR
            // One that flagged them and then stopped (a provider switching encoders mid-run) gets the same
            // cut, later: without it the piece never ends, the window is never trimmed and the disk fills.
            return pusi && elapsed >= target * KEYFRAMES_STOPPED_FACTOR
        }
        // Radio: no video, every audio frame is a valid start.
        return pid == firstPesPid && pusi && elapsed >= target
    }

    private fun startPiece() {
        pieceStartPcrMs = lastPcrMs
        pieceStartWallMs = wallClock()
    }

    private fun onPcr(ms: Long) {
        if (firstPcrMs < 0) {
            firstPcrMs = ms
            if (skippingReplay) savedUntilMs = savedUntil?.invoke(ms)
        }
        if (skippingReplay) {
            val saved = resumeAfterPcrMs ?: -1L
            // Behind the saved copy by less than a provider's replay: already saved. Anything else — the
            // stream moved on, or its clock restarted — is new.
            val replayed = savedUntilMs?.let { ms <= it } ?: (ms <= saved && saved - ms <= MAX_REPLAY_MS)
            if (!replayed) {
                skippingReplay = false
                awaitingStart = true
            }
        }
        // A PCR that jumps (a reconnect, a wrap, a provider reset) restarts the piece's clock rather
        // than producing a negative or hour-long piece.
        if (lastPcrMs >= 0 && (ms < lastPcrMs || ms - lastPcrMs > PCR_JUMP_MS)) {
            pieceStartPcrMs = -1L
        }
        lastPcrMs = ms
        if (pieceStartPcrMs < 0 && pieceStartWallMs >= 0) {
            // The piece began without a usable clock; start counting from here, crediting the wall time so far.
            pieceStartPcrMs = ms - (wallClock() - pieceStartWallMs).coerceAtLeast(0)
        }
    }

    /** How long the running piece has lasted: stream clock when there is one, wall clock otherwise. */
    fun pieceDurationMs(): Long =
        if (pieceStartPcrMs >= 0 && lastPcrMs >= pieceStartPcrMs) lastPcrMs - pieceStartPcrMs
        else (wallClock() - pieceStartWallMs).coerceAtLeast(0)

    private fun parsePat(b: ByteArray, payloadStart: Int, end: Int) {
        val section = payloadStart + 1 + (b[payloadStart].toInt() and 0xFF) // skip pointer_field
        if (section + 8 > end) return
        val sectionLength = ((b[section + 1].toInt() and 0x0F) shl 8) or (b[section + 2].toInt() and 0xFF)
        val entriesEnd = minOf(section + 3 + sectionLength - 4, end)
        var i = section + 8
        while (i + 4 <= entriesEnd) {
            val program = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
            val pid = ((b[i + 2].toInt() and 0x1F) shl 8) or (b[i + 3].toInt() and 0xFF)
            if (program != 0) {
                pmtPid = pid
                return
            }
            i += 4
        }
    }

    private fun parsePmt(b: ByteArray, payloadStart: Int, end: Int) {
        val section = payloadStart + 1 + (b[payloadStart].toInt() and 0xFF)
        if (section + 12 > end) return
        val sectionLength = ((b[section + 1].toInt() and 0x0F) shl 8) or (b[section + 2].toInt() and 0xFF)
        val infoLength = ((b[section + 10].toInt() and 0x0F) shl 8) or (b[section + 11].toInt() and 0xFF)
        val esEnd = minOf(section + 3 + sectionLength - 4, end)
        var i = section + 12 + infoLength
        while (i + 5 <= esEnd) {
            val type = b[i].toInt() and 0xFF
            val pid = ((b[i + 1].toInt() and 0x1F) shl 8) or (b[i + 2].toInt() and 0xFF)
            val esInfo = ((b[i + 3].toInt() and 0x0F) shl 8) or (b[i + 4].toInt() and 0xFF)
            if (type in VIDEO_STREAM_TYPES) {
                videoPid = pid
                return
            }
            i += 5 + esInfo
        }
    }

    companion object {
        const val PACKET = 188
        private const val SYNC: Byte = 0x47
        private const val PAT_PID = 0
        private const val NULL_PID = 0x1FFF

        /** Short pieces: a rewind can land within two seconds of where it was aimed, and the live edge
         *  starts at most one piece back. */
        const val TARGET_PIECE_MS = 2_000L

        /** The first piece, cut early so a cold tune has a playlist to move onto (see [firstPieceMs]). */
        const val FIRST_PIECE_MS = 1_200L

        private const val NO_KEYFRAME_FACTOR = 3

        /** Far past any real GOP (a few seconds at most), so a stream that does flag keyframes is never cut
         *  between them; only one that has stopped flagging them reaches it. */
        private const val KEYFRAMES_STOPPED_FACTOR = 10

        /** The longest replay a provider sends on a new connection, with room to spare. */
        private const val MAX_REPLAY_MS = 120_000L

        /** About 5 MB with no stream clock at all: there is nothing to judge a replay by. */
        private const val NO_CLOCK_LIMIT_PACKETS = 28_000L

        /** About 37 MB past the replay with no keyframe — over ten seconds of a 4K channel. */
        private const val NO_KEYFRAME_LIMIT_PACKETS = 200_000L

        /** A PCR step bigger than this is a discontinuity, not time passing. */
        private const val PCR_JUMP_MS = 10_000L

        /** MPEG-1/2, MPEG-4 Part 2, H.264, HEVC, VVC, AVS2/AVS3, VC-1 (private 0xEA). */
        private val VIDEO_STREAM_TYPES = setOf(0x01, 0x02, 0x10, 0x1B, 0x24, 0x33, 0x42, 0xD2, 0xD4, 0xEA)
    }
}
