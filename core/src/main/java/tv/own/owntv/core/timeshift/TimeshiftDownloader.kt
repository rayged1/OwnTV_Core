package tv.own.owntv.core.timeshift

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import tv.own.owntv.core.recording.DashManifest
import tv.own.owntv.core.recording.DashRecordingPlan
import tv.own.owntv.core.recording.HlsAes
import tv.own.owntv.core.recording.HlsMediaPlaylist
import java.io.ByteArrayInputStream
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
 * HLS `METHOD=AES-128` is decrypted as it arrives, as the recorder does: the key is a plain URL every
 * player fetches, and a saved copy of ciphertext is a channel no engine can open.
 *
 * What it cannot turn into one stream — other encrypted HLS, separate audio (HLS renditions, two-track DASH),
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

    /** Where the last HLS cycle got to, kept across a reconnect so a failed poll repeats nothing. */
    private var hlsLastSequence = -1L

    /** The same for a DASH channel, by segment number. */
    private var dashLastNumber = -1L

    /** The stream-clock length of the open HLS TS piece, for a drop that closes it. */
    private var hlsPieceMs: Long? = null

    private class Failure(val why: String, val code: Int? = null) : Exception(why)
    private class NotSupported(val why: String) : Exception(why)

    /** Runs until cancelled (the normal end) or until it has to give up. */
    suspend fun run(): Result = coroutineScope {
        // A blocking read ignores coroutine cancellation; cancelling the call is what frees the provider
        // connection the moment the buffer is parked. Done by a watcher that wakes when the cancel is
        // asked for, not when the download has finished — that is after the blocking read returns, which a
        // panel holding its reply drags out to the read timeout (15–20 s of the provider's only session).
        val watcher = launch(Dispatchers.Unconfined) {
            try {
                awaitCancellation()
            } finally {
                cancelled = true
                current?.cancel()
            }
        }
        session.reconnecting = false
        session.downloading = true
        try {
            withContext(Dispatchers.IO) { loop() }
        } finally {
            session.downloading = false
            watcher.cancel()
        }
    }

    @Volatile private var current: Call? = null

    /** Set the moment the download is cancelled: a call started after that is cancelled at once. */
    @Volatile private var cancelled = false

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
                breakOff()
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
            breakOff()
            if (failures > TimeshiftRules.MAX_RECONNECTS) {
                log("timeshift: giving up after $failures drops — $why")
                return Result.GaveUp(why)
            }
            val wait = TimeshiftRules.reconnectDelayMs(failures)
            log("timeshift: connection dropped ($why) — reconnect $failures in ${wait}ms")
            delay(wait)
        }
    }

    /** A dropped connection: close what was open with its stream-clock length, if that is known. */
    private fun breakOff() {
        session.reconnecting = true
        val pieceMs = hlsPieceMs
        if (pieceMs != null) {
            session.endPiece(pieceMs)
            hlsPieceMs = null
            session.markGap()
        } else {
            session.endTornPiece()
        }
    }

    private suspend fun attempt() {
        val url = request.url() ?: throw Failure("no stream address")
        // A playlist's own answer is closed before its segments are fetched: held open for as long as the
        // channel is saved, it can be the account's only connection.
        val follow: suspend () -> Unit = call(url).use { response ->
            if (!response.isSuccessful) throw Failure("HTTP ${response.code}", response.code)
            val peek = response.peekBody(PEEK_BYTES).string()
            val type = response.header("Content-Type")
            val finalUrl = response.request.url.toString()
            when {
                HlsMediaPlaylist.looksLikePlaylist(type, peek) -> text(response).let { { hls(finalUrl, it) } }
                DashManifest.looksLikeDashManifest(type, peek) -> text(response).let { { dash(finalUrl, it) } }
                else -> return transportStream(response.body.byteStream())
            }
        }
        follow()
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
        val cutter = TsCutter(
            resumeAfterPcrMs = resumeAfter,
            savedStreamFlaggedRandomAccess = session.savedStreamFlaggedRandomAccess,
            wallClock = clock,
        )
        val sink = PieceSink()
        val buffer = ByteArray(READ_BYTES)
        var joinLogged = false
        input.use {
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = it.read(buffer)
                // A read that returns after the park is the old channel's: it must not land in the copy.
                currentCoroutineContext().ensureActive()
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
                    session.savedStreamFlaggedRandomAccess = cutter.flaggedRandomAccess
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
            val choice = HlsMaster.chooseForRewind(text, request.maxVideoHeight)
                ?: throw NotSupported("every HLS variant has separate sound")
            playlistUrl = absolute(url, choice.variant.uri) ?: throw NotSupported("unreadable HLS variant address")
            text = fetchText(playlistUrl)
        }
        val cutter = TsCutter(
            resumeAfterPcrMs = session.savedPcrMs,
            savedStreamFlaggedRandomAccess = session.savedStreamFlaggedRandomAccess,
            wallClock = clock,
        )
        val sink = PieceSink()
        var lastSequence = hlsLastSequence
        var mapKey: String? = null
        val keys = HashMap<String, ByteArray>()
        while (true) {
            currentCoroutineContext().ensureActive()
            val playlist = HlsMediaPlaylist.parse(text)
            if (playlist.isEncrypted) throw NotSupported("encrypted HLS")
            val map = playlist.segments.firstOrNull()?.map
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
                val aes = segment.key?.let { k ->
                    // Under a key the init segment is encrypted too; that shape is left to the players.
                    if (map != null) throw NotSupported("AES-128 fragmented MP4 HLS")
                    val keyUrl = absolute(playlistUrl, k.uri) ?: throw NotSupported("unreadable HLS key address")
                    Aes(keys.getOrPut(keyUrl) { fetchKey(keyUrl) }, HlsAes.ivFor(segment))
                }
                val ok = if (map != null) {
                    fmp4Piece(segmentUrl, (segment.durationSecs * 1000).toLong())
                } else {
                    tsSegment(segmentUrl, cutter, sink, aes)
                }
                // One refused segment is a hole, not a failure — the recorder's judgement.
                if (!ok) log("timeshift: segment ${segment.sequence} refused")
                lastSequence = segment.sequence
                hlsLastSequence = lastSequence
            }
            if (playlist.endList) throw Failure("the playlist ended")
            delay(playlist.pollIntervalMs)
            text = fetchText(playlistUrl)
        }
    }

    /** The key and IV of one AES-128 segment. */
    private class Aes(val key: ByteArray, val iv: ByteArray)

    private suspend fun tsSegment(url: String, cutter: TsCutter, sink: PieceSink, aes: Aes?): Boolean =
        call(url).use { response ->
            if (!response.isSuccessful) return false
            val buffer = ByteArray(READ_BYTES)
            body(response, aes).use { input ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buffer)
                    currentCoroutineContext().ensureActive() // see [transportStream]
                    if (n < 0) break
                    cutter.feed(buffer, 0, n, sink)
                    if (sink.open) {
                        session.flush()
                        cutter.writtenPcrMs.takeIf { it >= 0 }?.let { session.savedPcrMs = it }
                        session.savedStreamFlaggedRandomAccess = cutter.flaggedRandomAccess
                        hlsPieceMs = cutter.pieceDurationMs()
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
                    currentCoroutineContext().ensureActive() // see [transportStream]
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
        var lastNumber = dashLastNumber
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
            dashLastNumber = lastNumber
            if (!manifest.dynamic) throw Failure("the DASH manifest is not live")
            delay(DashRecordingPlan.pollIntervalMs(manifest, representation))
            text = fetchText(url)
        }
    }

    // --- HTTP ---------------------------------------------------------------------------------------

    private fun call(url: String): Response {
        val builder = Request.Builder().url(url).header("User-Agent", request.userAgent)
        request.headers.forEach { (name, value) -> if (!name.equals("User-Agent", true)) builder.header(name, value) }
        val call = client.newCall(builder.build())
        current = call
        if (cancelled) call.cancel() // parked between the watcher's cancel and this call
        return call.execute()
    }

    private fun fetchText(url: String): String = call(url).use { response ->
        if (!response.isSuccessful) throw Failure("HTTP ${response.code}")
        text(response)
    }

    /** A playlist or manifest body, at most [MAX_MANIFEST_BYTES]. */
    private fun text(response: Response): String = capped(response, MAX_MANIFEST_BYTES, "playlist").toString(Charsets.UTF_8)

    /**
     * The whole body when it is at most [max] bytes; a [Failure] otherwise. These reads land in memory,
     * and a panel answering an address with a stream instead of the small file it names would fill it.
     */
    private fun capped(response: Response, max: Long, what: String): ByteArray {
        val declared = response.body.contentLength()
        if (declared > max) throw Failure("$what too large ($declared bytes)")
        val source = response.body.source()
        source.request(max + 1)
        if (source.buffer.size > max) throw Failure("$what too large")
        return source.buffer.readByteArray()
    }

    /** A segment's bytes: as they arrive, or — under AES-128 — whole and decrypted (CBC needs the end). */
    private fun body(response: Response, aes: Aes?): InputStream {
        if (aes == null) return response.body.byteStream()
        // A wrong key fails the padding check rather than saving noise.
        val clear = runCatching { HlsAes.decrypt(response.body.bytes(), aes.key, aes.iv) }
            .getOrElse { throw Failure("AES-128 segment would not decrypt") }
        return ByteArrayInputStream(clear)
    }

    private fun fetchKey(url: String): ByteArray = call(url).use { response ->
        if (!response.isSuccessful) throw Failure("AES-128 key: HTTP ${response.code}")
        // Judged before reading: a declared length that is not a key's is not a key.
        val declared = response.body.contentLength()
        if (declared >= 0 && declared != HlsAes.KEY_BYTES.toLong()) throw Failure("AES-128 key is not a key")
        capped(response, HlsAes.KEY_BYTES.toLong(), "AES-128 key")
            .takeIf { it.size == HlsAes.KEY_BYTES } ?: throw Failure("AES-128 key is not a key")
    }

    /** An init segment: a few kilobytes, never more than [MAX_INIT_BYTES]. */
    private fun fetchBytes(url: String): ByteArray = call(url).use { response ->
        if (!response.isSuccessful) throw Failure("HTTP ${response.code}")
        capped(response, MAX_INIT_BYTES, "init segment")
    }

    private fun absolute(base: String, uri: String): String? = resolveSegmentUrl(base, uri)

    private companion object {
        const val PEEK_BYTES = 1024L
        const val READ_BYTES = 64 * 1024
        /** Half a megabyte without one TS sync pattern is not a transport stream. */
        const val NOT_TS_BYTES = 512L * 1024
        /** How far behind the HLS live edge the buffer starts, in segments — where a player would. */
        const val START_SEGMENTS = 3
        /** A live playlist or DASH manifest is kilobytes; a long DVR window, a few megabytes at most. */
        const val MAX_MANIFEST_BYTES = 8L * 1024 * 1024
        /** An fMP4 init segment (`ftyp` + `moov`) is a few kilobytes. */
        const val MAX_INIT_BYTES = 2L * 1024 * 1024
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