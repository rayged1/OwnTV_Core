package tv.own.owntv.core.recording

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okhttp3.Call
import okhttp3.Headers
import okhttp3.Request
import okhttp3.Response
import tv.own.owntv.core.timeshift.resolveSegmentUrl
import java.io.InputStream
import java.util.concurrent.TimeUnit

/** How far one track of a DASH channel has been saved. Belongs to the copy, not to the connection. */
internal class DashTrackPosition {
    /** The [DashSegment.number] of the newest segment dealt with; -1 before any. */
    var lastNumber = -1L
        private set

    /** A segment that broke off, and how many of its bytes were delivered. */
    class Partial(val number: Long, val bytes: Long)
    var partial: Partial? = null

    /** What the track was read from last, to find another like it when it is gone. */
    var saved: DashRepresentation? = null

    /** What the numbers were counted from when the newest segment was saved. */
    var countedFrom: List<Any?>? = null

    /** The segment the provider keeps refusing: how often, and since when. */
    var refusedNumber = -1L
        private set
    var refusals = 0
        private set
    var refusedSince = 0L
        private set

    /** What is asked for from now on begins at [number], whatever the clock says at the next read. */
    fun startAt(number: Long) {
        lastNumber = number - 1
        if (partial?.number != number) partial = null
    }

    fun done(number: Long) {
        lastNumber = number
        partial = null
    }

    fun refused(number: Long, now: Long) {
        if (number != refusedNumber) {
            refusedNumber = number
            refusals = 0
            refusedSince = now
        }
        refusals++
    }

    /** The provider counts anew from somewhere below: join it like a stream never seen before. */
    fun restart() {
        lastNumber = -1L
        partial = null
    }
}

/** What has to outlive a connection so that the next one neither repeats nor loses anything. */
internal class DashPosition {
    /** The Representations this copy is made of, picture first. Kept: another one is another codec setup. */
    var chosen: List<String>? = null
    val tracks = listOf(DashTrackPosition(), DashTrackPosition())
}

/**
 * The provider's time. Which numbered segment exists is worked out from the clock, and a television that is
 * ten seconds fast asks for every one of them before it is there.
 *
 * The clocks named in the manifest come first; the `Date` of the provider's answers serves otherwise, and
 * the device's own clock only when there is neither. Between two readings time is counted on, not read from
 * the device, so setting its clock in the middle of a recording changes nothing.
 */
internal class DashClock(
    private val deviceClock: () -> Long,
    /** A clock that only ever runs forward, in ms. */
    private val uptime: () -> Long = { System.nanoTime() / 1_000_000 },
    private val newCall: (Request) -> Call,
    private val userAgent: String,
) {
    private class Reading(val time: Long, val at: Long)

    private var stated: Reading? = null
    private var answered: Reading? = null
    private var direct: String? = null
    private var askedAt: Long? = null

    fun now(): Long {
        val reading = stated ?: answered ?: return deviceClock()
        return reading.time + (uptime() - reading.at)
    }

    /** The provider's answer to anything. One kept by a cache on the way says how old it is. */
    fun read(headers: Headers) {
        val date = headers.getDate("Date")?.time ?: return
        val age = headers["Age"]?.trim()?.toLongOrNull()?.coerceAtLeast(0) ?: 0L
        answered = Reading(date + age * 1000, uptime())
    }

    /** Asks the first clock of [manifest] that answers. Once in a while is enough: time is counted on in between. */
    fun read(manifest: DashManifest, manifestUrl: String) {
        val asked = askedAt
        val ask = asked == null || uptime() - asked >= ASK_AGAIN_MS
        for (timing in manifest.timings) {
            val kind = KINDS.firstOrNull { it in timing.scheme } ?: continue
            val time = if (kind == DIRECT) {
                // A manifest written once and served for ever states the same moment every time.
                if (timing.value == direct) return
                direct = timing.value
                instant(timing.value)
            } else {
                if (!ask) return
                askedAt = uptime()
                timing.value.trim().split(' ', '\n', '\t').firstNotNullOfOrNull { ask(manifestUrl, it, head = kind == HEAD) }
            }
            if (time != null) {
                stated = Reading(time, uptime())
                return
            }
        }
    }

    /** With the User-Agent only: this may be anybody's server, and the channel's headers can hold its password. */
    private fun ask(manifestUrl: String, address: String, head: Boolean): Long? = runCatching {
        val request = Request.Builder().url(resolveSegmentUrl(manifestUrl, address) ?: return null).header("User-Agent", userAgent)
        val call = newCall(if (head) request.head().build() else request.build())
        call.timeout().timeout(ASK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        call.execute().use { response ->
            when {
                !response.isSuccessful -> null
                head -> response.headers.getDate("Date")?.time
                else -> instant(response.peekBody(MAX_TIME_BYTES).string())
            }
        }
    }.getOrNull()

    /** Without a zone it is UTC. */
    private fun instant(text: String): Long? = DashManifest.parseInstantMs(text) ?: DashManifest.parseInstantMs(text.trim() + "Z")

    private companion object {
        const val HEAD = "http-head"
        const val DIRECT = "utc:direct"
        val KINDS = listOf(HEAD, "http-xsdate", "http-iso", DIRECT)
        const val ASK_AGAIN_MS = 5 * 60_000L
        const val ASK_TIMEOUT_MS = 3_000L
        const val MAX_TIME_BYTES = 256L
    }
}

/**
 * Reads a DASH channel, segment by segment, for whoever saves it: the recorder and the rewind buffer share
 * it, as they share [HlsSource], and [sink][run] is the same one. A segment is handed over as if it stood
 * in a playlist, with its init segment as [HlsMediaPlaylist.Segment.map].
 *
 * - The Representations are chosen once and kept. When one disappears, a recording goes on with the nearest
 *   quality of the same codec, whose init segment makes [run]'s sink begin a further file. A Representation that carries picture and sound is
 *   delivered as [HlsTrack.MAIN]; two separate ones as [HlsTrack.MAIN] and [HlsTrack.SOUND], which the
 *   recorder keeps in two files and joins at the end ([RecordingJoin]).
 * - The manifest is asked for again every cycle and segments are known by [DashSegment.number], never by
 *   address: providers sign them one by one and a kept one is refused a cycle later.
 * - A refused segment is asked for again: usually it is just not published yet. It is given up as a hole
 *   when the one behind it is there, or after [GIVE_UP_MS].
 * - A channel that stops giving anything counts as a dropped connection.
 *
 * One instance per connection; [position] carries over to the next. Failures are [HlsDropped] and
 * [HlsUnsupported], as with [HlsSource].
 */
internal class DashSource(
    private val call: (url: String) -> Response,
    private val position: DashPosition,
    private val time: DashClock,
    /** The rewind buffer stays at the live edge after a drop; a recording wants everything it missed. */
    private val edgeOnly: Boolean,
    private val clock: () -> Long,
    private val log: (String) -> Unit,
) {
    private inner class Track(val kind: HlsTrack, val position: DashTrackPosition) {
        lateinit var representation: DashRepresentation
        var headerPath: String? = null
        var lastNewAt = 0L
        var firstCycle = true
    }

    private val tracks = listOf(Track(HlsTrack.MAIN, position.tracks[0]), Track(HlsTrack.SOUND, position.tracks[1]))
    private lateinit var used: List<Track>
    private lateinit var manifest: DashManifest
    private var staticWaitMs = 0L
    private var address = ""
    private var url = ""

    /** The sound is delivered as a track of its own. Known after [open]. */
    val separateSound: Boolean get() = used.size > 1

    /** What will be saved first, before any segment is asked for. Known after [open]. */
    val main: DashRepresentation get() = used.first().representation

    /** Reads the first answer, [text] from [url], and settles what will be saved. */
    fun open(url: String, text: String, headers: Headers) {
        address = url
        read(url, text, headers)
    }

    private fun read(from: String, text: String, headers: Headers) {
        url = from
        time.read(headers)
        manifest = DashManifest.parse(text) ?: throw HlsDropped("unreadable DASH manifest")
        if (manifest.contentProtected) throw HlsUnsupported("protected DASH", HlsUnsupported.Reason.PROTECTED)
        val chosen = position.chosen ?: run {
            val selection = DashRecordingPlan.selectTracks(manifest) ?: throw HlsDropped("DASH without tracks")
            log("DASH tracks ${selection.tracks.joinToString { "${it.kind}:${it.id}" }}")
            selection.tracks.map { it.id }.also { position.chosen = it }
        }
        used = tracks.take(chosen.size)
        chosen.zip(used).forEach { (id, track) ->
            track.representation = manifest.representations.firstOrNull { it.id == id } ?: replace(id, track) ?: run {
                // A rewind buffer can start over with another one at the next connection.
                if (edgeOnly) {
                    position.chosen = null
                    position.tracks.forEach { it.restart() }
                }
                throw HlsDropped("the DASH representation $id went away")
            }
            track.position.saved = track.representation
        }
        if (manifest.dynamic) time.read(manifest, url)
    }

    /**
     * Another Representation for [track], whose [id] is gone. Only for a recording, which can begin a further
     * file; in the rewind buffer it would change the codec setup in the middle of the copy.
     */
    private fun replace(id: String, track: Track): DashRepresentation? {
        val gone = track.position.saved?.takeIf { !edgeOnly } ?: return null
        val next = DashRecordingPlan.replacementFor(gone, manifest) ?: return null
        log("the DASH representation $id went away, going on with ${next.id}")
        position.chosen = position.chosen?.map { if (it == id) next.id else it }
        track.position.partial = null // its rest would be of another quality
        if (!next.countsLike(gone)) track.position.restart()
        track.headerPath = null
        return next
    }

    /** Returns when the stream has ended or [sink] wants no more; every other end is an exception. */
    suspend fun run(sink: HlsSink) {
        used.forEach { it.lastNewAt = clock() }
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!sink.proceed()) return
            val due = used.map { due(it, sink) }
            val found = due.any { it.isNotEmpty() }
            if (!deliver(due, sink)) return
            // A finished window is taken a bounded number of segments at a time, so it has ended when a whole
            // cycle found nothing more.
            if (!manifest.dynamic && !found) return
            if (manifest.dynamic) used.forEach(::checkProgress)
            val waiting = used.any { it.position.refusedNumber > it.position.lastNumber }
            if (manifest.dynamic || waiting) {
                val poll = DashRecordingPlan.pollIntervalMs(manifest, main)
                val pause = if (waiting && !edgeOnly) minOf(poll, RETRY_POLL_MS) else poll
                if (!manifest.dynamic) staticWaitMs += pause
                delay(pause)
            }
            call(address).use {
                read(it.request.url.toString(), it.wholeBody(MAX_PLAYLIST_BYTES, "DASH manifest").toString(Charsets.UTF_8), it.headers)
            }
        }
    }

    private fun due(track: Track, sink: HlsSink): List<DashSegment> {
        val before = track.position.lastNumber
        val plan = DashRecordingPlan.nextSegments(manifest, track.representation, before, time.now())
        if (plan.unschedulable) throw HlsUnsupported("unschedulable DASH manifest", HlsUnsupported.Reason.FORMAT)
        var due = plan.segments
        if (due.isEmpty()) return due
        // A buffer woken after minutes would otherwise show old pictures as live.
        if (edgeOnly && track.firstCycle && manifest.dynamic && before >= 0 && due.size > HlsTrackPosition.START_SEGMENTS) {
            due = due.takeLast(HlsTrackPosition.START_SEGMENTS)
            log("joining at segment ${due.first().number}, saved up to $before")
            sink.gap()
        } else if (before >= 0 && track.representation.segments is DashSegments.Numbered && due.first().number > before + 1) {
            log("segments ${before + 1} to ${due.first().number - 1} are not served any more")
            sink.gap()
        }
        track.firstCycle = false
        // Held on to until it was fetched: worked out anew with every read, the first segment would always be
        // the very newest one, and never one that had the time to be published.
        if (before < 0 || due.first().number > before + 1) track.position.startAt(due.first().number)
        return due
    }

    /** The tracks of [used] side by side, for the same reason as in [HlsSource]. */
    private suspend fun deliver(due: List<List<DashSegment>>, sink: HlsSink): Boolean {
        val index = IntArray(used.size)
        val ms = LongArray(used.size)
        while (true) {
            val next = used.indices.filter { index[it] < due[it].size }.minByOrNull { ms[it] } ?: return true
            if (!sink.proceed()) return false
            val track = used[next]
            val segments = due[next]
            val i = index[next]
            val segment = segments[i]
            if (save(track, segment, sink) || skipMissing(track, segments, i, sink)) {
                index[next]++
                ms[next] += segment.durationMs
            } else {
                index[next] = segments.size // the rest comes with the next read
            }
        }
    }

    /** Give a late segment time without making the other track wait for it. */
    private suspend fun skipMissing(track: Track, pending: List<DashSegment>, index: Int, sink: HlsSink): Boolean {
        val segment = pending[index]
        val at = track.position
        at.refused(segment.number, clock())
        log("segment ${segment.number} of ${track.representation.id} refused, try ${at.refusals}")
        val next = pending.getOrNull(index + 1)
        val waited = clock() - at.refusedSince
        val listed = (track.representation.segments as? DashSegments.Explicit)?.segments
        val depth = manifest.timeShiftBufferDepthMs
        val poll = minOf(DashRecordingPlan.pollIntervalMs(manifest, main), RETRY_POLL_MS)
        // Leave a poll in reserve before the next segment could fall out too.
        val expiring = manifest.dynamic && next != null &&
            (listed?.firstOrNull()?.number == segment.number ||
                (depth != null && depth <= pending.subList(index, pending.size).sumOf { it.durationMs } + poll))
        // A missing tail must not cost a separate timeout for every segment in a finished programme.
        val urgent = !edgeOnly && (expiring || (!manifest.dynamic && staticWaitMs >= 2 * GIVE_UP_MS))
        if (edgeOnly) {
            if (at.refusals < LOOK_AHEAD_TRIES) return false
        } else if (!urgent && waited < 8_000L) return false
        if (!urgent && next != null && save(track, next, sink)) {
            log("segment ${segment.number} is missing, the next one is there")
            sink.gap()
            return false
        }
        if (!urgent && (at.refusals < GIVE_UP_TRIES || waited < GIVE_UP_MS)) return false
        log("segment ${segment.number} given up")
        at.done(segment.number)
        sink.gap()
        return !edgeOnly
    }

    /**
     * Nothing new for a few segment lengths. A list that ends below what was saved counts from the start
     * again and is joined there; otherwise the connection is as good as dropped.
     *
     * Where the numbers come from the clock, a lower one can also be a clock that was put back. They count
     * anew only when the manifest says so, and then a far lower number needs no waiting.
     */
    private fun checkProgress(track: Track) {
        val patience = (track.representation.segmentDurationMs * STALL_SEGMENTS).coerceIn(STALL_MIN_MS, STALL_MAX_MS)
        val waited = clock() - track.lastNewAt
        val segments = track.representation.segments
        val clocked = segments is DashSegments.Numbered || (segments as? DashSegments.Explicit)?.open != null
        val anew = !clocked || countedFrom(track) != track.position.countedFrom
        if (waited < patience && !(anew && segments is DashSegments.Numbered)) return
        val last = track.position.lastNumber
        val newest = if (anew) DashRecordingPlan.nextSegments(manifest, track.representation, -1L, time.now()).segments.lastOrNull()?.number else null
        if (waited < patience && (newest == null || newest >= last - HlsTrackPosition.START_SEGMENTS)) return
        if (newest == null || newest >= last) {
            throw HlsDropped("the DASH channel gave nothing new for ${waited / 1000}s")
        }
        log("the manifest counts from $newest again, joining there")
        track.position.restart()
        track.lastNewAt = clock()
    }

    private fun countedFrom(track: Track): List<Any?> = listOf(
        manifest.availabilityStartTimeMs, track.representation.period.startMs,
        (track.representation.segments as? DashSegments.Numbered)?.startNumber,
    )

    private fun header(track: Track, sink: HlsSink) {
        val init = track.representation.initializationUrl ?: return
        // The address may be signed again every cycle; only its path says whether it is another one.
        val path = init.substringBefore('?')
        if (path == track.headerPath) return
        sink.header(track.kind, call(address(init)).use { it.wholeBody(MAX_INIT_BYTES, "init segment") })
        track.headerPath = path
    }

    /** False when the provider refuses it. One that breaks off is an exception, and goes on with the next connection. */
    private suspend fun save(track: Track, segment: DashSegment, sink: HlsSink): Boolean {
        // Before the segment is asked for: without it the file is a stream of fragments nothing can read.
        header(track, sink)
        val listed = HlsMediaPlaylist.Segment(
            uri = segment.url,
            durationSecs = segment.durationMs / 1000.0,
            sequence = segment.number,
            map = track.representation.initializationUrl,
        )
        val at = track.position
        val resumed = at.partial?.takeIf { it.number == segment.number && sink.resumes(track.kind) }
        call(address(segment.url)).use { response ->
            if (!response.isSuccessful) return false
            val input = response.body.byteStream()
            var taken = resumed?.bytes ?: 0L
            input.discard(taken)
            var complete = false
            sink.begin(track.kind, listed, resumed != null)
            try {
                val buffer = ByteArray(READ_BYTES)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buffer)
                    // A read that returns after a cancel is the old channel's: it must not land in the copy.
                    currentCoroutineContext().ensureActive()
                    if (n < 0) break
                    sink.write(track.kind, buffer, 0, n)
                    taken += n
                }
                complete = true
            } finally {
                if (!complete && taken > 0) at.partial = DashTrackPosition.Partial(segment.number, taken)
                sink.end(track.kind, listed, complete)
            }
        }
        at.done(segment.number)
        at.countedFrom = countedFrom(track)
        track.lastNewAt = clock()
        return true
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

    private fun address(uri: String): String =
        resolveSegmentUrl(url, uri) ?: throw HlsDropped("the DASH manifest holds an unreadable address")

    private companion object {
        const val READ_BYTES = 64 * 1024

        const val RETRY_POLL_MS = 2_000L

        /** The rewind buffer favours staying close to live. */
        const val LOOK_AHEAD_TRIES = 2
        const val GIVE_UP_TRIES = 3
        const val GIVE_UP_MS = 12_000L

        const val STALL_SEGMENTS = 4
        const val STALL_MIN_MS = 15_000L
        const val STALL_MAX_MS = 60_000L
    }
}
