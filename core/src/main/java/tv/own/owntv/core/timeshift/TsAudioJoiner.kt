package tv.own.owntv.core.timeshift

import java.io.ByteArrayOutputStream

/**
 * Joins HLS video in MPEG-TS segments with a **separate** audio rendition into one MPEG-TS stream, while
 * the segments arrive. Many channels offer their sound only as its own playlist (`EXT-X-MEDIA` with a
 * `URI`); a copy of the video playlist alone is silent.
 *
 * ## How to use it
 * One instance per recording or per connection, called from one thread at a time. Per media sequence:
 * ```
 * val joined = joiner.startSegment(sequence, audioBytesOrNull, discontinuity)
 * while (read) joiner.video(buffer, 0, n)      // chunks of any size, as they come from the network
 * joiner.endSegment()
 * …
 * joiner.finish()                              // once, when nothing more follows
 * ```
 * - **The audio segment is needed first**, whole and already decrypted; the video is streamed through, so
 *   a 20 MB segment never has to be in memory. The caller limits the size of the audio it downloads.
 * - [startSegment] is given the audio segment that belongs to the video segment: the same media sequence
 *   number. Pairs that are off by some seconds still come out in sync when the audio carries its time.
 * - `audio = null` (refused, not there): that stretch is silent, the sound after it stays in sync.
 * - `discontinuity = true` when the video segment has `EXT-X-DISCONTINUITY` before it. A jump in the
 *   sequence numbers is noticed here and needs no flag.
 * - [startSegment] returns false when no sound could be read from the bytes: null, or a format that cannot
 *   go in (fragmented MP4, WebVTT, still encrypted). The video is written all the same, so a caller that
 *   gets false **every** time is writing a silent file and should say so.
 * - [videoIsTs] stays false when the video is not MPEG-TS at all; then nothing is written.
 * - A video segment that broke off half-way is ended with [endSegment] like any other. A video segment
 *   that could not be fetched: call [startSegment] and [endSegment] with nothing between, or skip the number.
 *
 * ## What comes out
 * [write] gets whole 188-byte packets, one or many per call, always from packet start to packet end, and
 * never outside a call to this class. The array is reused: copy what must be kept. An exception thrown by
 * [write] passes through to the caller. Everything written so far is a playable file at any moment; at most
 * the sound that runs ahead of the newest picture (about a tenth of a second when both segments cover the
 * same time) is held back until the next segment or [finish].
 *
 * A new output file may begin between [endSegment] and [startSegment], as long as the video segments
 * begin with their tables, as HLS asks. Call [finish] first if the old file should get the held-back sound.
 *
 * - The video's packets are copied unchanged, with their clock (PCR). Data and subtitle streams are kept.
 *   Sound already inside the video segments is dropped: the output has exactly one audio stream.
 * - PAT and PMT are written anew wherever the source has them, with the audio stream added. A stream whose
 *   sound is not known yet is announced as AAC, by far the most common: players fix their tracks at the first
 *   table. If other sound follows, a new table version names it.
 * - Damaged source tables (wrong CRC) are ignored, as the players do.
 * - Sound is placed next to the picture with the same decoding time, so a player never has to buffer a whole
 *   segment of one to reach the other, and [TsCutter] can cut before any keyframe.
 *
 * ## Audio formats and time
 * Told apart by their bytes: packed AAC (ADTS), AC-3, E-AC-3 and MPEG audio (MP3), or audio in MPEG-TS.
 * The start time of packed audio is the ID3 `com.apple.streaming.transportStreamTimestamp`, each frame
 * after it is counted by its samples. Without that tag the sound goes on where the segment before ended; at
 * the start, after a hole and after a discontinuity it is aligned with the first picture of its segment. The
 * same is done for a time more than a minute away from the picture, which cannot be on the same clock.
 */
class TsAudioJoiner(private val write: (bytes: ByteArray, offset: Int, length: Int) -> Unit) {

    /** True once the video was recognised as MPEG-TS. */
    var videoIsTs = false
        private set

    /** One audio format as the PMT describes it. [key] tells formats apart; each gets a PID of its own. */
    private class Setup(val streamType: Int, val descriptors: ByteArray, val key: Int = streamType)

    /** One audio PES packet, its time stamps already inside [pes]. */
    private class Chunk(val setup: Setup, val pes: ByteArray, var time: Long)

    /** The sound of one segment. [timed] is false when its times only count from zero. */
    private class Sound(val chunks: List<Chunk>, val timed: Boolean, val end: Long)

    private val out = ByteArray(PACKET * OUT_PACKETS)
    private var outLength = 0

    private val carry = ByteArray(PACKET)
    private var carried = 0
    private var locked = false

    private val source = Tables(onPat = ::writePat, onPmt = ::onSourcePmt)
    private var videoPid = -1
    private val droppedPids = HashSet<Int>()
    /** Every PID the video uses or names, so that ours never collides with one. */
    private val usedPids = BooleanArray(NULL_PID + 1).also { it[PAT_PID] = true }
    private val audioPids = HashMap<Int, Int>()
    private val counters = HashMap<Int, Int>()

    private var declared: Setup? = null
    private var lastPmtBody: ByteArray? = null
    private var pmtVersion = -1
    private var lastPatBody: ByteArray? = null
    private var patVersion = -1

    private var lastSequence: Long? = null
    /** This segment's sound, waiting for the first picture to be placed against. */
    private var fresh: Sound? = null
    private var segmentHasTime = false
    private val pending = ArrayDeque<Chunk>()
    private var pendingBytes = 0
    /** Where the sound of the segment before ended; null when that says nothing about the next. */
    private var continuesAt: Long? = null
    private var videoTime: Long? = null

    // Audio that comes in MPEG-TS.
    private var tsAudioPid = -1
    private var tsAudioSetup: Setup? = null
    private val audioTables = Tables(onPat = {}, onPmt = ::onAudioPmt)
    private val pes = ByteArrayOutputStream()

    /** See the class description. Returns whether [audio] held sound that can be joined. */
    fun startSegment(sequence: Long, audio: ByteArray?, discontinuity: Boolean = false): Boolean {
        val follows = !discontinuity && lastSequence?.let { sequence == it + 1 } == true
        lastSequence = sequence
        if (!follows) {
            // What is held back belongs to the time before; it would never become due on a new clock.
            flushPending()
            continuesAt = null
            pes.reset()
        }
        carried = 0
        locked = false
        segmentHasTime = false
        fresh = audio?.let(::parseAudio)
        if (fresh == null) {
            continuesAt = null
            pes.reset()
        }
        flushOut()
        return fresh != null
    }

    /** The next bytes of the running video segment, cut anywhere. */
    fun video(bytes: ByteArray, offset: Int, length: Int) {
        var pos = offset
        val end = offset + length
        if (carried > 0) {
            val take = minOf(PACKET - carried, end - pos)
            System.arraycopy(bytes, pos, carry, carried, take)
            carried += take
            pos += take
            if (carried < PACKET) return
            carried = 0
            videoPacket(carry, 0)
        }
        while (pos < end) {
            if (bytes[pos] != SYNC) {
                pos++
                locked = false
                continue
            }
            // 0x47 is common inside a payload: after a loss only another one, a packet later, confirms it.
            if (!locked && pos + PACKET < end && bytes[pos + PACKET] != SYNC) {
                pos++
                continue
            }
            if (end - pos < PACKET) {
                System.arraycopy(bytes, pos, carry, 0, end - pos)
                carried = end - pos
                break
            }
            locked = true
            videoPacket(bytes, pos)
            pos += PACKET
        }
        flushOut()
    }

    /** The running video segment is complete, or will not get any longer. */
    fun endSegment() {
        carried = 0
        if (!segmentHasTime) place(firstPicture = null)
        writeDue()
        flushOut()
    }

    /** Nothing follows: writes the sound still held back. */
    fun finish() {
        endSegment()
        flushPending()
        flushOut()
    }

    // --- The video's packets ------------------------------------------------------------------------

    private fun videoPacket(b: ByteArray, p: Int) {
        if (b[p] != SYNC) {
            locked = false
            return
        }
        videoIsTs = true
        val pid = pidAt(b, p)
        val pusi = b[p + 1].toInt() and 0x40 != 0
        val from = payloadStart(b, p)
        if (source.owns(pid)) {
            if (from >= 0) source.feed(pid, b, from, p + PACKET, pusi)
            return
        }
        if (pid in droppedPids || pid in audioPids.values) {
            if (pid == source.pmt?.pcrPid) copyClock(b, p)
            return
        }
        usedPids[pid] = true
        if (pid == videoPid && pusi && from >= 0) onPicture(b, from, p + PACKET)
        put(b, p)
    }

    private fun onPicture(b: ByteArray, from: Int, to: Int) {
        if (to - from < 14 || !isPesStart(b, from)) return
        val flags = b[from + 7].toInt()
        if (flags and 0x80 == 0) return
        val pts = stampAt(b, from + 9)
        val dts = if (flags and 0x40 != 0 && to - from >= 19) stampAt(b, from + 14) else pts
        videoTime = dts
        if (!segmentHasTime) {
            segmentHasTime = true
            place(firstPicture = pts)
        }
        writeDue()
    }

    /**
     * The stream clock can travel on the sound we drop. Its packets are then kept without their payload.
     */
    private fun copyClock(b: ByteArray, p: Int) {
        val hasField = b[p + 3].toInt() and 0x20 != 0
        if (!hasField || (b[p + 4].toInt() and 0xFF) < 7 || b[p + 5].toInt() and 0x10 == 0) return
        val packet = ByteArray(PACKET) { 0xFF.toByte() }
        System.arraycopy(b, p, packet, 0, 12)
        packet[1] = (b[p + 1].toInt() and 0x1F).toByte()
        packet[3] = (b[p + 3].toInt() and 0x0F or 0x20).toByte()
        packet[4] = (PACKET - 5).toByte()
        packet[5] = (b[p + 5].toInt() and 0x90).toByte() // the clock and its discontinuity flag only
        put(packet, 0)
    }

    // --- Placing the sound --------------------------------------------------------------------------

    /** Settles the times of this segment's sound, against its first picture when there is one. */
    private fun place(firstPicture: Long?) {
        val sound = fresh ?: return
        fresh = null
        val first = sound.chunks.first().time
        fun fits(time: Long) = firstPicture == null || Math.abs(difference(time, firstPicture)) <= MAX_OFFSET
        val start = when {
            sound.timed && fits(first) -> first
            else -> continuesAt?.takeIf(::fits) ?: firstPicture
        }
        if (start == null) return // no time of its own, nothing before it, no picture: nowhere to put it
        val shift = difference(start, first)
        // The clock went back without being announced: what waits for the old one goes out first.
        pending.lastOrNull()?.let { if (difference(it.time, start) > MAX_OVERLAP) flushPending() }
        sound.chunks.forEach {
            if (shift != 0L) it.shiftBy(shift)
            pending += it
            pendingBytes += it.pes.size
        }
        continuesAt = (sound.end + shift) and TIME_MASK
    }

    private fun Chunk.shiftBy(shift: Long) {
        time = (time + shift) and TIME_MASK
        val flags = pes[7].toInt()
        if (flags and 0x80 != 0) putStamp(pes, 9, stampAt(pes, 9) + shift)
        if (flags and 0x40 != 0) putStamp(pes, 14, stampAt(pes, 14) + shift)
    }

    /** Writes the sound up to the newest picture. What is ahead of it waits, within reason. */
    private fun writeDue() {
        val now = videoTime
        while (pending.isNotEmpty()) {
            val ahead = if (now == null) 0L else difference(pending.first().time, now)
            if (ahead in 1..MAX_HOLD && pendingBytes <= MAX_PENDING_BYTES) return
            writeNext()
        }
    }

    private fun flushPending() {
        while (pending.isNotEmpty()) writeNext()
    }

    private fun writeNext() {
        val chunk = pending.removeFirst()
        pendingBytes -= chunk.pes.size
        if (source.pmt == null) return // no stream to belong to yet
        if (declared?.key != chunk.setup.key) {
            declared = chunk.setup
            writePmt()
        }
        val data = chunk.pes
        val pid = audioPid(chunk.setup)
        var pos = 0
        while (pos < data.size) {
            val packet = ByteArray(PACKET) { 0xFF.toByte() }
            val length = minOf(PACKET - 4, data.size - pos)
            val stuffing = PACKET - 4 - length
            header(packet, pid, start = pos == 0)
            if (stuffing > 0) {
                packet[3] = (packet[3].toInt() or 0x20).toByte()
                packet[4] = (stuffing - 1).toByte()
                if (stuffing > 1) packet[5] = 0
            }
            System.arraycopy(data, pos, packet, PACKET - length, length)
            pos += length
            put(packet, 0)
        }
    }

    // --- Tables -------------------------------------------------------------------------------------

    private fun onSourcePmt(pmt: Pmt) {
        droppedPids.clear()
        usedPids[source.pmtPid] = true
        if (pmt.pcrPid <= NULL_PID) usedPids[pmt.pcrPid] = true
        pmt.streams.forEach {
            usedPids[it.pid] = true
            if (it.isAudio) droppedPids += it.pid
        }
        // Without a known video type the stream with the clock is the one to go by.
        videoPid = pmt.streams.firstOrNull { it.type in VIDEO_STREAM_TYPES }?.pid ?: pmt.pcrPid
        // The video took a PID that was free when ours was chosen: ours moves.
        audioPids.values.removeAll { usedPids[it] }
        if (declared == null) declared = fresh?.chunks?.first()?.setup ?: AAC
        writePmt()
    }

    private fun audioPid(setup: Setup): Int = audioPids.getOrPut(setup.key) {
        (FIRST_AUDIO_PID until NULL_PID).first { !usedPids[it] && it !in audioPids.values }
    }

    private fun writePat() {
        val pmtPid = source.pmtPid
        usedPids[pmtPid] = true
        val body = byteArrayOf(
            (source.programNumber shr 8).toByte(), source.programNumber.toByte(),
            (0xE0 or (pmtPid shr 8)).toByte(), pmtPid.toByte(),
        )
        if (!body.contentEquals(lastPatBody)) patVersion = (patVersion + 1) and 0x1F
        lastPatBody = body
        writeSection(PAT_PID, 0x00, source.transportStreamId, patVersion, body)
    }

    private fun writePmt() {
        val pmt = source.pmt ?: return
        val setup = declared ?: return
        val body = ByteArrayOutputStream()
        fun put16(value: Int) { body.write(value shr 8); body.write(value) }
        fun stream(type: Int, pid: Int, descriptors: ByteArray) {
            body.write(type)
            put16(0xE000 or pid)
            put16(0xF000 or descriptors.size)
            body.write(descriptors, 0, descriptors.size)
        }
        put16(0xE000 or pmt.pcrPid)
        put16(0xF000 or pmt.programInfo.size)
        body.write(pmt.programInfo, 0, pmt.programInfo.size)
        pmt.streams.filterNot { it.isAudio }.forEach { stream(it.type, it.pid, it.descriptors) }
        stream(setup.streamType, audioPid(setup), setup.descriptors)
        val bytes = body.toByteArray()
        if (!bytes.contentEquals(lastPmtBody)) pmtVersion = (pmtVersion + 1) and 0x1F
        lastPmtBody = bytes
        writeSection(source.pmtPid, 0x02, pmt.programNumber, pmtVersion, bytes)
    }

    private fun writeSection(pid: Int, tableId: Int, id: Int, version: Int, body: ByteArray) {
        val length = 5 + body.size + 4
        // One leading zero: the pointer field, "the section starts right here".
        val section = ByteArray(1 + 3 + length)
        section[1] = tableId.toByte()
        section[2] = (0xB0 or (length shr 8)).toByte()
        section[3] = length.toByte()
        section[4] = (id shr 8).toByte()
        section[5] = id.toByte()
        section[6] = (0xC1 or (version shl 1)).toByte()
        System.arraycopy(body, 0, section, 9, body.size)
        val crc = crc32(section, 1, section.size - 4)
        for (i in 0..3) section[section.size - 4 + i] = (crc ushr (24 - 8 * i)).toByte()
        var pos = 0
        while (pos < section.size) {
            val packet = ByteArray(PACKET) { 0xFF.toByte() }
            header(packet, pid, start = pos == 0)
            val take = minOf(PACKET - 4, section.size - pos)
            System.arraycopy(section, pos, packet, 4, take)
            pos += take
            put(packet, 0)
        }
    }

    // --- Packets out --------------------------------------------------------------------------------

    private fun header(packet: ByteArray, pid: Int, start: Boolean) {
        val counter = counters[pid] ?: 0
        counters[pid] = (counter + 1) and 0x0F
        packet[0] = SYNC
        packet[1] = ((if (start) 0x40 else 0) or (pid shr 8)).toByte()
        packet[2] = pid.toByte()
        packet[3] = (0x10 or counter).toByte()
    }

    private fun put(b: ByteArray, p: Int) {
        if (outLength == out.size) flushOut()
        System.arraycopy(b, p, out, outLength, PACKET)
        outLength += PACKET
    }

    private fun flushOut() {
        val length = outLength
        outLength = 0
        if (length > 0) write(out, 0, length)
    }

    // --- Reading the audio segment ------------------------------------------------------------------

    private fun parseAudio(b: ByteArray): Sound? {
        val isTs = b.size >= PACKET && b[0] == SYNC && (b.size < 2 * PACKET || b[PACKET] == SYNC)
        return if (isTs) parseTs(b) else parsePacked(b)
    }

    private class Frame(val setup: Setup, val size: Int, val samples: Int, val rate: Int)

    /** Packed audio: ID3 tags and frames, one after the other. */
    private fun parsePacked(b: ByteArray): Sound? {
        val chunks = ArrayList<Chunk>()
        var tagTime: Long? = null
        var setup: Setup? = null
        var inSync = false
        // Frames are counted from [base]; a changed sampling rate starts a new count.
        var base = 0L
        var samples = 0L
        var rate = 0
        fun now() = if (rate == 0) base else base + samples * CLOCK / rate
        var groupStart = 0
        var groupEnd = 0
        var groupTime = 0L
        fun closeGroup() {
            if (groupEnd > groupStart) chunks += packedUnit(setup!!, b, groupStart, groupEnd, groupTime)
            groupStart = groupEnd
        }
        var pos = 0
        while (pos < b.size) {
            val tag = id3Length(b, pos)
            if (tag > 0) {
                if (setup == null && tagTime == null) tagTime = id3Time(b, pos, minOf(pos + tag, b.size))
                pos += tag
                continue
            }
            val frame = frameAt(b, pos)
            val end = pos + (frame?.size ?: 0)
            val good = frame != null && end <= b.size && (setup == null || frame.setup === setup) &&
                (inSync || end == b.size || id3Length(b, end) > 0 || frameAt(b, end)?.setup === frame.setup)
            if (!good) {
                inSync = false
                pos++
                continue
            }
            inSync = true
            if (setup == null) {
                setup = frame.setup
                base = tagTime ?: 0L
            }
            if (frame.rate != rate) {
                base = now()
                samples = 0
                rate = frame.rate
            }
            // A frame without samples of its own (further E-AC-3 channels) stays with the one before it.
            val full = groupEnd - groupStart + frame.size > GROUP_BYTES || now() - groupTime >= GROUP_TIME
            if (groupEnd != pos || (frame.samples > 0 && full)) {
                closeGroup()
                groupStart = pos
                groupTime = now()
            }
            groupEnd = end
            samples += frame.samples
            pos = end
        }
        closeGroup()
        if (chunks.isEmpty()) return null
        return Sound(chunks, timed = tagTime != null, end = now() and TIME_MASK)
    }

    private fun packedUnit(setup: Setup, b: ByteArray, from: Int, to: Int, time: Long): Chunk {
        val data = ByteArray(PES_HEADER + to - from)
        val length = data.size - 6
        data[2] = 1
        // Dolby sound travels as "private stream 1", MPEG sound as audio stream 0.
        data[3] = (if (setup === AC3 || setup === EAC3) 0xBD else 0xC0).toByte()
        data[4] = (length shr 8).toByte()
        data[5] = length.toByte()
        data[6] = 0x84.toByte() // a frame starts right after the header
        data[7] = 0x80.toByte() // PTS only
        data[8] = 5
        data[9] = 0x20
        putStamp(data, 9, time)
        System.arraycopy(b, from, data, PES_HEADER, to - from)
        return Chunk(setup, data, time and TIME_MASK)
    }

    private fun onAudioPmt(pmt: Pmt) {
        val stream = pmt.streams.firstOrNull { it.isAudio } ?: return
        if (stream.pid != tsAudioPid) pes.reset()
        tsAudioPid = stream.pid
        tsAudioSetup = Setup(stream.type, stream.descriptors, stream.type or (stream.audioTag shl 8))
    }

    /** Audio in MPEG-TS: its PES packets are taken out whole, with the times they carry. */
    private fun parseTs(b: ByteArray): Sound? {
        val chunks = ArrayList<Chunk>()
        var p = 0
        while (p + PACKET <= b.size) {
            if (b[p] != SYNC) {
                p++
                continue
            }
            val pid = pidAt(b, p)
            val pusi = b[p + 1].toInt() and 0x40 != 0
            val from = payloadStart(b, p)
            if (from >= 0 && audioTables.owns(pid)) {
                audioTables.feed(pid, b, from, p + PACKET, pusi)
            } else if (from >= 0 && pid == tsAudioPid) {
                if (pusi) closePes(chunks, ended = true)
                if (pusi || pes.size() > 0) pes.write(b, from, p + PACKET - from)
                closePes(chunks, ended = false)
            }
            p += PACKET
        }
        // One of unknown length ends here; one cut by the segment's end goes on in the next segment.
        val head = pes.toByteArray()
        if (head.size >= 6 && head[4].toInt() == 0 && head[5].toInt() == 0) closePes(chunks, ended = true)
        if (chunks.isEmpty()) return null
        val last = chunks.last().time
        val step = if (chunks.size > 1) difference(last, chunks[chunks.size - 2].time) else 0L
        return Sound(chunks, timed = true, end = (last + step) and TIME_MASK)
    }

    /** Takes the collected PES packet if it is complete; [ended] says that no more of it will come. */
    private fun closePes(chunks: MutableList<Chunk>, ended: Boolean) {
        if (pes.size() < PES_HEADER) {
            if (ended) pes.reset()
            return
        }
        val bytes = pes.toByteArray()
        val declaredLength = ((bytes[4].toInt() and 0xFF) shl 8) or (bytes[5].toInt() and 0xFF)
        val size = if (declaredLength == 0) bytes.size else 6 + declaredLength
        val complete = if (declaredLength == 0) ended else bytes.size >= size
        if (!complete) {
            if (ended) pes.reset()
            return
        }
        pes.reset()
        val setup = tsAudioSetup ?: return
        if (!isPesStart(bytes, 0) || size < PES_HEADER) return
        val time = if (bytes[7].toInt() and 0x80 != 0) stampAt(bytes, 9) else chunks.lastOrNull()?.time ?: return
        chunks += Chunk(setup, bytes.copyOf(size), time)
    }

    /** The frame that starts at [p], or null. */
    private fun frameAt(b: ByteArray, p: Int): Frame? {
        if (p + 7 > b.size) return null
        val b0 = b[p].toInt() and 0xFF
        val b1 = b[p + 1].toInt() and 0xFF
        return when {
            b0 == 0xFF && b1 and 0xF6 == 0xF0 -> adtsFrame(b, p)
            b0 == 0xFF && b1 and 0xE0 == 0xE0 -> mpegFrame(b, p)
            b0 == 0x0B && b1 == 0x77 -> dolbyFrame(b, p)
            else -> null
        }
    }

    private fun adtsFrame(b: ByteArray, p: Int): Frame? {
        val rate = ADTS_RATES.getOrNull((b[p + 2].toInt() shr 2) and 0x0F) ?: return null
        val size = ((b[p + 3].toInt() and 0x03) shl 11) or ((b[p + 4].toInt() and 0xFF) shl 3) or
            ((b[p + 5].toInt() and 0xFF) shr 5)
        if (size < 7) return null
        return Frame(AAC, size, 1024 * ((b[p + 6].toInt() and 0x03) + 1), rate)
    }

    private fun mpegFrame(b: ByteArray, p: Int): Frame? {
        val version = (b[p + 1].toInt() shr 3) and 0x03 // 3 = MPEG-1, 2 = MPEG-2, 0 = MPEG-2.5
        val layer = 4 - ((b[p + 1].toInt() shr 1) and 0x03)
        val b2 = b[p + 2].toInt() and 0xFF
        val rateIndex = (b2 shr 2) and 0x03
        val bitrateIndex = b2 shr 4
        if (version == 1 || layer == 4 || rateIndex == 3 || bitrateIndex == 0 || bitrateIndex == 15) return null
        val mpeg1 = version == 3
        val rate = MPEG_RATES[rateIndex] shr (if (mpeg1) 0 else if (version == 2) 1 else 2)
        val row = if (mpeg1) layer - 1 else if (layer == 1) 3 else 4
        val bitrate = MPEG_BITRATES[row][bitrateIndex - 1] * 1000
        val padding = (b2 shr 1) and 0x01
        val samples = if (layer == 1) 384 else if (layer == 3 && !mpeg1) 576 else 1152
        val size = if (layer == 1) (12 * bitrate / rate + padding) * 4 else samples / 8 * bitrate / rate + padding
        return Frame(if (mpeg1) MPEG1_AUDIO else MPEG2_AUDIO, size, samples, rate)
    }

    private fun dolbyFrame(b: ByteArray, p: Int): Frame? {
        val b2 = b[p + 2].toInt() and 0xFF
        val b4 = b[p + 4].toInt() and 0xFF
        val bsid = (b[p + 5].toInt() and 0xFF) shr 3
        val rateCode = b4 shr 6
        if (bsid > 16) return null
        if (bsid <= 10) {
            val sizeCode = b4 and 0x3F
            if (rateCode == 3 || sizeCode >= 38) return null
            val kbps = AC3_BITRATES[sizeCode shr 1]
            val words = when (rateCode) {
                0 -> kbps * 2
                1 -> kbps * 320 / 147 + (sizeCode and 1)
                else -> kbps * 3
            }
            // Streams above version 8 run at a half or a quarter of the sampling rate.
            return Frame(AC3, words * 2, 1536, DOLBY_RATES[rateCode] shr maxOf(0, bsid - 8))
        }
        val size = (((b2 and 0x07) shl 8 or (b[p + 3].toInt() and 0xFF)) + 1) * 2
        val halfRate = rateCode == 3
        val code = (b4 shr 4) and 0x03
        if (halfRate && code == 3) return null
        val rate = if (halfRate) DOLBY_RATES[code] / 2 else DOLBY_RATES[rateCode]
        val blocks = if (halfRate) 6 else EAC3_BLOCKS[code]
        // Dependent and further substreams play at the same time as the first one.
        val isFirst = (b2 shr 6) != 1 && (b2 shr 3) and 0x07 == 0
        return Frame(EAC3, size, if (isFirst) blocks * 256 else 0, rate)
    }

    /** Length of the ID3v2 tag at [p]; 0 when there is none. */
    private fun id3Length(b: ByteArray, p: Int): Int {
        if (p + 10 > b.size || b[p] != 'I'.code.toByte() || b[p + 1] != 'D'.code.toByte() || b[p + 2] != '3'.code.toByte()) return 0
        val size = (6..9).fold(0) { acc, i -> (acc shl 7) or (b[p + i].toInt() and 0x7F) }
        val footer = if (b[p + 5].toInt() and 0x10 != 0) 10 else 0
        return 10 + size + footer
    }

    private fun id3Time(b: ByteArray, from: Int, to: Int): Long? {
        val at = (from..to - ID3_OWNER.size - 8).firstOrNull { i -> ID3_OWNER.indices.all { b[i + it] == ID3_OWNER[it] } } ?: return null
        val value = (0..7).fold(0L) { acc, i -> (acc shl 8) or (b[at + ID3_OWNER.size + i].toLong() and 0xFF) }
        return value and TIME_MASK
    }

    // --- Tables of a transport stream ---------------------------------------------------------------

    private class Stream(val type: Int, val pid: Int, val descriptors: ByteArray) {
        /** The descriptor that makes a private stream audio; 0 when the type itself says so, -1 for no audio. */
        val audioTag: Int = if (type in AUDIO_STREAM_TYPES) 0 else descriptorTag()
        val isAudio: Boolean get() = audioTag >= 0

        private fun descriptorTag(): Int {
            var i = 0
            while (i + 2 <= descriptors.size) {
                val tag = descriptors[i].toInt() and 0xFF
                val length = descriptors[i + 1].toInt() and 0xFF
                if (i + 2 + length > descriptors.size) return -1
                if (type == PRIVATE_STREAM && tag in AUDIO_DESCRIPTORS) return tag
                if (type == PRIVATE_STREAM && tag == 0x7F && length > 0 && descriptors[i + 2].toInt() in AUDIO_EXTENSIONS) return tag
                if (tag == 0x05 && length >= 4 && String(descriptors, i + 2, 4, Charsets.ISO_8859_1) in AUDIO_REGISTRATIONS) return tag
                i += 2 + length
            }
            return -1
        }
    }

    private class Pmt(val programNumber: Int, val pcrPid: Int, val programInfo: ByteArray, val streams: List<Stream>)

    /** Follows the PAT and the PMT of the first programme. Damaged tables (wrong CRC) are ignored. */
    private class Tables(private val onPat: () -> Unit, private val onPmt: (Pmt) -> Unit) {
        var transportStreamId = 0
            private set
        var programNumber = 0
            private set
        var pmtPid = -1
            private set
        var pmt: Pmt? = null
            private set

        private val patSection = SectionReader(::readPat)
        private val pmtSection = SectionReader(::readPmt)

        fun owns(pid: Int) = pid == PAT_PID || pid == pmtPid

        fun feed(pid: Int, b: ByteArray, from: Int, to: Int, pusi: Boolean) =
            (if (pid == PAT_PID) patSection else pmtSection).feed(b, from, to, pusi)

        private fun readPat(s: ByteArray) {
            if (s[0].toInt() != 0x00) return
            for (i in 8..s.size - 8 step 4) {
                val program = u16(s, i)
                if (program == 0) continue // the network table, not a programme
                transportStreamId = u16(s, 3)
                programNumber = program
                pmtPid = u16(s, i + 2) and 0x1FFF
                onPat()
                return
            }
        }

        private fun readPmt(s: ByteArray) {
            if (s[0].toInt() != 0x02 || s.size < 16 || u16(s, 3) != programNumber) return
            val end = s.size - 4
            var i = 12 + (u16(s, 10) and 0x0FFF)
            if (i > end) return
            val info = s.copyOfRange(12, i)
            val streams = ArrayList<Stream>()
            while (i + 5 <= end) {
                val next = i + 5 + (u16(s, i + 3) and 0x0FFF)
                if (next > end) return
                streams += Stream(s[i].toInt() and 0xFF, u16(s, i + 1) and 0x1FFF, s.copyOfRange(i + 5, next))
                i = next
            }
            val read = Pmt(programNumber, u16(s, 8) and 0x1FFF, info, streams)
            pmt = read
            onPmt(read)
        }

        private fun u16(b: ByteArray, i: Int) = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
    }

    /** Puts table sections together from the packets of one PID. */
    private class SectionReader(private val onSection: (ByteArray) -> Unit) {
        private val buffer = ByteArray(MAX_SECTION + PACKET)
        private var length = 0
        private var collecting = false

        fun feed(b: ByteArray, from: Int, to: Int, pusi: Boolean) {
            var pos = from
            if (pusi) {
                val start = from + 1 + (b[from].toInt() and 0xFF)
                if (start >= to) {
                    collecting = false
                    return
                }
                if (collecting) append(b, from + 1, start) // the end of the section before
                length = 0
                collecting = true
                pos = start
            }
            if (collecting) append(b, pos, to)
        }

        private fun append(b: ByteArray, from: Int, to: Int) {
            System.arraycopy(b, from, buffer, length, to - from)
            length += to - from
            while (length >= 3) {
                if (buffer[0] == 0xFF.toByte()) { // filling up to the packet's end
                    collecting = false
                    return
                }
                val size = 3 + (((buffer[1].toInt() and 0x0F) shl 8) or (buffer[2].toInt() and 0xFF))
                if (length < size) return
                val section = buffer.copyOf(size)
                System.arraycopy(buffer, size, buffer, 0, length - size)
                length -= size
                // The last test: valid now, not announced for later.
                if (size >= 12 && crc32(section, 0, size) == 0 && section[5].toInt() and 0x01 != 0) onSection(section)
            }
        }
    }

    private companion object {
        const val PACKET = 188
        const val SYNC: Byte = 0x47
        const val PAT_PID = 0
        const val NULL_PID = 0x1FFF
        const val FIRST_AUDIO_PID = 0x1A00
        /** Longest section a 12-bit length can name. */
        const val MAX_SECTION = 4098
        /** Packets collected before they are handed on: about 64 KB. */
        const val OUT_PACKETS = 348

        /** Ticks per second of the stream's time stamps, which have 33 bits (26.5 hours) and then start over. */
        const val CLOCK = 90_000L
        const val TIME_MASK = (1L shl 33) - 1

        /** Farther than this from the picture, a sound's time is not on the picture's clock. */
        const val MAX_OFFSET = 60 * CLOCK
        /** Sound this far ahead of the picture is not waited for: the picture's clock has jumped. */
        const val MAX_HOLD = 120 * CLOCK
        /** Two sound segments may overlap by some frames; more means the clock went back. */
        const val MAX_OVERLAP = CLOCK
        const val MAX_PENDING_BYTES = 8 * 1024 * 1024

        /** Several short frames share one PES packet, or its header and filling would cost as much as the sound. */
        const val GROUP_BYTES = 2_800
        const val GROUP_TIME = CLOCK / 20
        const val PES_HEADER = 14

        val ID3_OWNER = "com.apple.streaming.transportStreamTimestamp".toByteArray(Charsets.ISO_8859_1) + 0

        val AAC = Setup(0x0F, ByteArray(0))
        val MPEG1_AUDIO = Setup(0x03, ByteArray(0))
        val MPEG2_AUDIO = Setup(0x04, ByteArray(0))
        /** The stream types HLS names for Dolby sound; the registration makes them clear to every demuxer. */
        val AC3 = Setup(0x81, registration("AC-3"))
        val EAC3 = Setup(0x87, registration("EAC3"))

        const val PRIVATE_STREAM = 0x06
        /** MPEG-1/2, MPEG-4 Part 2, H.264, HEVC, VVC, AVS, VC-1. */
        val VIDEO_STREAM_TYPES = setOf(0x01, 0x02, 0x10, 0x1B, 0x24, 0x33, 0x42, 0xD2, 0xD4, 0xEA)
        /** MPEG audio, AAC (ADTS, LATM, raw), MPEG-H, AC-3, E-AC-3. */
        val AUDIO_STREAM_TYPES = setOf(0x03, 0x04, 0x0F, 0x11, 0x1C, 0x2D, 0x2E, 0x81, 0x87)
        /** DVB: AC-3, E-AC-3, DTS, AAC. */
        val AUDIO_DESCRIPTORS = setOf(0x6A, 0x7A, 0x7B, 0x7C)
        /** DVB extended: DTS-HD, AC-4. */
        val AUDIO_EXTENSIONS = setOf(0x0E, 0x15)
        val AUDIO_REGISTRATIONS = setOf("AC-3", "EAC3", "AC-4", "DTS1", "DTS2", "DTS3", "Opus")

        val ADTS_RATES = listOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
        val MPEG_RATES = intArrayOf(44100, 48000, 32000)
        /** kbit/s: MPEG-1 layers 1, 2, 3, then MPEG-2 layer 1 and layers 2 and 3. */
        val MPEG_BITRATES = arrayOf(
            intArrayOf(32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448),
            intArrayOf(32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384),
            intArrayOf(32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320),
            intArrayOf(32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256),
            intArrayOf(8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160),
        )
        val AC3_BITRATES = intArrayOf(32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 448, 512, 576, 640)
        val DOLBY_RATES = intArrayOf(48000, 44100, 32000)
        val EAC3_BLOCKS = intArrayOf(1, 2, 3, 6)

        fun registration(id: String) = byteArrayOf(0x05, 4) + id.toByteArray(Charsets.ISO_8859_1)

        fun pidAt(b: ByteArray, p: Int) = ((b[p + 1].toInt() and 0x1F) shl 8) or (b[p + 2].toInt() and 0xFF)

        /** Where the payload of the packet at [p] starts; -1 when it has none. */
        fun payloadStart(b: ByteArray, p: Int): Int {
            val control = b[p + 3].toInt()
            if (control and 0x10 == 0) return -1
            val from = if (control and 0x20 != 0) p + 5 + (b[p + 4].toInt() and 0xFF) else p + 4
            return if (from < p + PACKET) from else -1
        }

        fun isPesStart(b: ByteArray, p: Int) = b[p].toInt() == 0 && b[p + 1].toInt() == 0 && b[p + 2].toInt() == 1

        /** [a] - [b] on a clock that starts over: the shorter way round. */
        fun difference(a: Long, b: Long): Long = ((a - b) shl 31) shr 31

        fun stampAt(b: ByteArray, p: Int): Long =
            ((b[p].toLong() and 0x0E) shl 29) or ((b[p + 1].toLong() and 0xFF) shl 22) or
                ((b[p + 2].toLong() and 0xFE) shl 14) or ((b[p + 3].toLong() and 0xFF) shl 7) or
                ((b[p + 4].toLong() and 0xFE) shr 1)

        /** Writes a time stamp, keeping the four marker bits in front of it. */
        fun putStamp(b: ByteArray, p: Int, time: Long) {
            b[p] = ((b[p].toLong() and 0xF0) or ((time shr 29) and 0x0E) or 1).toByte()
            b[p + 1] = (time shr 22).toByte()
            b[p + 2] = (((time shr 14) and 0xFE) or 1).toByte()
            b[p + 3] = (time shr 7).toByte()
            b[p + 4] = (((time shl 1) and 0xFE) or 1).toByte()
        }

        /** The CRC of MPEG tables. Over a whole section, its own CRC included, it is 0. */
        fun crc32(b: ByteArray, from: Int, to: Int): Int {
            var crc = -1
            for (i in from until to) {
                crc = crc xor (b[i].toInt() shl 24)
                repeat(8) { crc = if (crc < 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 }
            }
            return crc
        }
    }
}
