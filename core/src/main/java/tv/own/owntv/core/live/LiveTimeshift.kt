package tv.own.owntv.core.live

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import tv.own.owntv.core.database.entity.ChannelEntity

/**
 * Live rewind / timeshift: watching a catch-up-capable channel some seconds behind the live edge,
 * out of the provider's rolling archive, and the "watching" clock that says which wall-clock instant
 * the picture actually belongs to.
 *
 * Split out of `LiveViewModel`, which was doing four jobs at once. The seam is deliberately narrow —
 * **offset in, archive load out**: this class owns how far back the user is, when to (re)load, and the
 * two counters that tick while an archive plays. It owns nothing about *how* a stream is opened: the
 * URL construction, the engine handover and `player.play` stay with the view model and arrive here as
 * [loadArchive]. The ladder and its outcome watcher are untouched by design.
 *
 * Everything time-related is injected ([nowMs], [coalesceMs], [tickMs]) and playback is read through
 * [Playback], so the sequencing is unit-testable without a player, a database or a view model.
 */
class LiveTimeshift(
    private val scope: CoroutineScope,
    private val playback: Playback,
    /** Open [ChannelEntity]'s archive starting at the given wall-clock instant, and return the instant
     *  it really starts at (an Xtream archive starts on the minute). Returns null when the URL
     *  could not be built, or the user returned to live while it was being resolved. A null ends the
     *  rewind — see [scheduleLoad]. */
    private val loadArchive: suspend (ChannelEntity, Long, Int) -> Long?,
    /** Scrubbing forward reached the live edge — or an archive could not be opened at all: the caller
     *  puts the real-time stream back on screen. */
    private val onLiveEdge: () -> Unit,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val coalesceMs: Long = 350,
    private val tickMs: Long = 1_000,
    /** The channel's own saved copy, for a channel with no provider archive; null where there is none. */
    private val local: Local? = null,
) {

    /**
     * A copy of the channel saved on this device while it is watched (see
     * `tv.own.owntv.player.LiveTuneController`), rewound instead of the provider's archive when the
     * channel has none. Everything here is the copy of the channel on screen, so the answers are null
     * for any other channel and whenever there is no copy.
     */
    interface Local {
        /** The length of rewind the copy is kept to — the rewind bar's length — or null without a copy. */
        fun windowSec(ch: ChannelEntity): Int?
        /** How far back the copy reaches right now, in seconds. */
        fun depthSec(): Int
        /** The wall-clock instant on screen. Null when nothing is playing from the copy. */
        fun watchingWallMs(): Long?
        /** The newest instant the copy holds — "live" for this channel. */
        fun liveEdgeWallMs(): Long?
        /** Show the copy from [wallMs], or from its live edge when null. */
        fun seek(wallMs: Long?)

        /**
         * Ask to be told when a player on this copy walks over a hole in it — the feed dropped and the
         * bytes past the gap are live, so the picture leaps forward by the hole.
         *
         * The copy's own reader reports it; the app wires [report] to whichever session is on screen.
         * Default no-op so an implementation without a buffer still compiles.
         */
        fun onHole(report: (lostMs: Long) -> Unit) {}
    }

    /** The three things the counters need from whatever is playing. */
    interface Playback {
        val positionMs: Long
        val hasError: Boolean
        val hasActiveStream: Boolean
    }

    private val _offsetSec = MutableStateFlow<Int?>(null) // null = at the live edge; >0 = N s behind
    /** How far behind live the picture is, in seconds. Null while the live edge is on screen. */
    val offsetSec: StateFlow<Int?> = _offsetSec.asStateFlow()

    private val _watchingWallMs = MutableStateFlow<Long?>(null)
    /** The wall-clock instant on screen, for the HUD's second clock. Null when the picture IS the
     *  present (live edge, or a movie/episode). */
    val watchingWallMs: StateFlow<Long?> = _watchingWallMs.asStateFlow()

    /** True while the user is rewound — the guard that stops an engine swap re-tuning at the edge. */
    val isRewound: Boolean get() = _offsetSec.value != null

    private var loadJob: Job? = null
    private var tickJob: Job? = null

    /** Wall-clock instant the loaded archive starts at. Both counters are derived from it plus the
     *  playback position, so one field serves the rewind and the guide catch-up paths alike. */
    private var archiveBaseWall: Long? = null

    /** The channel being rewound in the provider's archive; null outside a rewind. */
    private var rewound: ChannelEntity? = null

    /** What the picture has to get past before a rewind that ends is carried on again: the start of the
     *  archive the user asked for, then the instant each join was made at (see [onArchiveEnded]). */
    private var joinedAtWall = 0L

    /** The rewind that ended in an error, and the instant it had reached, for [retry]. */
    private var lost: Pair<ChannelEntity, Long>? = null

    /** Whether [ch] can be rewound at all: a provider archive, or its own saved copy. */
    fun canRewind(ch: ChannelEntity): Boolean = ch.catchup || local?.windowSec(ch) != null

    /** How deep [ch]'s archive is, in seconds — the bound every jump and scrub is clamped to. A saved
     *  copy says how long it is kept to, so the rewind bar has a steady length while the copy fills. */
    fun windowSec(ch: ChannelEntity): Int = if (!ch.catchup) local?.windowSec(ch) ?: 0 else
        // Capped: `catchup-days` comes from the playlist, and a silly value there overflowed the
        // seconds to a NEGATIVE window, which made beginAt's coerceIn(1, window) an empty range —
        // an IllegalArgumentException in the middle of tuning. A month of archive is already more
        // than any provider keeps.
        CatchupWindow.days(ch.catchupDays) * 24 * 3600

    /** Offsets worth offering for [ch], nearest first. Empty when the channel has no archive. */
    fun jumpOptions(ch: ChannelEntity): List<Int> =
        if (!canRewind(ch)) emptyList() else CatchupJumps.optionsFor(windowSec(ch))

    /**
     * Put [ch] at [offsetSec] behind live (absolute, not relative — this is aiming, so a second pick
     * from the "Go back to…" list must not stack on top of the first).
     */
    fun beginAt(ch: ChannelEntity, offsetSec: Int) {
        if (!canRewind(ch)) return
        val off = archiveFloor(ch, offsetSec.coerceIn(1, reachSec(ch).coerceAtLeast(1)), towardLive = false)
        _offsetSec.value = off
        scheduleLoad(ch, off)
    }

    /**
     * Move [deltaSec] further back (+) or toward live (−) — the rewind/forward buttons and the timeline
     * scrubber. Coalesced, so holding a key scrubs freely and loads the archive once at the final point;
     * reaching the live edge hands back to [onLiveEdge].
     */
    fun scrub(ch: ChannelEntity, deltaSec: Int) {
        if (!canRewind(ch)) return
        val next = archiveFloor(ch, ((_offsetSec.value ?: 0) + deltaSec).coerceIn(0, reachSec(ch)), towardLive = deltaSec < 0)
        if (next == 0) { onLiveEdge(); return }
        _offsetSec.value = next
        scheduleLoad(ch, next)
    }

    /**
     * Follow an archive that someone else already started — the guide catch-up path, which plays one
     * fixed programme rather than a rewind. The "behind live" offset stays null (a programme replay
     * keeps VOD chrome, not the live rewind chrome); only the watching clock runs.
     */
    fun followArchiveFrom(baseWall: Long) {
        loadJob?.cancel() // a fixed programme supersedes any rewind load still coalescing
        rewound = null
        lost = null
        _offsetSec.value = null
        archiveBaseWall = baseWall
        startTick(rewinding = false)
    }

    /**
     * The rewind's archive ended or broke off. A provider is asked for a piece of its archive with a
     * length, so every rewind reaches the end of its piece; going on is this class's job, whatever
     * "Auto-play next" says, because the viewer is watching a channel and not a programme.
     *
     * Opens the archive again from the instant on screen, or hands back to live when that is so close to
     * now that there is no more recording to ask for. False when nothing goes on: not a rewind, or this
     * piece brought the picture no further than the last join, so a provider that serves nothing more is
     * asked once and not for ever. The caller then shows the failure.
     */
    fun onArchiveEnded(): Boolean {
        val ch = rewound ?: return false
        if (loadJob?.isActive == true) return true // the user has already asked for another point
        val watched = rewoundTo() ?: return false
        if (watched - joinedAtWall < MIN_PROGRESS_MS) return false
        val behindMs = nowMs() - watched
        if (behindMs <= CatchupContinue.LIVE_EDGE_MS) {
            onLiveEdge()
            return true
        }
        val off = (behindMs / 1000).toInt()
        _offsetSec.value = off
        scheduleLoad(ch, off, fromWall = watched, join = true)
        return true
    }

    /**
     * Retry on the error screen of a rewind: the archive again, from the instant it had reached. False when
     * no rewind failed, so the caller retries whatever else is on screen.
     */
    fun retry(): Boolean {
        val (ch, wall) = lost ?: rewound?.let { ch -> rewoundTo()?.let { ch to it } } ?: return false
        val off = ((nowMs() - wall) / 1000).toInt().coerceAtLeast(1)
        _offsetSec.value = off
        scheduleLoad(ch, off, fromWall = wall)
        return true
    }

    /** The instant on screen of a rewind into the provider's archive; null when there is none. */
    private fun rewoundTo(): Long? =
        archiveBaseWall?.takeIf { _offsetSec.value != null }?.let { it + playback.positionMs }

    /**
     * Drop every trace of a live rewind: the pending archive load, the counters and the offset the HUD
     * reads from.
     *
     * Anything that puts the channel back on a real-time stream has to call this. The rewind lives in
     * its own state, apart from tune state, so an engine change (compatibility mode, a ladder fallback)
     * would otherwise throw the user back to the live edge while the counter kept ticking upward
     * against a stream that was no longer the archive.
     */
    fun clear() {
        loadJob?.cancel()
        tickJob?.cancel()
        followingLocal = false
        rewound = null
        lost = null
        _offsetSec.value = null
        archiveBaseWall = null
        _watchingWallMs.value = null
    }

    /**
     * A provider archive is never asked for less than [CatchupJumps.MIN_OFFSET_SEC] behind live: one 30 s
     * rewind, floored to the current minute, asked the panel for a recording not yet written — a stream
     * that starts with no picture. Inside that last minute a step back lands on the minimum and a
     * step forward goes live, so the forward key always reaches the edge. The saved copy has no such gap.
     */
    private fun archiveFloor(ch: ChannelEntity, offsetSec: Int, towardLive: Boolean): Int = when {
        !ch.catchup || offsetSec == 0 || offsetSec >= CatchupJumps.MIN_OFFSET_SEC -> offsetSec
        towardLive -> 0
        else -> CatchupJumps.MIN_OFFSET_SEC
    }

    /** How far back a jump or scrub may go: the archive's depth, or what the saved copy holds now. */
    private fun reachSec(ch: ChannelEntity): Int =
        if (ch.catchup) windowSec(ch) else local?.takeIf { it.windowSec(ch) != null }?.depthSec() ?: 0

    /** [fromWall] is the exact instant to open, null for [offsetSec] behind the moment of loading. [join]
     *  marks a load that carries on a rewind which ended, rather than one the user asked for. */
    private fun scheduleLoad(ch: ChannelEntity, offsetSec: Int, fromWall: Long? = null, join: Boolean = false) {
        loadJob?.cancel()
        tickJob?.cancel()
        if (!ch.catchup && local != null) {
            // The saved copy: re-open it at the aimed instant. The follower below keeps the counters.
            loadJob = scope.launch {
                delay(coalesceMs)
                val edge = local.liveEdgeWallMs() ?: nowMs()
                localSettleUntil = nowMs() + LOCAL_SETTLE_MS
                local.seek(edge - offsetSec * 1000L)
            }
            return
        }
        lost = null
        rewound = ch
        loadJob = scope.launch {
            delay(coalesceMs) // coalesce rapid rewind/forward presses into one archive load
            val startMs = loadArchive(ch, fromWall ?: (nowMs() - offsetSec * 1000L), offsetSec)
            if (startMs == null) {
                // No archive opened — the provider has no recording, or the URL could not be built.
                // The offset used to survive that, so the HUD went on claiming the viewer was ten
                // minutes behind live over a picture that had never left the live edge, and the engine
                // toggle stayed hidden behind [isRewound] for a rewind that did not exist. Hand back to
                // live instead: it is the one state that is honest whichever way the rewind was entered
                // — including from the browse list, where the channel was never tuned at all.
                //
                // Skipped when the offset is already null, which is the other reason for a null: the
                // user reached the live edge while this load was being resolved, and re-tuning would
                // interrupt the stream they are already watching.
                if (_offsetSec.value != null) {
                    _offsetSec.value = null
                    onLiveEdge()
                }
                return@launch
            }
            // The archive's real start, not the asked-for one: both counters are measured from it.
            archiveBaseWall = startMs
            joinedAtWall = if (join && fromWall != null) fromWall else startMs
            startTick(rewinding = true)
        }
    }

    /**
     * The one 1 Hz ticker. There used to be two — one for the rewind counter, one for the
     * watching clock — and they were not exclusive: jumping into a rewind from a catch-up programme
     * left the clock's loop running alongside the new one, both writing the same value every second.
     *
     * Both counters read the same two inputs (the archive's start instant and the playback position),
     * so one loop serves both. [rewinding] is the only difference and it is small: a rewind also
     * recomputes "behind live", and treats a failed archive as the end of the rewind rather than just
     * the end of the clock.
     */
    private fun startTick(rewinding: Boolean) {
        tickJob?.cancel()
        tickJob = scope.launch {
            // The catch-up path paints its clock straight away; the rewind path already has an offset
            // on screen from the caller, and its first honest reading needs a position to exist.
            if (!rewinding) emitWatching()
            while (true) {
                delay(tickMs)
                if (archiveBaseWall == null) break
                if (rewinding && _offsetSec.value == null) break
                // The archive failed. A rewind that had been playing is carried on. Otherwise the failure
                // ends the rewind outright: leaving the offset set kept the rewind UI (and its "behind
                // live" figure) alive over an error screen. [retry] still knows where it was.
                if (playback.hasError) {
                    if (!rewinding) {
                        _watchingWallMs.value = null
                    } else if (!onArchiveEnded()) {
                        val at = rewound?.let { ch -> rewoundTo()?.let { ch to it } }
                        clear()
                        lost = at
                    }
                    break
                }
                // The stream is gone entirely (player stopped, another item took over). Stop ticking, but
                // a rewind keeps its offset — a reload in flight still counts as the same rewind.
                if (!playback.hasActiveStream) {
                    if (!rewinding) _watchingWallMs.value = null
                    break
                }
                if (rewinding) {
                    // offset = realNow − watched time = realNow − (archive start + playback position).
                    // Pausing makes it grow: you fall further behind.
                    val base = archiveBaseWall ?: break
                    val behindSec = (nowMs() - (base + playback.positionMs)) / 1000
                    _offsetSec.value = behindSec.toInt().coerceAtLeast(0)
                }
                emitWatching()
            }
        }
    }

    private fun emitWatching() {
        _watchingWallMs.value = archiveBaseWall?.let { it + playback.positionMs }
    }

    // --- The saved copy -----------------------------------------------------------------------

    /** Until then a re-opened copy is still starting, so its position says nothing yet. */
    private var localSettleUntil = 0L
    private var followingLocal = false

    init {
        if (local != null) {
            // The copy leapt a hole: state the offset that is true now, at once. The follower below
            // would get there on its next tick, but until it does the badge claims a rewind that the
            // picture has already lost — and it is the badge the viewer is reading when the leap happens.
            local.onHole { reanchor() }
            scope.launch { followLocal(local) }
        }
    }

    /**
     * The copy stepped over a hole, so the picture is no longer where the offset said. Measure it again
     * against the copy's own edge and say so — [clear] and the follower would otherwise leave the HUD
     * showing "30 s behind live" over a picture at the edge.
     */
    private fun reanchor() {
        val l = local ?: return
        val watching = l.watchingWallMs()
        val edge = l.liveEdgeWallMs()?.coerceAtMost(nowMs())
        if (watching == null || edge == null) return
        val behind = ((edge - watching) / 1000).toInt()
        if (behind > LOCAL_LIVE_SLACK_SEC) {
            followingLocal = true
            _offsetSec.value = behind
            _watchingWallMs.value = watching
        } else {
            followingLocal = false
            _offsetSec.value = null
            _watchingWallMs.value = null
        }
    }

    /**
     * How far behind its own newest picture the copy on screen is — read once a second. Nothing has to
     * tell this that the user paused: a paused picture simply falls behind, and the HUD's rewind chrome
     * appears with the right figure, exactly as after a rewind. Back within [LOCAL_LIVE_SLACK_SEC] of the
     * edge is live again. Measured against the copy's edge rather than the clock, so the few seconds a
     * saved piece takes to arrive never read as "behind".
     */
    private suspend fun followLocal(l: Local) {
        while (true) {
            delay(tickMs)
            if (archiveBaseWall != null) continue // the provider's archive is in charge
            val watching = l.watchingWallMs()
            // The copy cannot hold an instant the wall clock has not reached yet. When the saved
            // chain's wallStarts run ahead of real time the raw edge invents a gap: on 2026-12-04 a
            // drive reported 39.9s behind live off this number while the catch-up gate, clamping to
            // now, read 10s off the same piece and was right. Clamp here too, so the counter, the
            // player's badge and the gate all quote one figure.
            val edge = l.liveEdgeWallMs()?.coerceAtMost(nowMs())
            if (watching == null || edge == null) {
                if (followingLocal) {
                    followingLocal = false
                    _offsetSec.value = null
                    _watchingWallMs.value = null
                }
                continue
            }
            if (nowMs() < localSettleUntil) continue
            val behind = ((edge - watching) / 1000).toInt()
            if (behind > LOCAL_LIVE_SLACK_SEC) {
                followingLocal = true
                _offsetSec.value = behind
                _watchingWallMs.value = watching
            } else if (followingLocal) {
                followingLocal = false
                _offsetSec.value = null
                _watchingWallMs.value = null
            }
        }
    }

    private companion object {
        /** Behind the copy's edge by no more than this is "live" (a player keeps a few seconds buffered). */
        const val LOCAL_LIVE_SLACK_SEC = 8
        const val LOCAL_SETTLE_MS = 3_000L

        /** How far a rewind has to play before its end is worth another load. */
        const val MIN_PROGRESS_MS = 10_000L
    }
}
