package tv.own.owntv.core.timeshift

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.io.File
import java.util.UUID

/**
 * Which timeshift buffers exist and whether each is downloading. Process-wide: one
 * buffer downloading at most — the channel being watched — and at most one *parked*: a channel the user
 * left, kept for [TimeshiftRules.PARKED_GRACE_MS] so coming back offers "Resume from buffer".
 *
 * **Whether anyone is watching is read from the buffer itself.** A buffer with no player reading it for
 * [IDLE_PARK_MS] is parked — its download stops, so the provider connection is free again — and a player
 * that starts reading a parked buffer (the television restoring a channel after the screensaver) starts
 * the download again. That one rule covers every way playback can stop without the controller being
 * told: Home, the sleep timer, Multiview taking over, a phone put away with nothing playing. A paused
 * player keeps its connection open, so a pause is never mistaken for leaving.
 *
 * Every public call is safe from the main thread; file and network work happens on [scope].
 */
class TimeshiftManager(
    private val client: OkHttpClient,
    private val root: () -> File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idleParkMs: Long = IDLE_PARK_MS,
) {
    constructor(context: Context, client: OkHttpClient) : this(client, { TimeshiftStorage.root(context) })

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    private inner class Buffer(
        val session: TimeshiftSession,
        var target: TimeshiftDownloader.Target,
        var windowMs: Long,
    ) {
        var download: Job? = null
        /** The download it was parked with, which can be inside a read for a moment longer. */
        var ending: Job? = null
        var idleJob: Job? = null
        var closeJob: Job? = null
        /** The wall-clock instant on screen when the user left, for "Resume from buffer". */
        var leftAtWallMs: Long? = null
        /** When it was parked, on the wall clock — see [outlived]. */
        var parkedAtWallMs: Long? = null
        val parked: Boolean get() = download == null

        /** How the first download ended, if it did before anything was saved — see [awaitFirstPiece]. */
        val firstResult = CompletableDeferred<TimeshiftDownloader.Result>()
        /** Calls of [open] waiting for the first piece. */
        var openers = 0
        /** A caller was given this buffer: from then on no waiting [open] may close it. */
        var handedOut = false
    }

    /**
     * Parked past [TimeshiftRules.PARKED_GRACE_MS] on the wall clock. The close timer alone cannot be
     * trusted for that: it counts only while the CPU runs, and a television in standby sleeps it, so a
     * buffer parked for an hour is still there when the screen comes back.
     */
    private fun outlived(buffer: Buffer): Boolean =
        buffer.parkedAtWallMs?.let { clock() - it > TimeshiftRules.PARKED_GRACE_MS } == true

    private var active: Buffer? = null
    private var parked: Buffer? = null
    private var watchingKey: String? = null
    private var replaceJob: Job? = null

    private val _gaveUp = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 4)

    /** `token to reason`: a buffer that had been playing lost its connection for good. It is closed. */
    val gaveUp: SharedFlow<Pair<String, String>> = _gaveUp.asSharedFlow()

    /**
     * Why the last [open] could not make a copy, for the app's error log and the tune's own log line:
     * "only 412 MB free", "encrypted HLS", "no data in 12000ms"… Null when the last open succeeded.
     * Most TV users can't read logcat, and "no rewind on this channel" is otherwise unanswerable.
     */
    @Volatile var lastRefusal: String? = null
        private set

    /**
     * Where this manager's own verdicts go, besides Logcat: the app's playback report.
     *
     * Set by the player. Logcat is not available to the app itself (READ_LOGS is signature-only), so
     * without this the only record of *why* a copy stopped — a refused address, a dropped connection,
     * giving up after three tries — was a dialer dump that Ray has to produce by hand at the roadside.
     */
    @Volatile var onDiagnostic: ((String) -> Unit)? = null

    /** One line to Logcat and, if the player asked for it, to the report. */
    private fun trace(line: String) {
        android.util.Log.i(TAG, line)
        onDiagnostic?.invoke(line)
    }

    private fun refusalOf(result: TimeshiftDownloader.Result): String = when (result) {
        is TimeshiftDownloader.Result.Unsupported -> result.why
        is TimeshiftDownloader.Result.Refused -> result.why
        is TimeshiftDownloader.Result.GaveUp -> result.why
    }

    /** What [open] hands back: the buffer, and where the user was when they last left it (a return). */
    class Opened(val session: TimeshiftSession, val resumeAtWallMs: Long?)

    /**
     * The buffer for [channelKey], downloading: the running one, the parked one woken up, or a new one.
     * Null when this stream cannot be buffered (unsupported, refused, too little space) or another
     * channel was opened meanwhile — the caller then plays the channel the ordinary way. Any other
     * channel's download is parked first, so there is never a second connection.
     */
    suspend fun open(
        channelKey: String,
        target: TimeshiftDownloader.Target,
        windowMinutes: Int,
        firstPieceTimeoutMs: Long,
        /** What was on screen of the channel being left, for its own "Resume from buffer" later. */
        leavingWallMs: Long? = null,
    ): Opened? {
        val windowMs = windowMinutes * 60_000L
        synchronized(lock) {
            watchingKey = channelKey
            existingLocked(channelKey, target, windowMs, leavingWallMs)
        }?.let { (buffer, resumeAt) -> return awaitFirstPiece(buffer, firstPieceTimeoutMs, resumeAt) }
        val folder = root()
        val space = withContext(Dispatchers.IO) { folder.mkdirs(); folder.usableSpace }
        if (!TimeshiftRules.canStart(space)) {
            val why = "only ${space / (1024 * 1024)} MB free"
            lastRefusal = why
            trace("not buffering: $why")
            return null
        }
        val (buffer, resumeAt) = synchronized(lock) {
            // The disk can take its time, and everything may have changed meanwhile. Another channel was
            // chosen: that one keeps the connection. The same channel was opened twice: both get one buffer.
            if (watchingKey != channelKey) return null
            existingLocked(channelKey, target, windowMs, leavingWallMs)
                ?: (createLocked(channelKey, target, windowMs, folder) to null)
        }
        return awaitFirstPiece(buffer, firstPieceTimeoutMs, resumeAt)
    }

    /** The running or parked buffer of [channelKey], downloading, and where the user left it; null without one. */
    private fun existingLocked(
        channelKey: String,
        target: TimeshiftDownloader.Target,
        windowMs: Long,
        leavingWallMs: Long?,
    ): Pair<Buffer, Long?>? {
        val current = active
        if (current != null && current.session.channelKey == channelKey) {
            current.windowMs = windowMs
            current.openers++
            return current to null
        }
        // The parked buffer is taken out BEFORE the channel being left is parked: parking evicts
        // whatever is parked, and on a return (A → B → A) that is exactly the buffer wanted.
        val waiting = parked?.takeIf { it.session.channelKey == channelKey }
        val back = waiting?.takeUnless(::outlived)
        if (waiting != null && back == null) closeBuffer(waiting) // too old to resume: a new one
        if (back != null) {
            parked = null
            back.closeJob?.cancel()
        }
        current?.let { parkLocked(it, leftAtWallMs = leavingWallMs) }
        if (back == null) return null
        back.target = target
        back.windowMs = windowMs
        lastRefusal = null
        back.session.markGap()
        startDownloadLocked(back)
        active = back
        back.handedOut = true
        back.openers++
        return back to back.leftAtWallMs
    }

    private fun createLocked(channelKey: String, target: TimeshiftDownloader.Target, windowMs: Long, folder: File): Buffer {
        val token = UUID.randomUUID().toString().replace("-", "")
        val session = TimeshiftSession(token, channelKey, File(folder, token), clock)
        val buffer = Buffer(session, target, windowMs)
        buffer.openers++
        active = buffer
        TimeshiftServer.register(session)
        session.onReadersChanged = { onReadersChanged(buffer) }
        startDownloadLocked(buffer, buffer.firstResult)
        return buffer
    }

    /** Waits for the first piece, or the download's refusal — whichever comes first. */
    private suspend fun awaitFirstPiece(buffer: Buffer, firstPieceTimeoutMs: Long, resumeAtWallMs: Long?): Opened? {
        val session = buffer.session
        val result = buffer.firstResult
        val deadline = clock() + firstPieceTimeoutMs
        try {
            if (synchronized(lock) { buffer.handedOut }) return Opened(session, resumeAtWallMs)
            while (clock() < deadline && !result.isCompleted) {
                if (withContext(Dispatchers.IO) { session.awaitFirstPiece(FIRST_PIECE_SLICE_MS) }) {
                    synchronized(lock) { buffer.handedOut = true }
                    // Idle-parking counts from here: the player is about to be told the address.
                    onReadersChanged(buffer)
                    lastRefusal = null
                    return Opened(session, resumeAtWallMs)
                }
            }
            val why = if (result.isCompleted) refusalOf(result.await()) else "no data in ${firstPieceTimeoutMs}ms"
            lastRefusal = why
            trace("not buffering: $why")
            return null
        } finally {
            // Refused, too slow, or the caller gave up during the wait (a newer tune, Back). It never learns
            // of this buffer, so nothing else would stop the download: it would hold the provider connection
            // until the next tune. Unless another open of the channel waits for it, or already has it.
            val abandoned = synchronized(lock) { --buffer.openers == 0 && !buffer.handedOut }
            if (abandoned) closeBuffer(buffer)
        }
    }

    /** The user is watching [channelKey] without a buffer (a catch-up channel, or buffering refused). */
    fun watching(channelKey: String?) = synchronized(lock) {
        watchingKey = channelKey
        active?.takeIf { it.session.channelKey != channelKey }?.let { parkLocked(it, leftAtWallMs = null) }
        scheduleReplaceLocked()
    }

    /** Stop downloading [session]'s channel but keep it for a return; [leftAtWallMs] is what was on screen. */
    fun park(session: TimeshiftSession, leftAtWallMs: Long?) = synchronized(lock) {
        active?.takeIf { it.session === session }?.let { parkLocked(it, leftAtWallMs) }
    }

    /**
     * True while a copy of a [sourceId] channel is downloading. That download is the user's own picture,
     * but it can run with no player screen open (the TV's preview pane, phone PiP), so background work
     * that asks `WatchSession` alone would not see it. Deliberately not an `OpenStreamRegistry` claim:
     * that is the Multiview/recording budget, which fullscreen playback never spends from.
     */
    fun isSaving(sourceId: Long): Boolean = synchronized(lock) {
        active?.let { it.download != null && it.target.sourceId == sourceId } == true
    }

    /** Everything stops and is deleted — timeshift was switched off. */
    fun closeAll() {
        val all = synchronized(lock) {
            listOfNotNull(active, parked).also { active = null; parked = null }
        }
        all.forEach { closeBuffer(it) }
    }

    // --- Internals ---------------------------------------------------------------------------------

    private fun startDownloadLocked(buffer: Buffer, result: CompletableDeferred<TimeshiftDownloader.Result>? = null) {
        buffer.idleJob?.cancel()
        buffer.parkedAtWallMs = null
        val downloader = TimeshiftDownloader(
            client = client,
            session = buffer.session,
            request = buffer.target,
            windowMs = { buffer.windowMs },
            log = ::trace,
            clock = clock,
        )
        val ending = buffer.ending
        buffer.download = scope.launch {
            // Both write into the same copy; the old one's last words must not be taken for the new one's.
            withTimeoutOrNull(ENDING_MS) { ending?.join() }
            val outcome = downloader.run()
            result?.complete(outcome)
            if (!isActive) return@launch
            // A first download that never saved anything is [open]'s to handle (it plays the channel the
            // ordinary way). Any other end — a buffer that had been saving, or a woken one that could not
            // reconnect — means the channel is lost: the controller is told, and the buffer goes.
            if (result == null || downloader.started) {
                val why = when (outcome) {
                    is TimeshiftDownloader.Result.GaveUp -> outcome.why
                    is TimeshiftDownloader.Result.Refused -> outcome.why
                    is TimeshiftDownloader.Result.Unsupported -> outcome.why
                }
                // Closed before it is announced: the controller opens the channel again at once, and [open]
                // must not hand that tune this dying buffer as the channel's running one.
                closeBuffer(buffer)
                _gaveUp.tryEmit(buffer.session.token to why)
            }
        }
    }

    private fun parkLocked(buffer: Buffer, leftAtWallMs: Long?) {
        if (active === buffer) active = null
        buffer.download?.let { buffer.ending = it }
        buffer.download?.cancel()
        buffer.download = null
        buffer.idleJob?.cancel()
        // Cancelled under a running write: the tail is torn, not a piece a player may start on. It also
        // marks the gap: whatever is saved next follows a hole, and a player opening the live edge waits for it.
        buffer.session.endTornPiece()
        buffer.parkedAtWallMs = clock()
        buffer.leftAtWallMs = leftAtWallMs ?: buffer.session.playableEdgeWallMs()
        // One parked buffer at most: the older one is gone.
        parked?.takeIf { it !== buffer }?.let { old -> scope.launch { closeBuffer(old) } }
        parked = buffer
        buffer.closeJob?.cancel()
        buffer.closeJob = scope.launch {
            delay(TimeshiftRules.PARKED_GRACE_MS)
            closeBuffer(buffer)
        }
        trace("buffer parked")
        scheduleReplaceLocked()
    }

    /** Another channel watched for [TimeshiftRules.REPLACED_AFTER_MS] deletes the parked buffer at once. */
    private fun scheduleReplaceLocked() {
        replaceJob?.cancel()
        val waiting = parked ?: return
        val other = watchingKey ?: return
        if (other == waiting.session.channelKey) return
        replaceJob = scope.launch {
            delay(TimeshiftRules.REPLACED_AFTER_MS)
            val still = synchronized(lock) { parked === waiting && watchingKey == other }
            if (still) closeBuffer(waiting)
        }
    }

    private fun onReadersChanged(buffer: Buffer) {
        synchronized(lock) {
            val readers = buffer.session.readerCount
            when {
                buffer.session.isClosed -> Unit
                readers > 0 && parked === buffer -> {
                    // A player came back to a parked buffer (a restore after the screensaver): save again.
                    parked = null
                    buffer.closeJob?.cancel()
                    active?.let { parkLocked(it, leftAtWallMs = null) }
                    // Back after the grace (a standby): what was saved before is too old to keep. The
                    // player stays connected and is served from the first new piece.
                    if (outlived(buffer)) {
                        buffer.session.discardSaved()
                        buffer.leftAtWallMs = null
                    }
                    buffer.session.markGap()
                    startDownloadLocked(buffer)
                    active = buffer
                    watchingKey = buffer.session.channelKey
                    trace("buffer resumed by a returning player")
                }
                readers > 0 -> buffer.idleJob?.cancel()
                active === buffer -> {
                    buffer.idleJob?.cancel()
                    buffer.idleJob = scope.launch {
                        delay(idleParkMs)
                        synchronized(lock) {
                            if (active === buffer && buffer.session.readerCount == 0) parkLocked(buffer, leftAtWallMs = null)
                        }
                    }
                }
            }
        }
    }

    private fun closeBuffer(buffer: Buffer) {
        synchronized(lock) {
            if (active === buffer) active = null
            if (parked === buffer) parked = null
            buffer.download?.cancel()
            buffer.download = null
            buffer.idleJob?.cancel()
            buffer.closeJob?.cancel()
        }
        TimeshiftServer.unregister(buffer.session)
        scope.launch { buffer.session.close() }
    }

    private companion object {
        /** Longer than a cancelled read normally takes to return, short enough to wait for. */
        const val ENDING_MS = 2_000L
        const val TAG = "Timeshift"
        /** No player reading this long = nobody is watching; a handover between engines takes ≈1 s. */
        const val IDLE_PARK_MS = 4_000L
        const val FIRST_PIECE_SLICE_MS = 250L
    }
}
