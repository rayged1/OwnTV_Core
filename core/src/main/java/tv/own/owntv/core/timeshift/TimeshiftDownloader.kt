package tv.own.owntv.core.timeshift

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import tv.own.owntv.core.recording.DashManifest
import tv.own.owntv.core.recording.DashRecordingPlan
import tv.own.owntv.core.recording.HlsMediaPlaylist
import java.io.InputStream

/**
 * The one connection of a timeshift buffer: the channel is downloaded here, once, and
 * every player watches the saved copy. It keeps downloading while the player is paused — that is the
 * whole point — and it is the only thing that talks to the provider while timeshift is on.
 *
 * Three shapes, the same three the recorder meets, reusing its parsers:
 *  - **MPEG-TS** (a plain `.ts` channel, and HLS with TS segments): one continuous stream cut by
 *    [TsCutter] into short pieces that each start on a keyframe with the tables in front.
 *  - **HLS with fragmented MP4** (`#EXT-X-MAP`): one piece per segment, the init segment kept once.
 *  - **DASH** with one Representation carrying picture and sound: one piece per segment.
 *
 * What it cannot turn into one stream — encrypted HLS, separate audio (HLS renditions, two-track DASH),
 * protected DASH, anything that is not TS or fragmented MP4 — is [Result.Unsupported], and the channel
 * plays the ordinary way instead. A refusal on the first connection is [Result.Refused] for the same
 * reason: timeshift must never make a channel less playable than it was without it.
 *
 * Signed segment URLs: the playlist or manifest is re-read every cycle and segments are identified by
 * number, never by URL — the recorder's rule, for the recorder's reason.
 */
class TimeshiftDownloader(
    private val client: OkHttpClient,
    private val session: TimeshiftSession,
    private val request: Target,
    private val windowMs: () -> Long,
    private val log: (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    /** Waiting, so a test can prove the spacing without spending it. */
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    /** Where and how to connect. [url] is asked again on every reconnect (a Stalker link is single-use). */
    class Target(
        val url: suspend () -> String?,
        val userAgent: String,
        val headers: Map<String, String>,
        /** Settings → Maximum video quality, for an HLS master; null for none. */
        val maxVideoHeight: Int?,
        /** The playlist the channel belongs to, so background work on it can step aside; -1 = unknown. */
        val sourceId: Long = -1,
    )

    sealed interface Result {
        /** This stream cannot be buffered; play it the ordinary way. */
        data class Unsupported(val why: String) : Result
        /** The first connection failed before anything was saved; play it the ordinary way. */
        data class Refused(val why: String) : Result
        /** It played, then dropped more times in a row than [TimeshiftRules.MAX_RECONNECTS]. */
        data class GaveUp(val why: String) : Result
    }

    /** Something was saved at least once — after this, failures are reconnects, not refusals. */
    @Volatile var started = false
        private set

    private class Failure(val why: String, val code: Int? = null) : Exception(why)
    private class NotSupported(val why: String) : Exception(why)

    /** Runs until cancelled (the normal end) or until it has to give up. */
    suspend fun run(): Result = withContext(Dispatchers.IO) {
        // A blocking read ignores coroutine cancellation; cancelling the call is what frees the provider
        // connection the moment the buffer is parked.
        val handle = coroutineContext.job.invokeOnCompletion { current?.cancel() }
        try {
            loop()
        } finally {
            handle.dispose()
        }
    }

    @Volatile private var current: Call? = null

    private suspend fun loop(): Result {
        var failures = 0
        // Two different retry budgets, and they must not share a counter: `refreshes` rations a
        // single-use address the provider refused (403/401), `sessionWaits` rations a first connection
        // refused because the account's previous session is still counted (407/458/460).
        var refreshes = 0
        var sessionWaits = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val attemptStart = clock()
            var offline = false
            val why = try {
                attempt()
                "the stream ended"
            } catch (e: CancellationException) {
                throw e
            } catch (e: NotSupported) {
                log("timeshift: not buffered — ${e.why}")
                return Result.Unsupported(e.why)
            } catch (e: Failure) {
                // A 403 (or 401) is a dead link, not a dead stream: the address is single-use, so ask for
                // the next one. It is not a drop — nothing was lost — so it costs neither the drop budget
                // nor a gap in the buffer. But it is not free either: a refusal that survives a fresh
                // address is the provider's connection limit or a lapsed account, and hammering it makes
                // that worse, so each retry waits longer and the fourth gives up.
                if (e.code == 401 || e.code == 403) {
                    refreshes++
                    if (refreshes > TimeshiftRules.MAX_AUTH_REFRESHES) {
                        val reason = "the provider refused the stream address (HTTP ${e.code})"
                        log("timeshift: giving up — $reason")
                        return if (started) Result.GaveUp(reason) else Result.Refused(reason)
                    }
                    val pause = TimeshiftRules.authRefreshDelayMs(refreshes)
                    log(
                        "timeshift: address refused (HTTP ${e.code}) — asking again in ${pause}ms " +
                            "($refreshes/${TimeshiftRules.MAX_AUTH_REFRESHES})"
                    )
                    sleep(pause)
                    continue
                }
                e.why
            } catch (e: Exception) {
                offline = TimeshiftRules.isOffline(e)
                e.message ?: e.javaClass.simpleName
            }
            // A parked buffer's call is cancelled under it: that is the end asked for, not a failure.
            currentCoroutineContext().ensureActive()
            if (!started) {
                if (TimeshiftRules.isSessionLimit(why) && sessionWaits < TimeshiftRules.SESSION_LIMIT_RETRIES) {
                    val wait = TimeshiftRules.reconnectDelayMs(++sessionWaits)
                    log("timeshift: session still in use ($why) — trying again in ${wait}ms")
                    delay(wait)
                    continue
                }
                log("timeshift: first connection failed — $why")
                return Result.Refused(why)
            }
            if (offline) {
                // Torn: the tail is whatever bytes were in flight, so no reader may start here.
                session.endTornPiece()
                log("timeshift: no network ($why) — waiting")
                delay(TimeshiftRules.reconnectDelayMs(TimeshiftRules.MAX_RECONNECTS))
                continue
            }
            // Earned back by a long run of good downloading, as the live engines' reconnect budget is.
            if (clock() - attemptStart >= TimeshiftRules.HEALTHY_MS) {
                failures = 0
                refreshes = 0
            }
            failures++
            // The piece the drop cut short is closed on the wall clock and marked torn: its head plays for
            // anyone already inside it, but a rewind must not land on its half-packet tail.
            session.endTornPiece()
            if (failures > TimeshiftRules.MAX_RECONNECTS) {
                log("timeshift: giving up after $failures drops — $why")
                return Result.GaveUp(why)
            }
            val wait = TimeshiftRules.reconnectDelayMs(failures)
            log("timeshift: connection dropped ($why) — reconnect $failures in ${wait}ms")
            delay(wait)
        }
    }

    private suspend fun attempt() {
        val url = request.url() ?: throw Failure("no stream address")
        call(url).use { response ->
            if (!response.isSuccessful) throw Failure("HTTP ${response.code}", response.code)
            val peek = response.peekBody(PEEK_BYTES).string()
            val type = response.header("Content-Type")
            val finalUrl = response.request.url.toString()
            when {
                HlsMediaPlaylist.looksLikePlaylist(type, peek) -> hls(finalUrl, response.body.string())
                DashManifest.looksLikeDashManifest(type, peek) -> dash(finalUrl, response.body.string())
                else -> transportStream(response.body.byteStream())
            }
        }
    }

    // --- MPEG-TS ------------------------------------------------------------------------------------

    private inner class PieceSink : TsCutter.Sink {
        var open = false
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            if (!open) { session.beginPiece(); open = true }
            session.write(bytes, offset, length)
        }
        override fun cut(durationMs: Long) {
            if (open) session.endPiece(durationMs)
            session.trim(windowMs())
            session.beginPiece()
        }
    }

    private suspend fun transportStream(input: InputStream) {
        session.setContainer(TimeshiftSession.Container.TS)
        val resumeAfter = session.savedPcrMs
        val cutter = TsCutter(wallClock = clock, resumeAfterPcrMs = resumeAfter)
        val sink = PieceSink()
        val buffer = ByteArray(READ_BYTES)
        var joinLogged = false
        input.use {
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = it.read(buffer)
                if (n < 0) throw Failure("end of stream")
                cutter.feed(buffer, 0, n, sink)
                if (!cutter.synced && cutter.discardedBytes > NOT_TS_BYTES) throw NotSupported("not an MPEG-TS stream")
                if (sink.open) {
                    if (!joinLogged) {
                        joinLogged = true
                        log("timeshift: joined at stream clock ${cutter.firstPcrMs}ms, saved up to ${resumeAfter ?: -1}ms, skipped ${cutter.packetsSkipped} packets")
                    }
                    session.flush()
                    cutter.writtenPcrMs.takeIf { it >= 0 }?.let { session.savedPcrMs = it }
                    started = true
                }
            }
        }
    }

    // --- HLS ----------------------------------------------------------------------------------------

    private suspend fun hls(url: String, firstText: String) {
        var playlistUrl = url
        var text = firstText
        if (HlsMaster.isMaster(text)) {
            val variant = HlsMaster.choose(text, request.maxVideoHeight)
                ?: throw NotSupported("every HLS variant has separate sound")
            playlistUrl = absolute(url, variant.uri) ?: throw NotSupported("unreadable HLS variant address")
            text = fetchText(playlistUrl)
        }
        val cutter = TsCutter(wallClock = clock, resumeAfterPcrMs = session.savedPcrMs)
        val sink = PieceSink()
        var lastSequence = -1L
        var mapKey: String? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            val playlist = HlsMediaPlaylist.parse(text)
            if (playlist.isEncrypted) throw NotSupported("encrypted HLS")
            val map = HlsMaster.mapUri(text)
            if (map != null) {
                // The init URI may be re-signed every cycle; only its path says whether it changed.
                val key = map.substringBefore('?')
                if (key != mapKey) {
                    val initUrl = absolute(playlistUrl, map) ?: throw NotSupported("unreadable init segment address")
                    session.setContainer(TimeshiftSession.Container.FMP4, fetchBytes(initUrl))
                    mapKey = key
                }
            } else if (mapKey == null) {
                session.setContainer(TimeshiftSession.Container.TS)
            }
            // The window has scrolled past us (a slow cycle): rejoin where it is now.
            if (lastSequence >= 0 && playlist.mediaSequence > lastSequence + 1) {
                lastSequence = playlist.mediaSequence - 1
                session.markGap()
            }
            // First cycle: the newest few segments, as a player starts — not the provider's whole window.
            val due = if (lastSequence < 0) playlist.segments.takeLast(START_SEGMENTS)
                else playlist.segments.filter { it.sequence > lastSequence }
            for (segment in due) {
                currentCoroutineContext().ensureActive()
                val segmentUrl = absolute(playlistUrl, segment.uri) ?: run {
                    log("timeshift: segment ${segment.sequence} has an unreadable address — skipped")
                    continue
                }
                val ok = if (map != null) {
                    fmp4Piece(segmentUrl, (segment.durationSecs * 1000).toLong())
                } else {
                    tsSegment(segmentUrl, cutter, sink)
                }
                // One refused segment is a hole, not a failure — the recorder's judgement.
                if (!ok) log("timeshift: segment ${segment.sequence} refused")
                lastSequence = segment.sequence
            }
            if (playlist.endList) throw Failure("the playlist ended")
            delay(playlist.pollIntervalMs)
            text = fetchText(playlistUrl)
        }
    }

    private suspend fun tsSegment(url: String, cutter: TsCutter, sink: PieceSink): Boolean =
        call(url).use { response ->
            if (!response.isSuccessful) return false
            val buffer = ByteArray(READ_BYTES)
            response.body.byteStream().use { input ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    cutter.feed(buffer, 0, n, sink)
                    if (sink.open) {
                        session.flush()
                        cutter.writtenPcrMs.takeIf { it >= 0 }?.let { session.savedPcrMs = it }
                        started = true
                    }
                }
            }
            if (!cutter.synced) throw NotSupported("HLS segments are not MPEG-TS")
            true
        }

    /** One fragmented-MP4 segment as one piece, readable while it is still arriving. */
    private suspend fun fmp4Piece(url: String, durationMs: Long): Boolean =
        call(url).use { response ->
            if (!response.isSuccessful) return false
            session.beginPiece()
            val buffer = ByteArray(READ_BYTES)
            response.body.byteStream().use { input ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    session.write(buffer, 0, n)
                    session.flush()
                    started = true
                }
            }
            session.endPiece(durationMs)
            session.trim(windowMs())
            true
        }

    // --- DASH ---------------------------------------------------------------------------------------

    private suspend fun dash(url: String, firstText: String) {
        var text = firstText
        var representationId: String? = null
        var lastNumber = -1L
        while (true) {
            currentCoroutineContext().ensureActive()
            val manifest = DashManifest.parse(text) ?: throw NotSupported("unreadable DASH manifest")
            if (manifest.contentProtected) throw NotSupported("protected DASH")
            val representation = if (representationId == null) {
                val selection = DashRecordingPlan.selectTracks(manifest) ?: throw NotSupported("DASH without tracks")
                if (selection.needsMux) throw NotSupported("DASH with separate audio and video")
                val chosen = selection.tracks.single()
                if (chosen.mimeType?.contains("webm", ignoreCase = true) == true) throw NotSupported("WebM DASH")
                val init = chosen.initializationUrl ?: throw NotSupported("DASH without an init segment")
                session.setContainer(
                    TimeshiftSession.Container.FMP4,
                    fetchBytes(absolute(url, init) ?: throw NotSupported("unreadable init segment address")),
                )
                representationId = chosen.id
                chosen
            } else {
                manifest.representations.firstOrNull { it.id == representationId }
                    ?: throw Failure("the DASH representation went away")
            }
            val plan = DashRecordingPlan.nextSegments(manifest, representation, lastNumber, clock())
            if (plan.unschedulable) throw NotSupported("unschedulable DASH manifest")
            for (segment in plan.segments) {
                currentCoroutineContext().ensureActive()
                val segmentUrl = absolute(url, segment.url) ?: run {
                    log("timeshift: DASH segment ${segment.number} has an unreadable address — skipped")
                    continue
                }
                if (!fmp4Piece(segmentUrl, segment.durationMs)) log("timeshift: DASH segment ${segment.number} refused")
            }
            lastNumber = plan.lastNumber
            if (!manifest.dynamic) throw Failure("the DASH manifest is not live")
            delay(DashRecordingPlan.pollIntervalMs(manifest, representation))
            text = fetchText(url)
        }
    }

    // --- HTTP ---------------------------------------------------------------------------------------

    private fun call(url: String): Response {
        val builder = Request.Builder().url(url).header("User-Agent", request.userAgent)
        request.headers.forEach { (name, value) -> if (!name.equals("User-Agent", true)) builder.header(name, value) }
        return client.newCall(builder.build()).also { current = it }.execute()
    }

    private fun fetchText(url: String): String = call(url).use { response ->
        if (!response.isSuccessful) throw Failure("HTTP ${response.code}", response.code)
        response.body.string()
    }

    private fun fetchBytes(url: String): ByteArray = call(url).use { response ->
        if (!response.isSuccessful) throw Failure("HTTP ${response.code}", response.code)
        response.body.bytes()
    }

    private fun absolute(base: String, uri: String): String? = resolveSegmentUrl(base, uri)

    private companion object {
        const val PEEK_BYTES = 1024L
        const val READ_BYTES = 64 * 1024
        /** Half a megabyte without one TS sync pattern is not a transport stream. */
        const val NOT_TS_BYTES = 512L * 1024
        /** How far behind the HLS live edge the buffer starts, in segments — where a player would. */
        const val START_SEGMENTS = 3
    }
}

/**
 * [uri] resolved against [base]. OkHttp's resolver first: signed CDN tokens carry characters such as
 * `|`, `^` and spaces that `java.net.URI` refuses outright, which silently dropped every segment of
 * such a stream. `URI` stays as the fallback for a base OkHttp cannot parse.
 */
internal fun resolveSegmentUrl(base: String, uri: String): String? =
    base.toHttpUrlOrNull()?.resolve(uri)?.toString()
        ?: runCatching { java.net.URI(base).resolve(uri).toString() }.getOrNull()