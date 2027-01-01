package tv.own.owntv.core.recording

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okhttp3.Response
import tv.own.owntv.core.timeshift.HlsMaster
import tv.own.owntv.core.timeshift.TsAudioJoiner
import tv.own.owntv.core.timeshift.resolveSegmentUrl
import java.io.ByteArrayInputStream
import java.io.InputStream

/** The connection broke or gave nothing usable: worth connecting again. */
internal class HlsDropped(message: String, val httpCode: Int? = null) : Exception(message)

/** Connecting again gives the same answer. */
internal class HlsUnsupported(message: String, val reason: Reason) : Exception(message) {
    enum class Reason { ENCRYPTED, PROTECTED, SOUND, FORMAT }
}

/** The saved stream itself, or the sound that goes into a file of its own. */
internal enum class HlsTrack { MAIN, SOUND }

/** Where an [HlsSource] delivers. */
internal interface HlsSink {
    /** Asked before every playlist and every segment; false ends the source quietly. */
    suspend fun proceed(): Boolean

    /** Something between the last segment and the next one is missing. */
    fun gap() {}

    /** The segments that follow are fragmented MP4 and need [init] in front. May repeat the same bytes. */
    fun header(track: HlsTrack, init: ByteArray)

    /** Whether a segment that broke off can go on where it stopped, behind the bytes already written. */
    fun resumes(track: HlsTrack): Boolean

    fun begin(track: HlsTrack, segment: HlsMediaPlaylist.Segment, resumed: Boolean)
    fun write(track: HlsTrack, bytes: ByteArray, offset: Int, length: Int)

    /** Always follows [begin]; [complete] is false when the segment broke off. */
    fun end(track: HlsTrack, segment: HlsMediaPlaylist.Segment, complete: Boolean)

    /** The source has ended quietly; what it still held back has been written. */
    fun finished() {}
}

/** How far one playlist has been saved. Belongs to the copy, not to the connection. */
internal class HlsTrackPosition {
    /** The media sequence number of the newest segment dealt with; -1 before any. */
    var lastSequence = -1L
        private set

    /** A segment that broke off, and how many of its bytes were delivered. */
    class Partial(val sequence: Long, val bytes: Long)
    var partial: Partial? = null

    class Due(val segments: List<HlsMediaPlaylist.Segment>, val gap: Boolean)

    /**
     * The segments still to be saved, going by their numbers and never by their addresses: signed ones
     * change with every poll.
     *
     * [whole] takes a list from its first segment instead of its live edge. With [edgeOnly] and more missing
     * than a player starts with, the live edge is joined and a hole left: a buffer woken after minutes would
     * otherwise show old pictures as live.
     */
    fun due(playlist: HlsMediaPlaylist, whole: Boolean, edgeOnly: Boolean): Due {
        val listed = playlist.segments
        if (listed.isEmpty()) return Due(emptyList(), gap = false)
        if (lastSequence < 0) return join(if (whole) listed else listed.takeLast(START_SEGMENTS), gap = false)
        // The numbers went back by more than a lagging server explains: the encoder started counting again.
        if (listed.last().sequence < lastSequence - maxOf(START_SEGMENTS, listed.size)) {
            return join(listed.takeLast(START_SEGMENTS), gap = true)
        }
        val missing = listed.filter { it.sequence > lastSequence }
        if (edgeOnly && missing.size > START_SEGMENTS) return join(missing.takeLast(START_SEGMENTS), gap = true)
        // The window may have scrolled past us: what it still lists is taken.
        return Due(missing, gap = missing.isNotEmpty() && missing.first().sequence > lastSequence + 1)
    }

    private fun join(segments: List<HlsMediaPlaylist.Segment>, gap: Boolean): Due {
        lastSequence = segments.first().sequence - 1
        partial = null
        return Due(segments, gap)
    }

    fun done(sequence: Long) {
        lastSequence = sequence
        partial = null
    }

    /** The provider counts anew from somewhere below: join it like a stream never seen before. */
    fun restart() {
        lastSequence = -1L
        partial = null
    }

    companion object {
        /** How far behind the live edge a copy starts, in segments: where a player would. */
        const val START_SEGMENTS = 3
    }
}

/** What has to outlive a connection so that the next one neither repeats nor loses anything. */
internal class HlsPosition {
    val main = HlsTrackPosition()
    val sound = HlsTrackPosition()

    /** The quality and the sound this copy is made of. */
    var choice: HlsMaster.Choice? = null
    var joiner: TsAudioJoiner? = null
    /** Sound was joined to the picture at least once, so a later failure is a hole and not a wrong format. */
    var joined = false
    /** Where [joiner] writes at the moment. */
    var joinerSink: HlsSink? = null
}

/**
 * Reads a live or finished HLS channel, segment by segment, for whoever saves it: the recorder and the
 * rewind buffer share it, so what one of them learns about providers the other knows too.
 *
 * - The playlist is asked for again every cycle and segments are known by number. No segment, key or init
 *   address is kept: providers sign them one by one and a kept one is refused a cycle later.
 * - `METHOD=AES-128` is decrypted on the way through; every other encryption is refused.
 * - Sound with a playlist of its own is joined into MPEG-TS video ([TsAudioJoiner]). Beside fragmented MP4
 *   video it is delivered as a track of its own, [HlsTrack.SOUND], when [soundFile] says there is a place
 *   for it. It is never left out: a silent copy is a failure, and is reported as one.
 * - A list that stops giving anything counts as a dropped connection, however politely it still answers.
 *
 * One instance per connection; [position] carries over to the next.
 */
internal class HlsSource(
    private val call: (url: String) -> Response,
    private val position: HlsPosition,
    /** Which variant of a master playlist to save, null when none of them can be. */
    private val choose: (master: String, previous: HlsMaster.Choice?) -> HlsMaster.Choice?,
    /**
     * The rewind buffer stays at the live edge and keeps the variant it was given; a recording wants
     * everything it missed, and reads the master again every cycle because variant addresses expire too.
     */
    private val edgeOnly: Boolean,
    /** A finished programme from the archive: taken from its start even if the list never says it has ended. */
    private val archive: Boolean = false,
    private val soundFile: Boolean = false,
    private val clock: () -> Long,
    private val log: (String) -> Unit,
) {
    private class Page(val url: String, val text: String)

    private inner class Track(val kind: HlsTrack, val position: HlsTrackPosition) {
        var address = ""
        var url = ""
        lateinit var playlist: HlsMediaPlaylist
        var headerPath: String? = null
        var lastNewAt = 0L
        var lastRefused = -1L

        fun read(page: Page) {
            url = page.url
            playlist = HlsMediaPlaylist.parse(page.text)
            if (playlist.isEncrypted) throw HlsUnsupported("encrypted HLS", HlsUnsupported.Reason.ENCRYPTED)
        }
    }

    private val main = Track(HlsTrack.MAIN, position.main)
    private val sound = Track(HlsTrack.SOUND, position.sound)
    private var hasSound = false
    private var topAddress = ""
    private var fromMaster = false
    private val keys = HashMap<String, ByteArray>()
    /** A rewind buffer's stream starts over with every connection, tables first; a recording's goes on. */
    private var joiner: TsAudioJoiner? = if (edgeOnly) null else position.joiner
    private var soundOffset: Long? = null
    private var silentSegments = 0
    private var firstCycle = true

    /** The segments are fragmented MP4. Known after [open]. */
    val fragmented: Boolean get() = main.playlist.fragmented

    /** The sound is delivered as a track of its own. Known after [open]. */
    val separateSound: Boolean get() = fragmented && hasSound

    /** Reads the playlist(s) behind the first answer, [text] from [url], and settles what will be saved. */
    fun open(url: String, text: String) {
        topAddress = url
        fromMaster = HlsMaster.isMaster(text)
        read(Page(url, text))
        if (hasSound && (fragmented != sound.playlist.fragmented || (fragmented && !soundFile))) {
            throw HlsUnsupported("separate sound that cannot be joined", HlsUnsupported.Reason.SOUND)
        }
    }

    private fun read(top: Page) {
        if (!HlsMaster.isMaster(top.text)) {
            main.address = topAddress
            main.read(top)
            return
        }
        val choice = choose(top.text, position.choice)
            ?: throw HlsUnsupported("every HLS variant has separate sound", HlsUnsupported.Reason.SOUND)
        position.choice = choice
        main.address = address(top.url, choice.variant.uri)
        hasSound = choice.sound != null
        choice.sound?.uri?.let { sound.address = address(top.url, it) }
        readTracks()
    }

    private fun readTracks() {
        val page = fetch(main.address)
        if (HlsMaster.isMaster(page.text)) throw HlsDropped("a master playlist inside a master playlist")
        main.read(page)
        if (hasSound) sound.read(fetch(sound.address))
    }

    private fun refresh() = if (fromMaster && edgeOnly) readTracks() else read(fetch(topAddress))

    /** Returns when the list has ended or [sink] wants no more; every other end is an exception. */
    suspend fun run(sink: HlsSink) {
        position.joinerSink = sink
        main.lastNewAt = clock()
        sound.lastNewAt = clock()
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!sink.proceed()) return finish(sink)
            val goOn = when {
                hasSound && !fragmented -> joined(sink)
                hasSound -> deliver(listOf(main, sound), sink)
                else -> deliver(listOf(main), sink)
            }
            if (!goOn) return finish(sink)
            val attempted = maxOf(position.main.lastSequence, main.lastRefused)
            if (main.playlist.endList && attempted >= (main.playlist.segments.lastOrNull()?.sequence ?: -1L)) {
                return finish(sink)
            }
            firstCycle = false
            val restarted = checkProgress(main) or (separateSound && checkProgress(sound))
            // Nothing came for as long as the list was watched, and nobody knows what was missed.
            if (restarted) sink.gap()
            if (!restarted) delay(main.playlist.pollIntervalMs)
            refresh()
        }
    }

    private fun finish(sink: HlsSink) {
        joiner?.finish()
        sink.finished()
    }

    /**
     * A list that has given nothing for a few segment lengths. Below what was saved already, it counts from
     * the start again and is joined there (true). Otherwise the connection is as good as dropped.
     */
    private fun checkProgress(track: Track): Boolean {
        val playlist = track.playlist
        val patience = (playlist.targetDurationSecs * 1000 * STALL_TARGETS).toLong().coerceIn(STALL_MIN_MS, STALL_MAX_MS)
        val waited = clock() - track.lastNewAt
        if (waited < patience) return false
        val newest = playlist.segments.lastOrNull()?.sequence
        if (newest == null || newest >= track.position.lastSequence) {
            throw HlsDropped("the playlist gave nothing new for ${waited / 1000}s")
        }
        log("the playlist counts from ${newest} again, joining there")
        track.position.restart()
        track.lastNewAt = clock()
        soundOffset = null
        return true
    }

    private fun due(track: Track, sink: HlsSink): List<HlsMediaPlaylist.Segment> {
        val before = track.position.lastSequence
        val due = track.position.due(track.playlist, whole = !edgeOnly && (archive || track.playlist.endList), edgeOnly = edgeOnly && firstCycle)
        // Two files are easiest to put together when both begin at the same moment.
        if (track === main && before < 0 && due.segments.isNotEmpty() && sound.position.lastSequence < 0) {
            val start = due.segments.first().sequence
            if (hasSound && sound.playlist.segments.any { it.sequence == start }) sound.position.done(start - 1)
        }
        if (due.gap) {
            log("segments ${before + 1} to ${due.segments.first().sequence - 1} are not in the playlist")
            soundOffset = null
            sink.gap()
        }
        return due.segments
    }

    /**
     * Picture and sound side by side and never one list after the other: when the drive takes no larger file,
     * both go on in the next one, and at the same moment of the programme.
     */
    private suspend fun deliver(tracks: List<Track>, sink: HlsSink): Boolean {
        val due = tracks.map { ArrayDeque(due(it, sink)) }
        val seconds = DoubleArray(tracks.size)
        while (true) {
            val next = tracks.indices.filter { due[it].isNotEmpty() }.minByOrNull { seconds[it] } ?: return true
            if (!sink.proceed()) return false
            val segment = due[next].removeFirst()
            header(tracks[next], segment, sink)
            save(tracks[next], segment, sink, joiner = null)
            seconds[next] += segment.durationSecs
        }
    }

    private fun header(track: Track, segment: HlsMediaPlaylist.Segment, sink: HlsSink) {
        val map = segment.map ?: return
        // The key would cover the init segment too; that shape is left to the players.
        if (segment.key != null) throw HlsUnsupported("AES-128 fragmented MP4 HLS", HlsUnsupported.Reason.ENCRYPTED)
        // The address may be signed again every cycle; only its path says whether it is another one.
        val path = map.substringBefore('?')
        if (path == track.headerPath) return
        sink.header(track.kind, call(address(track.url, map)).use { it.wholeBody(MAX_INIT_BYTES, "init segment") })
        track.headerPath = path
    }

    // --- Separate sound, joined into MPEG-TS -------------------------------------------------------

    private suspend fun joined(sink: HlsSink): Boolean {
        val joiner = joiner
            ?: TsAudioJoiner { bytes, offset, length -> position.joinerSink?.write(HlsTrack.MAIN, bytes, offset, length) }
                .also { joiner = it; position.joiner = it }
        for (segment in due(main, sink)) {
            if (!sink.proceed()) return false
            val list = sound.playlist
            val offset = soundOffset ?: soundOffset().also { soundOffset = it }
            val number = segment.sequence + offset
            // The picture is published first: its sound comes with a later poll, and so does it.
            if (!list.endList && number > (list.segments.lastOrNull()?.sequence ?: -1L)) return true
            val withSound = list.segments.firstOrNull { it.sequence == number }
            if (withSound == null && !position.joined) {
                // The sound's list reaches less far back: the copy begins where both are there.
                position.main.done(segment.sequence)
                continue
            }
            save(main, segment, sink, joiner, withSound)
        }
        return true
    }

    /** Both lists count alike with nearly every provider; where they do not, their newest segments pair up. */
    private fun soundOffset(): Long {
        val picture = main.playlist.segments.lastOrNull() ?: return 0
        val newest = sound.playlist.segments.lastOrNull() ?: return 0
        val apart = newest.sequence - picture.sequence
        return if (Math.abs(apart) <= maxOf(main.playlist.segments.size, sound.playlist.segments.size)) 0 else apart
    }

    private fun startJoin(joiner: TsAudioJoiner, segment: HlsMediaPlaylist.Segment, audio: ByteArray?) {
        if (joiner.startSegment(segment.sequence, audio, segment.discontinuity)) {
            position.joined = true
            silentSegments = 0
            return
        }
        if (audio != null && !position.joined) throw HlsUnsupported("separate sound that cannot be joined", HlsUnsupported.Reason.SOUND)
        if (!position.joined || ++silentSegments >= MAX_SILENT_SEGMENTS) throw HlsDropped("the sound of this channel does not arrive")
        log("segment ${segment.sequence} has no sound")
    }

    /** A sound segment, decrypted; null when the provider refuses it. */
    private fun soundBytes(segment: HlsMediaPlaylist.Segment): ByteArray? {
        val key = key(sound, segment)
        return call(address(sound.url, segment.uri)).use { response ->
            if (!response.isSuccessful) return null
            val bytes = response.wholeBody(MAX_SOUND_BYTES, "sound segment")
            if (key == null) bytes else decrypt(bytes, key, segment)
        }
    }

    // --- One segment -------------------------------------------------------------------------------

    private suspend fun save(
        track: Track,
        segment: HlsMediaPlaylist.Segment,
        sink: HlsSink,
        joiner: TsAudioJoiner?,
        soundSegment: HlsMediaPlaylist.Segment? = null,
    ) {
        val at = resolveSegmentUrl(track.url, segment.uri)
        if (at == null) {
            log("segment ${segment.sequence} has an unreadable address, skipped")
            return track.position.done(segment.sequence)
        }
        val key = key(track, segment)
        val resumed = track.position.partial?.takeIf { it.sequence == segment.sequence && sink.resumes(track.kind) }
        val audio = if (joiner != null && resumed == null) soundSegment?.let(::soundBytes) else null
        val saved = call(at).use { response ->
            if (!response.isSuccessful) return@use false
            if (HlsMediaPlaylist.isPlaylistBody(response.peekBody(PEEK_BYTES).bytes())) {
                throw HlsDropped("a segment is a playlist")
            }
            val input = if (key == null) response.body.byteStream()
                else ByteArrayInputStream(decrypt(response.body.bytes(), key, segment))
            var taken = resumed?.bytes ?: 0L
            input.discard(taken)
            var complete = false
            sink.begin(track.kind, segment, resumed != null)
            try {
                if (joiner != null && resumed == null) startJoin(joiner, segment, audio)
                val buffer = ByteArray(READ_BYTES)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buffer)
                    // A read that returns after a cancel is the old channel's: it must not land in the copy.
                    currentCoroutineContext().ensureActive()
                    if (n < 0) break
                    if (joiner != null) joiner.video(buffer, 0, n) else sink.write(track.kind, buffer, 0, n)
                    taken += n
                }
                if (joiner != null) {
                    joiner.endSegment()
                    if (!joiner.videoIsTs) throw HlsUnsupported("HLS segments are not MPEG-TS", HlsUnsupported.Reason.FORMAT)
                }
                complete = true
            } finally {
                if (!complete && taken > 0) {
                    // Even a partial write prevents a retry from inserting an earlier refused segment.
                    if (archive && track.lastRefused > track.position.lastSequence) track.position.done(track.lastRefused)
                    track.position.partial = HlsTrackPosition.Partial(segment.sequence, taken)
                }
                sink.end(track.kind, segment, complete)
            }
            true
        }
        // One segment the provider will not serve is a hole, not a failure: giving up over it would end a
        // two-hour recording for six seconds. A provider that refuses them all is noticed in [checkProgress].
        if (saved) track.lastNewAt = clock() else {
            log("segment ${segment.sequence} refused")
            // End this pass normally but leave a missing tail for the short archive retry.
            if (archive) {
                track.lastRefused = segment.sequence
                return
            }
        }
        track.position.done(segment.sequence)
    }

    private fun InputStream.discard(count: Long) {
        val buffer = ByteArray(READ_BYTES)
        var left = count
        while (left > 0) {
            val n = read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (n < 0) return
            left -= n
        }
    }

    // --- Requests ----------------------------------------------------------------------------------

    private fun fetch(url: String): Page = call(url).use { response ->
        val text = response.wholeBody(MAX_PLAYLIST_BYTES, "playlist").toString(Charsets.UTF_8)
        Page(response.request.url.toString(), text)
    }

    private fun address(base: String, uri: String): String =
        resolveSegmentUrl(base, uri) ?: throw HlsDropped("the playlist holds an unreadable address")

    private fun key(track: Track, segment: HlsMediaPlaylist.Segment): ByteArray? {
        val at = address(track.url, segment.key?.uri ?: return null)
        // A signed key address changes with every poll, so this saves asking again within one cycle.
        return keys.getOrPut(at) {
            call(at).use { it.wholeBody(HlsAes.KEY_BYTES.toLong(), "AES-128 key") }
                .takeIf { it.size == HlsAes.KEY_BYTES } ?: throw HlsDropped("the AES-128 key is not a key")
        }
    }

    /** A wrong key fails the padding check rather than saving noise. */
    private fun decrypt(bytes: ByteArray, key: ByteArray, segment: HlsMediaPlaylist.Segment): ByteArray =
        runCatching { HlsAes.decrypt(bytes, key, HlsAes.ivFor(segment)) }
            .getOrElse { throw HlsDropped("an AES-128 segment would not decrypt") }

    private companion object {
        const val PEEK_BYTES = 1024L
        const val READ_BYTES = 64 * 1024

        /** Far more than any packed sound segment, far less than what would hurt a television. */
        const val MAX_SOUND_BYTES = 8L * 1024 * 1024

        /** Segments in a row without sound before the connection is given up as broken. */
        const val MAX_SILENT_SEGMENTS = 5

        const val STALL_TARGETS = 4
        const val STALL_MIN_MS = 15_000L
        const val STALL_MAX_MS = 60_000L
    }
}

/** A live playlist or DASH manifest is kilobytes; a long DVR window, a few megabytes at most. */
internal const val MAX_PLAYLIST_BYTES = 8L * 1024 * 1024

/** An fMP4 init segment (`ftyp` + `moov`) is a few kilobytes. */
internal const val MAX_INIT_BYTES = 2L * 1024 * 1024

/**
 * The whole body of a good answer when it is at most [max] bytes. These reads land in memory, and a panel
 * answering an address with a stream instead of the small file it names would fill it.
 */
internal fun Response.wholeBody(max: Long, what: String): ByteArray {
    if (!isSuccessful) throw HlsDropped("$what: HTTP $code", code)
    val declared = body.contentLength()
    if (declared > max) throw HlsDropped("$what too large ($declared bytes)")
    val source = body.source()
    source.request(max + 1)
    if (source.buffer.size > max) throw HlsDropped("$what too large")
    return source.buffer.readByteArray()
}
