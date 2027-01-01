package tv.own.owntv.player

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.entity.playStreamUrl
import tv.own.owntv.core.database.entity.resolveStreamUrl
import tv.own.owntv.core.epg.displayLogoUrl
import tv.own.owntv.core.player.EnginePreference
import tv.own.owntv.core.player.ForceMpvStore
import tv.own.owntv.core.player.enginePinKey
import tv.own.owntv.core.settings.LiveBuffer
import tv.own.owntv.core.settings.LiveLatency
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.settings.SourceOverrides
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.network.StreamHeaders
import tv.own.owntv.core.stalker.ReconnectUrlProvider
import tv.own.owntv.core.stalker.StalkerClient
import tv.own.owntv.core.stalker.StreamUrlResolver
import tv.own.owntv.core.timeshift.TimeshiftDownloader
import tv.own.owntv.core.timeshift.TimeshiftManager
import tv.own.owntv.core.timeshift.TimeshiftServer
import tv.own.owntv.core.timeshift.TimeshiftSession

/**
 * One live channel from "tune" to "playing" or "gave up", for both apps.
 *
 * This is the orchestration the television's `LiveViewModel` and the phone's `LiveTuner` each carried
 * in their own ~600 lines, and which had drifted apart: engine routing ([LiveRouting]), the fallback
 * [LiveLadder] and its "Give up after" alarm, the ExoPlayer ⇄ mpv handover with its decoder-release
 * wait, the Prefer-HLS `.ts` rung, HLS-redirect learning, the Stalker reconnect link and the
 * per-playlist overrides. Each app now keeps only presentation — which channel is on screen, the HUD,
 * history, casting.
 *
 * **Every tune is one job, and a newer one cancels it** ([launch]). Two quick picks can no longer
 * finish in the wrong order, and a catch-up started while a live tune is still resolving is not then
 * overtaken by it.
 *
 * Everything is main-thread: [scope] must be a Main-dispatched scope, as the engines require.
 */
class LiveTuneController(
    private val scope: CoroutineScope,
    private val engines: LiveEngines,
    private val host: Host,
) {

    /** What the controller needs from outside the engines. [CoreHost] is the one both apps use. */
    interface Host {
        suspend fun sourceOf(sourceId: Long): SourceEntity?
        /** A Stalker playlist stores a portal command, minted into a URL per play. */
        fun needsResolve(source: SourceEntity?): Boolean
        suspend fun resolve(source: SourceEntity, cmd: String): String?
        /** true = pinned to mpv, false = pinned to ExoPlayer, null = follow the setting. */
        suspend fun enginePin(channel: ChannelEntity): Boolean?
        suspend fun pin(channel: ChannelEntity, onMpv: Boolean)
        suspend fun globalPreference(): EnginePreference
        /** Settings → "Give up on a channel after", in seconds; 0 is Never. */
        suspend fun globalBudgetSecs(): Int
        fun meta(channel: ChannelEntity): MediaMeta
        /** Mirror a ladder decision into the user-visible playback error log. */
        fun recordLadderEvent(onExo: Boolean, reason: PlayerFailureReason, detail: String)
        /**
         * A [PlaybackFailure] as a log line should read. The app resolves its own wording; anywhere else
         * the typed name is better than nothing. Never the bare `toString()` of the object — that is how
         * `mpv couldn't play it: Channel` reached a support report.
         */
        fun failureText(failure: PlaybackFailure): String = failure.toString()
        fun nowMs(): Long = android.os.SystemClock.elapsedRealtime()
        /** An engine has just taken the stream (the phone publishes its media session here). */
        fun onEngineStarted() {}
        /** A handover is re-opening the channel at its live edge, so any rewind is over. */
        fun onBackToLiveEdge() {}
        /** The saved-copy buffers; null where there are none (tests). */
        val timeshift: TimeshiftManager? get() = null
        /** Settings → the window in minutes while local timeshift is on; null while it is off. */
        suspend fun timeshiftWindowMinutes(): Int? = null
        /**
         * A channel could not hold a rewind buffer, and why ("encrypted HLS", "only 412 MB free").
         * The app writes it to its own error log, where a user can read it without logcat.
         */
        fun timeshiftRefused(channelName: String, why: String) {}
        /** Settings → what coming back to a kept copy does ("Continue where you left off?"). */
        suspend fun timeshiftResumeMode(): SettingsRepository.ResumeMode = SettingsRepository.ResumeMode.ASK
        /** Settings → Maximum video quality, for the variant a buffer saves; null for none. */
        suspend fun maxVideoHeight(): Int? = null
        /** A download is using the only stream [sourceId] allows, so the preview pane must not take it. */
        fun downloadHoldsOnlyStream(sourceId: Long): Boolean = false
        fun recordingBlocksPreview(channel: ChannelEntity): Boolean = false
    }

    /**
     * The channel on screen is playing from its saved copy ([session]: how far back it reaches, its
     * gaps; [timeshiftWatchingWallMs]: what is on screen). [resumeAtWallMs] is set when the user came back
     * to a channel they had left: where they were, for "Resume from buffer / Go live".
     */
    class LocalTimeshift(
        val session: TimeshiftSession,
        val resumeAtWallMs: Long?,
    )

    private val _liveOnExo = MutableStateFlow(false)

    /**
     * Whether live is on ExoPlayer right now — false is mpv. The *actual* engine rather than the pin:
     * an automatic handover leaves a channel on mpv while still unpinned.
     */
    val liveOnExo: StateFlow<Boolean> = _liveOnExo.asStateFlow()

    private val _previewBlocked = MutableStateFlow(false)

    /** True while the preview pane is held back because its panel allows one stream and mpv — or a
     *  download — has it. */
    val previewBlockedSingleSession: StateFlow<Boolean> = _previewBlocked.asStateFlow()

    private val recall = ChannelRecall()

    private var ts: TimeshiftSession? = null
    /** What the rewind UI wants told when a player walks over a hole in that copy (see [LiveTimeshift.Local.onHole]). */
    private var copyHoleListener: ((lostMs: Long) -> Unit)? = null
    /** The piece the engine's stream starts at; null is the live edge. */
    private var tsFromIndex: Long? = null
    /**
     * How far behind the copy's edge the viewer put the picture *on purpose*, or null at the edge.
     *
     * Set only by [seekTimeshift] — the one door a viewer's rewind, "Go back to…" or resume comes
     * through — and never by the catch-up's own seeks, so a recovery can restore the viewer's intent
     * instead of overwriting it. Measured 2026-12-09: a deliberate 30 s rewind, one provider stall,
     * and the catch-up rejoined the edge 8 s behind it, silently turning "I am watching 30 s back"
     * into "I am live" forty-five seconds later.
     */
    @Volatile private var viewerOffsetMs: Long? = null
    private var tsRequest: LiveRequest? = null
    /** One re-open of a live address mpv failed to start, per tune — see [watchMpv]. */
    private var mpvOpenRetried = false
    private var tsWindowSec = 0
    private val _localTimeshift = MutableStateFlow<LocalTimeshift?>(null)

    /** Non-null while the channel plays from its saved copy (see [LocalTimeshift]). */
    val localTimeshift: StateFlow<LocalTimeshift?> = _localTimeshift.asStateFlow()

    init {
        host.timeshift?.let { manager ->
            scope.launch {
                manager.gaveUp.collect { (token, why) -> if (ts?.token == token) onTimeshiftLost(why) }
            }
        }
    }

    /** The channel watched before the one on screen — the "previous channel" key's target. The app
     *  still vets it (profile, playlists, adult filter) before tuning it. */
    val previousChannel: StateFlow<ChannelEntity?> = recall.previous

    /** A channel the user is watching that did not go through [start] — the phone's cast hand-off, where
     *  the receiver plays it. Without this, casting would leave "previous channel" pointing at the past. */
    fun noteWatched(channel: ChannelEntity) = recall.onWatched(channel)

    /** The channel this controller is tuning or playing full-screen; null when it is not driving one. */
    private var current: ChannelEntity? = null

    /** Set when the saved copy just gave up: the retune that follows plays the channel directly, once. */
    private var copyLost = false

    private val ladder = LiveLadder()

    init {
        // A slideshow on ExoPlayer goes to mpv while this tune still has an mpv rung; with none ("ExoPlayer
        // only", or mpv already tried) the moving picture is kept rather than replaced by an error.
        engines.setSlideshowHandOff {
            current?.let { !ladder.owns(it.streamUrl) || ladder.hasUntried(onMpv = true) } ?: true
        }
    }

    private var armedBudgetMs: Long = LiveLadder.NO_BUDGET

    /**
     * The channel whose ExoPlayer rung is the explicit `.ts` one. Keyed by channel, not a bare flag: the
     * preview tunes through [exoUrlFor] too, so a flag left set by one channel's TS rung would send every
     * other channel's preview to `.ts` until the next tune.
     */
    private var forceTsFor: String? = null

    /** The Stalker command whose minted URL ExoPlayer holds, so a re-focus or a promote can tell "same
     *  channel" without minting again — the engine's own URL is the minted link, not the command. */
    private var exoStalkerCmd: String? = null

    /** The channel whose stream this controller last gave ExoPlayer. A promotion needs it as well as the
     *  URL: two playlist entries can share a URL and differ in headers, User-Agent and saved zoom. */
    private var exoChannel: ChannelEntity? = null

    /** Whether ExoPlayer holds [channel]'s stream in a state worth promoting (not failed). */
    private fun exoHolds(channel: ChannelEntity): Boolean = exoChannel?.id == channel.id && !engines.exoFailed

    private fun exoPlay(channel: ChannelEntity, url: String, muted: Boolean, request: LiveRequest) {
        exoChannel = channel
        engines.exoPlay(url, muted, request)
    }

    /** The tune no engine has the stream of yet; the engines take Play and Pause for it (see [WaitingTune]). */
    private var waiting: WaitingTune? = null

    /** A channel is being opened and no engine has its stream yet: an app asking "is anything playing"
     *  finds both engines idle then, although Play and Pause already count. */
    val opening: Boolean get() = waiting != null

    private val _waitingForEngine = MutableStateFlow(false)

    /** [opening] as it changes, for a player's waiting ring: neither engine says "loading" yet. */
    val waitingForEngine: StateFlow<Boolean> = _waitingForEngine.asStateFlow()

    private fun setWaiting(tune: WaitingTune?) {
        waiting = tune
        _waitingForEngine.value = tune != null
        engines.setWaitingTune(tune)
    }

    /** An engine gets the stream now, or none will. Returns whether the user paused the tune meanwhile. */
    private fun endWaiting(): Boolean {
        val paused = waiting?.paused == true
        if (waiting != null) setWaiting(null)
        return paused
    }

    /** The user has paused the channel being opened, or else the one on screen. */
    private fun pausedByUser(): Boolean = waiting?.paused ?: engines.pausedByUser(_liveOnExo.value)

    /** Unmute the stream ExoPlayer already holds (the preview being opened full screen). */
    private fun promoteExo() {
        engines.exoSetMuted(false)
        if (endWaiting()) engines.exoPause()
    }

    /** When this controller last stopped ExoPlayer, for [awaitExoRelease]. */
    private var exoStoppedAtMs: Long? = null

    /** How many times this tune has rewound its saved copy because the feed ran dry. */
    private var starvedRewinds = 0
    // How deep the next starved rewind goes. Ray, reading the S22's 2026-12-05 report: a feed gap of a
    // couple of seconds was costing twenty seconds of delay every time, so the first rewind of a run is
    // shallow and the depth only escalates if the feed stalls again within [REWIND_ESCALATE_WITHIN_MS].
    private var rewindDepthMs = STARVED_REWIND_FIRST_MS
    private var lastStarvedRewindAt = 0L
    // When the picture was last walked back to the live edge, so one stall cannot become a seek storm.
    private var lastRejoinAt = 0L    // --- The reload rung ---------------------------------------------------------------------------
    /** Whether anything is still arriving from the provider, and when its byte count was last seen. */
    private val arrivalGate = ArrivalGate(COPY_RELOAD_FROZEN_MS)
    /** Reloads this tune has spent, and when the last one was fired. */
    private var copyReloads = 0
    private var lastCopyReloadAtMs = 0L

    /** The piece this tune's last accepted starved rewind re-opened. Accepting the same piece twice in
     *  a row is a replay loop, not a recovery: the copy only holds what it holds, so a second rewind
     *  onto the same piece re-plays bytes the playhead has already watched. Measured 2026-11-15 (onn,
     *  NBC 4 NY): one dead piece handed back three times in 48 s, each replay dying at the same 21.3 s
     *  wall, until the user pressed Live. */
    private var lastRewindPiece: Long? = null

    /**
     * The piece the ring ran dry at, and when the app opened the live feed because of it.
     *
     * A rewind can only replay bytes the ring already holds, so after that decision another stall must
     * not send the picture back into the same drained piece. Measured on Ray's S22, 2026-12-10 16:11:
     * 16:11:33 opened the live feed because piece 205 was drained, 16:11:37 opened 205 again and threw
     * 23 s of picture away for nothing. Cleared when the copy grows past that piece or on a new tune.
     */
    private var drainedPiece: Long? = null

    /** A rewind that worked, waiting to see whether the link holds before rejoining the live edge. */
    private var catchUpJob: Job? = null

    /**
     * Which tune is in charge. Bumped by everything that ends one — a new tune, the engine button, leaving
     * full screen, a stop, the app being hidden — and compared after every wait, so a step resuming after
     * its tune was replaced does nothing. Comparing the channel was not enough: the engine button and the
     * app's return keep the channel and replace the tune.
     */
    private var tuneToken = 0

    /** The app is hidden (television only, see [onHidden]): nothing may open an engine until [onVisible]. */
    private var hidden = false

    /** The full-screen channel to tune again when the app is visible again. */
    private var retuneOnVisible: ChannelEntity? = null

    /** This tune has already offered a channel mpv lost after playing to ExoPlayer (see [watchMpv]). */
    private var mpvHandedBack = false

    /** ExoPlayer has shown this tune's channel. */
    private var exoOpened = false

    /** This tune has already offered a channel ExoPlayer lost after playing to mpv (see [advance]). */
    private var exoHandedOn = false

    private var tuneJob: Job? = null
    private var previewJob: Job? = null
    private var exoResolveJob: Job? = null
    private var exoWatchJob: Job? = null
    private var mpvOutcomeJob: Job? = null
    private var mpvHandoffJob: Job? = null
    private var exoHandoffJob: Job? = null
    private var deadlineJob: Job? = null

    // --- Entry points -----------------------------------------------------------------------------

    /**
     * Run [block] as the one tune in flight, cancelling whichever was running. Every playback-changing
     * entry point of an app goes through here — a tune, a catch-up, a retune at the live edge — so the
     * last thing asked for is the thing that happens.
     *
     * The tune being replaced loses its watchers and its "Give up after" alarm here, at once, not when
     * [block] gets to [start]: in between (the playlist lookup, a zap's delay) they could still climb its
     * ladder or give up on the channel the user is leaving. A [block] that then refuses the new channel
     * leaves the old one playing, without a ladder.
     */
    fun launch(block: suspend LiveTuneController.() -> Unit): Job = launchTune { block() }

    /** [launch], with the [tuneToken] it took passed to [block]. */
    private fun launchTune(startPaused: Boolean = false, block: suspend LiveTuneController.(token: Int) -> Unit): Job {
        tuneJob?.cancel()
        cancelLadderJobs()
        val token = ++tuneToken
        val mine = WaitingTune(startPaused)
        setWaiting(mine)
        val job = scope.launch { block(token) }.also { tuneJob = it }
        // Refused, cancelled or failed without an engine started, and no detached step left that would:
        // nothing is waiting any more.
        job.invokeOnCompletion {
            val stillOpening = listOf(exoResolveJob, mpvHandoffJob, exoHandoffJob).any { it?.isActive == true }
            if (waiting === mine && !stillOpening) endWaiting()
        }
        return job
    }

    /** Tune [channel] full-screen, as the one tune in flight. */
    fun tune(channel: ChannelEntity): Job = launch { start(channel, host.sourceOf(channel.sourceId)) }

    /**
     * Retry on the error screen of a live channel: a whole new tune, with its alarm, its watcher and the
     * other engine — an engine's own retry has none of those, so a server that accepts the connection and
     * sends nothing left a spinner for minutes. A saved copy opens again at the instant it had reached.
     *
     * False when this controller drives no channel (a film, a catch-up): the engine's own retry it is.
     */
    fun retry(): Boolean {
        val channel = current ?: return false
        // The failure on screen is the full-screen tune's, not the preview's: ExoPlayer gets its turn again.
        previewedChannelId = null
        engineLog("retry '${channel.name}'")
        launch { begin(channel, host.sourceOf(channel.sourceId), resolved = null, retry = true) }
        return true
    }

    /**
     * Route [channel], arm its ladder and start the first engine. Called from inside [launch].
     *
     * [resolved] is a URL already minted for a Stalker channel by this tune (the phone mints one before
     * offering the channel to a cast receiver): minting ends the portal's previous session, so the first
     * rung reuses it and only later rungs mint again.
     */
    suspend fun start(channel: ChannelEntity, source: SourceEntity?, resolved: String? = null) {
        copyLost = false
        begin(channel, source, resolved, retry = false)
    }

    /** [start]; [retry] says the same channel is opened again after an error (see the function of that name). */
    private suspend fun begin(channel: ChannelEntity, source: SourceEntity?, resolved: String?, retry: Boolean) {
        previewJob?.cancel()
        cancelLadderJobs()
        val token = ++tuneToken
        current = channel
        if (hidden) {
            // A tune asked for behind the launcher (a delayed zap landing): it would play there. The
            // return tunes it.
            retuneOnVisible = channel
            endWaiting()
            engineLog("tune '${channel.name}' while the app is hidden — it opens on return")
            return
        }
        // The block that led here may have stopped everything first, which ended the wait.
        if (waiting == null) setWaiting(WaitingTune())
        recall.onWatched(channel)
        _previewBlocked.value = false
        // What earlier runs learned about the panels decides the route; a tune at launch waits for it.
        LiveStreamQuirks.awaitPersisted()
        val setting = source?.liveEnginePreference
            ?.let { name -> EnginePreference.entries.firstOrNull { it.name == name } }
            ?: host.globalPreference()
        val route = LiveRouting.decide(
            setting = setting,
            pin = host.enginePin(channel),
            drmProtected = channel.drmConfig != null,
            panelRefusesSegments = panelRefusesSegments(channel, source),
            untrustedCertificate = panelCertificateUntrusted(channel, source),
            onlyMpvOpens = LiveRouting.onlyMpvOpens(channel.streamUrl),
        )
        engineLog("tune '${channel.name}' -> ${route.why} [${route.preference.name}]")
        // "Give up after" counts from here: the wait for a saved copy's first data is part of the tune.
        var startedAtMs = host.nowMs()
        if (openTimeshift(channel, source, resolved, retry) == TimeshiftStart.FAILED) {
            startedAtMs = budgetStartAfterFailedCopy(startedAtMs, host.nowMs(), budgetMsFor(source))
        }
        arm(channel, source, route.preference, token, startedAtMs)
        when {
            route.onMpv -> startOnMpv(channel, source, route.why, token, resolved = resolved)
            // The preview already found that ExoPlayer can't open this channel. Promoting it put the
            // preview's error on screen for ~1 s while the ladder moved on to mpv: go there directly.
            // Only when the ladder has somewhere to go — with ExoPlayer the only rung, giving up at once
            // would put the error on mpv's surface; ExoPlayer opens it again instead.
            previewedChannelId == channel.id && engines.exoFailed &&
                (ladder.hasUntried(onMpv = true) || ladder.hasUntried(onMpv = false)) -> {
                engineLog("'${channel.name}' — its ExoPlayer preview had already failed; trying the next engine")
                advance(channel, source, HandOver("the ExoPlayer preview had already failed"), token, aboutFormat = false)
            }
            else -> startOnExo(channel, source, token, resolved)
        }
    }

    /** The channel the preview pane last asked ExoPlayer for (see [expectPromotion]). */
    private var previewedChannelId: Long? = null

    /** The pane's last [preview] and its mute, to open it again directly when its saved copy is lost. */
    private var lastPreview: Pair<ChannelEntity, Boolean>? = null

    /**
     * The user is opening [channel] full screen. When ExoPlayer is already previewing it, say so at once,
     * before the full-screen player is first drawn: it then shows ExoPlayer's surface from the start
     * instead of building mpv's and swapping it out when [start] gets there. Measured on a 4K channel:
     * ~4 s of black on opening, with the engine pill reading "MPV" meanwhile. [start] still decides the
     * engine, and turns this off again if that is mpv.
     */
    fun expectPromotion(channel: ChannelEntity) {
        if (previewedChannelId == channel.id && engines.exoUrl != null && !engines.exoFailed) _liveOnExo.value = true
    }

    /**
     * The HUD's engine button: flip the channel on screen between the two engines and pin the choice.
     *
     * For THIS tune the ladder is armed "only" on the engine the user just named — bouncing them off it
     * seconds later makes the control look broken. The next tune of the channel reads the pin and gets
     * the full ladder back. The app refuses first while a catch-up or a rewind is on screen.
     */
    fun toggleEngine() {
        val channel = current ?: return
        // A protected channel has only one engine that can obtain its key.
        if (channel.drmConfig != null) return
        val goToMpv = _liveOnExo.value
        // On a saved copy the other engine continues at the moment on screen, not at the live edge.
        ts?.let { session ->
            if (behindLive()) timeshiftWatchingWallMs()?.let { tsFromIndex = session.startablePieceAt(it) ?: session.pieceAt(it) }
        }
        engineLog("engine toggle '${channel.name}' -> ${if (goToMpv) "mpv" else "exoplayer"}")
        // [launchTune] cancels an automatic hand-over still inside its release wait, which would otherwise
        // start its engine after this one starts the other: two engines on one channel.
        launchTune { token ->
            host.pin(channel, goToMpv)
            val source = host.sourceOf(channel.sourceId)
            arm(channel, source, EnginePreference.onlyOn(goToMpv), token)
            if (goToMpv) startOnMpv(channel, source, "user chose compatibility mode", token)
            else switchToExo(channel, source, token)
        }
    }

    /**
     * The television's preview pane: play [channel] on ExoPlayer, muted or not, with no ladder.
     *
     * Never while a channel is full screen, on either engine — a late preview would re-mute the
     * full-screen stream, or (on mpv) park its saved copy, open ExoPlayer beside it and take its Stalker
     * reconnect link. On a one-session panel a preview while mpv plays would lock the user's own stream
     * out, so the pane stays silent and [previewBlockedSingleSession] says why.
     */
    fun preview(channel: ChannelEntity, muted: Boolean) {
        if (current != null) return
        lastPreview = channel to muted
        if (_liveOnExo.value) {
            // An [expectPromotion] no tune followed (an external player, a refused channel): the pane is
            // still the pane, and must not stay frozen on the last channel.
            _liveOnExo.value = false
        }
        previewedChannelId = channel.id
        if (host.recordingBlocksPreview(channel)) {
            parkTimeshift()
            stopExo()
            _previewBlocked.value = true
            return
        }
        ts?.let { session ->
            // The pane already shows this channel from its saved copy (Back from full screen): it keeps
            // saving, because the user has not left the channel.
            if (session.channelKey == timeshiftKey(channel) && TimeshiftServer.isLocal(engines.exoUrl) && !engines.exoFailed) {
                previewJob?.cancel()
                engines.exoSetMuted(muted)
                return
            }
            // Browsing to another channel is leaving this one.
            parkTimeshift()
        }
        previewJob?.cancel()
        previewJob = scope.launch {
            LiveStreamQuirks.awaitPersisted()
            val source = host.sourceOf(channel.sourceId)
            if (host.needsResolve(source)) {
                if (exoStalkerCmd == channel.streamUrl && exoHolds(channel)) {
                    engines.exoSetMuted(muted)
                    return@launch
                }
                // Before minting, not after: a new link ends the portal's current session, which may be
                // the stream mpv or a download is playing.
                if (blockedBeforeMint(channel, source)) return@launch
                val url = host.resolve(source!!, channel.streamUrl) ?: return@launch
                if (_liveOnExo.value || current != null) return@launch // went full screen while resolving
                if (blockedBySingleSession(url, channel)) return@launch
                exoStalkerCmd = channel.streamUrl
                setReconnect(channel, source)
                exoPlay(channel, url, muted, request(channel, source))
                return@launch
            }
            val url = exoUrlFor(channel, source)
            if (blockedBySingleSession(url, channel)) return@launch
            if (engines.exoUrl == url && exoHolds(channel)) {
                engines.exoSetMuted(muted) // already previewing it (a re-focus) — just re-apply the mute
                return@launch
            }
            exoStalkerCmd = null
            setReconnect(null, null)
            exoPlay(channel, url, muted, request(channel, source))
        }
    }

    /**
     * Tune [channel] into a Multiview tile's own [engine] — same URL, headers, overrides and Stalker
     * minting as a full-screen tune, so the grid can never drift from it. No ladder: a tile that fails
     * shows its failure. [muted] is asked when the stream starts: the sound can move to another tile
     * while a Stalker link is being minted.
     */
    suspend fun playTile(engine: LivePreviewEngine, channel: ChannelEntity, muted: () -> Boolean) {
        LiveStreamQuirks.awaitPersisted()
        val source = host.sourceOf(channel.sourceId)
        val url = if (host.needsResolve(source)) {
            host.resolve(source!!, channel.streamUrl) ?: run {
                engine.abandon("'${channel.name}': the portal gave no link for it")
                return
            }
        } else {
            exoUrlFor(channel, source)
        }
        // A tile that loses its stream needs a new link as much as a full-screen channel does.
        engine.reconnectUrlProvider = newLinks(channel, source)
        engine.play(url, muted(), request(channel, source))
    }

    /**
     * Stop driving the channel but leave the stream playing — leaving full-screen for the Live screen,
     * where the pane re-takes ExoPlayer as a preview. Watchers and the alarm stand down: a preview has
     * no ladder.
     */
    fun detach() {
        tuneJob?.cancel()
        cancelLadderJobs()
        tuneToken++
        endWaiting()
        current = null
        _liveOnExo.value = false
        exoChannel?.sourceId?.let(::yieldPreview)
    }

    /** Only the pane gives way. A promoted stream waits for the viewer to decide. */
    fun yieldPreview(sourceId: Long) {
        if (current != null || _liveOnExo.value) return
        val pending = lastPreview?.first?.takeIf { it.sourceId == sourceId }?.let(host::recordingBlocksPreview) == true
        if (pending) previewJob?.cancel()
        if (exoChannel?.takeIf { it.sourceId == sourceId }?.let(host::recordingBlocksPreview) == true) {
            parkTimeshift()
            if (pending) stopExo() else stopExoEngine()
        }
        if (pending) _previewBlocked.value = true
    }

    /** Stop ExoPlayer (the preview, or a detached stream) without touching mpv. */
    fun stopExo() {
        previewJob?.cancel()
        exoResolveJob?.cancel()
        exoWatchJob?.cancel()
        exoStalkerCmd = null
        setReconnect(null, null)
        stopExoEngine()
    }

    /** Cancel the tune in flight, from outside [launch]. */
    fun cancelTune() {
        tuneJob?.cancel()
    }

    /**
     * Give playback to mpv for something that is not the live stream — a catch-up programme, a rewind
     * into the archive, a film. ExoPlayer lets go of its connection and decoder first, or the live
     * stream plays on underneath with a second sound. The whole ladder goes too: an alarm left armed
     * would stop a replay that plays perfectly well.
     *
     * Does not cancel the tune in flight, because a catch-up calls this from inside its own [launch] —
     * which is what cancels a live tune still resolving, so it cannot start over the archive. A caller
     * outside [launch] uses [cancelTune] first.
     */
    fun releaseForArchive() {
        parkTimeshift()
        cancelLadderJobs()
        tuneToken++
        // Inside its own [launch] a catch-up is about to give the player its archive, which takes a Pause
        // pressed while the address was fetched from the waiting tune; the end of that job ends the wait.
        if (tuneJob?.isActive != true) endWaiting()
        current = null
        _liveOnExo.value = false
        stopExo()
    }

    /** Stop before a remote player opens the same account. Both release waits are bounded. */
    suspend fun stopForHandoff() {
        cancelTune()
        releaseForArchive()
        host.timeshift?.watching(null)
        engines.mpvStopAndAwaitRelease()
        awaitExoRelease()
    }

    /** Stop everything: both engines, every watcher. */
    fun stop() {
        engines.starvedStallHook = null
        engines.edgeUrlProvider = null
        catchUpJob?.cancel()
        viewerOffsetMs = null
        cancelTune()
        releaseForArchive()
        engines.mpvStop()
        host.timeshift?.watching(null)
    }

    /**
     * Television: the app is hidden (Home, the screensaver, the set switched off) and [PlaybackEngines] is
     * freeing every engine. The tune in flight and every ladder job stand down — left running, a watcher
     * that saw its engine stop would climb to the next rung and start it behind the launcher. A full-screen
     * channel stays [current] and its saved copy is parked, so [onVisible] opens it again (and offers
     * Resume). Returns whether there is such a channel: its engine then needs no restore of its own.
     */
    fun onHidden(): Boolean {
        if (!hidden) {
            hidden = true
            tuneJob?.cancel()
            previewJob?.cancel()
            cancelLadderJobs()
            tuneToken++
            endWaiting()
            retuneOnVisible = current
            current?.let { channel ->
                parkTimeshift()
                engineLog("app hidden — '${channel.name}' stopped, it opens again on return")
            }
        }
        return retuneOnVisible != null
    }

    /**
     * Television: visible again, after the relock check — a channel it sealed was stopped, which cleared
     * [current], so it does not come back. Tunes the full-screen channel [onHidden] left, at its live edge
     * or its saved copy.
     */
    fun onVisible() {
        if (!hidden) return
        hidden = false
        val channel = retuneOnVisible ?: return
        retuneOnVisible = null
        if (current?.id != channel.id) return
        host.onBackToLiveEdge()
        tune(channel)
    }

    /** Television: forget what [onVisible] would bring back — see [PlaybackEngines.discardBackgroundRestore].
     *  That caller sends no [onVisible] (the app never left the screen), so the hidden state ends here too. */
    fun discardBackgroundRestore() {
        hidden = false
        retuneOnVisible = null
    }

    // --- Behind live ---------------------------------------------------------------------------

    /**
     * How far the full-screen channel is behind live, in whole seconds (as ms), or null while it plays at
     * its normal delay or nobody can tell. Asked once a second and only while collected, so a player
     * collects it with its controls on screen and pays nothing otherwise. A channel playing from its saved copy
     * has the rewind counter for this ([localRewind]) and says nothing here.
     */
    val behindLiveMs: Flow<Long?> = flow {
        while (true) {
            emit(behindLiveNow())
            delay(BEHIND_LIVE_POLL_MS)
        }
    }.distinctUntilChanged()

    private fun behindLiveNow(): Long? {
        if (current == null || hidden || waiting != null || ts != null) return null
        return engines.behindLiveMs(_liveOnExo.value)?.let { it / 1000 * 1000 }
    }

    /** "Go to live" for the full-screen channel: its saved copy or its engine jumps to the live edge. The
     *  tune, its ladder and its watchers stay as they are. */
    fun goToLive() {
        val channel = current ?: return
        if (hidden || waiting != null) return
        engineLog("go to live '${channel.name}'")
        if (ts != null) seekTimeshift(null) else engines.goToLiveEdge(_liveOnExo.value)
    }

    // --- Local timeshift ---------------------------------------------------------------------

    /**
     * Show the saved copy from wall-clock instant [wallMs], or from the live edge when null. The engine
     * on screen re-opens the copy at the piece holding that instant — the same "open the stream at a
     * point" a catch-up rewind does. No-op while the channel is not playing from a copy.
     *
     * This is the viewer's door: whatever offset it lands on is remembered as the place they want to
     * watch, so a later stall's catch-up comes back *here* rather than to the live edge.
     */
    fun seekTimeshift(wallMs: Long?) {
        viewerOffsetMs = wallMs?.let { target ->
            ts?.playableEdgeWallMs()?.let { edge -> (edge - target).coerceAtLeast(0L) }
        }
        seekTimeshiftInternal(wallMs)
    }

    /** The same seek, without touching the viewer's remembered offset — the catch-up's own moves. */
    private fun seekTimeshiftInternal(wallMs: Long?) {
        val session = ts ?: return
        val request = tsRequest ?: return
        val channel = current ?: return
        tsFromIndex = if (wallMs == null) null else (
            session.startablePieceAt(wallMs)
                ?: session.pieceAt(wallMs, watchingWallMs = timeshiftWatchingWallMs())
            ) ?: return
        publishTimeshift(resumeAtWallMs = null)
        // ExoPlayer gets the playlist, mpv the byte stream: see localUrl.
        val url = localUrl(playlist = _liveOnExo.value) ?: return
        if (_liveOnExo.value) exoPlay(channel, url, muted = false, request) else engines.mpvPlay(url, request)
    }

    /**
     * The channel's saved copy as a rewind source for [tv.own.owntv.core.live.LiveTimeshift]: the
     * apps' existing rewind bar, counter, "Go back to…" list and "Go to live" work on it unchanged.
     */
    val localRewind: tv.own.owntv.core.live.LiveTimeshift.Local = object : tv.own.owntv.core.live.LiveTimeshift.Local {
        override fun windowSec(ch: ChannelEntity): Int? =
            ts?.takeIf { it.channelKey == timeshiftKey(ch) && current?.id == ch.id }?.let { tsWindowSec }
        override fun depthSec(): Int {
            val session = ts ?: return 0
            val oldest = session.oldestWallMs() ?: return 0
            val edge = session.playableEdgeWallMs() ?: return 0
            return ((edge - oldest) / 1000).toInt().coerceAtLeast(0)
        }
        override fun watchingWallMs(): Long? = if (current == null) null else meterWatchingWallMs()
        override fun liveEdgeWallMs(): Long? = ts?.playableEdgeWallMs()
        override fun seek(wallMs: Long?) = seekTimeshift(wallMs)
        override fun onHole(report: (lostMs: Long) -> Unit) {
            copyHoleListener = report
        }
    }

    /** The "Resume from buffer / Go live" question has been answered (or ignored). */
    fun dismissResumeOffer() = publishTimeshift(resumeAtWallMs = null)

    /** The wall-clock spans the saved copy has no picture for (the connection dropped); empty without a copy. */
    fun localGaps(): List<LongRange> = ts?.gaps().orEmpty()

    /** What is on screen on the wall clock, while playing from a copy. */
    fun timeshiftWatchingWallMs(): Long? {
        val session = ts ?: return null
        val onExo = _liveOnExo.value
        val pos = engines.positionMs(onExo)
        return watchingWallFor(session, onExo, pos) ?: session.readingFromWallMs?.plus(pos)
    }

    /**
     * The wall-clock instant of the picture at [pos], mapped through the document that engine is reading.
     *
     * The two engines are not reading the same shape and must not share a mapping. mpv takes one
     * continuous byte stream from the piece it opened, so its position really is an offset from that
     * piece and the open's own anchor answers it. ExoPlayer takes a media playlist, and the first
     * segment of that list is dropped as the ring trims — so the same position is later handed back
     * against a start that has moved, and "anchor + position" stands still while the picture plays.
     * That is the whole of the 2026-12-19 phone drift and the metered silences of 2026-12-20; see
     * [TimeshiftSession.wallAt]. A null from it (nothing listed) falls back to the old arithmetic.
     */
    private fun watchingWallFor(session: TimeshiftSession, onExo: Boolean, pos: Long): Long? {
        // mpv reads a continuous byte stream from the piece it opened, so its position is an offset from
        // that open's anchor. ExoPlayer normally reads a playlist, whose first segment moves as the ring
        // trims, so its position goes through the window (wallAt). After a rebuild at the live edge it
        // reads the byte stream too (edgeUrlProvider) — and the playlist anchor is then a piece from
        // before the rebuild: mapping through it put the picture at that old piece. Measured on the S22
        // 2026-12-20, "behind live" read 53 s -> 82 s -> 114.7 s over a picture sitting at the edge.
        if (!onExo || isStreamOpen(engines.exoUrl)) return session.readingFromWallMs?.plus(pos)
        return session.wallAt(tsFromIndex, pos)
    }

    /** The copy's byte stream, not its HLS playlist: the open a rebuild at the live edge makes. */
    private fun isStreamOpen(url: String?): Boolean =
        url != null && TimeshiftServer.isLocal(url) && !url.endsWith(".m3u8")

    /** The timeline the meter is judging, where its position last stood, and when. */
    private var meterBaseWall = 0L
    private var meterMarkPosMs = -1L
    private var meterMarkAtMs = 0L
    private var meterSilenced = false

    /**
     * What is on screen, for the HUD's behind-live figure — or null when the player's position cannot
     * be believed.
     *
     * The copy's clock is its start instant plus the player's position, so a position that stops
     * advancing while the picture keeps playing becomes a "behind live" number that grows one second
     * per second. On 2026-12-19 at 9:49 PM the S22's pill walked from −0:10 to −6:33 over a picture
     * that was live the whole time (19 clean minutes, 0 stalls, 0.0s frozen) — worse than no figure at
     * all, because it draws the rewind chrome and tells the viewer they are watching the past.
     *
     * Judged on **net** progress, never on movement: the broken position in that report lurched
     * backwards and forwards inside one piece, so any "it moved" test passes straight through it. A
     * paused picture legitimately holds its position, so a stopped engine is not judged at all. Every
     * other caller keeps [timeshiftWatchingWallMs], whose null would cost a parked resume point.
     */
    fun meterWatchingWallMs(): Long? {
        val session = ts ?: return null
        val base = session.readingFromWallMs ?: return null
        val onExo = _liveOnExo.value
        val pos = engines.positionMs(onExo)
        // The figure is the picture's own wall time, mapped through the window the player is reading
        // right now — not this open's anchor plus a position that re-bases under it.
        val watching = watchingWallFor(session, onExo, pos) ?: base + pos
        val now = System.currentTimeMillis()
        if (base != meterBaseWall) {
            // A new open is a new timeline: judge it from where it starts.
            meterBaseWall = base
            meterMarkPosMs = pos
            meterMarkAtMs = now
            meterSilenced = false
        }
        if (!engines.isPlaying(onExo)) {
            // Paused: the position is meant to stand still, and the clock is meant to grow.
            meterMarkPosMs = pos
            meterMarkAtMs = now
            if (meterSilenced) {
                meterSilenced = false
                LiveDiagnosticsLog.event("meter: paused — the clock is allowed to grow")
            }
            return watching
        }
        if (pos >= meterMarkPosMs + METER_PROGRESS_MS) {
            meterMarkPosMs = pos
            meterMarkAtMs = now
            if (meterSilenced) {
                meterSilenced = false
                LiveDiagnosticsLog.event("meter: the player's position is moving again — following it")
            }
            return watching
        }
        if (now - meterMarkAtMs >= METER_STALL_MS) {
            if (!meterSilenced) {
                meterSilenced = true
                LiveDiagnosticsLog.event(
                    "meter: the picture is playing but the player's position has held near ${pos}ms " +
                        "for ${(now - meterMarkAtMs) / 1000}s — not publishing a behind-live figure",
                )
            }
            // Re-anchor, so an honest position that resumes is trusted six seconds later and no later.
            meterMarkPosMs = pos
            meterMarkAtMs = now
            return null
        }
        return watching
    }

    /**
     * Start (or wake, or keep) [channel]'s saved copy when local timeshift applies: Settings on, a live
     * channel with no provider archive (catch-up channels rewind into that instead), not protected. The
     * buffer is the only connection to the provider from here on, so nothing of ours may still hold the
     * channel when it connects. When the copy does not apply, or was tried and could not start, the
     * channel plays the ordinary way.
     */
    private suspend fun openTimeshift(
        channel: ChannelEntity,
        source: SourceEntity?,
        resolved: String?,
        retry: Boolean,
    ): TimeshiftStart {
        // Where a rewound copy was when it failed. Read first: the engines are stopped further down.
        val retryAt = if (retry && behindLive()) timeshiftWatchingWallMs() else null
        val manager = host.timeshift ?: return TimeshiftStart.NONE
        val key = timeshiftKey(channel)
        if (copyLost) {
            copyLost = false
            manager.watching(key)
            clearTimeshift()
            return TimeshiftStart.NONE
        }
        // The channel being left, parked by the manager with what was on screen — see [TimeshiftManager.open].
        val leaving = ts?.takeIf { it.channelKey != key }
        val leavingWallMs = leaving?.let { timeshiftWatchingWallMs() }
        val window = if (channel.catchup || channel.drmConfig != null) null else host.timeshiftWindowMinutes()
        if (window == null) {
            if (leaving != null) parkTimeshift()
            manager.watching(key)
            clearTimeshift()
            return TimeshiftStart.NONE
        }
        if (engines.exoUrl != null && !TimeshiftServer.isLocal(engines.exoUrl)) stopExoEngine()
        if (engines.mpvHasStream) engines.mpvStopAndAwaitRelease()
        val stalker = host.needsResolve(source)
        var minted = resolved
        val headers = StreamHeaders.decode(SourceOverrides.headersWithReferer(channel.httpHeaders, source))
        // "Prefer HLS", unless this channel was caught having no working `.m3u8` — what playing it directly
        // asks for. Decided once: a copy cannot change container at a reconnect.
        val address = if (LiveStreamQuirks.lacksHlsVariant(channel.streamUrl)) channel.streamUrl else channel.playStreamUrl(source)
        val target = TimeshiftDownloader.Target(
            url = {
                val first = minted
                when {
                    !stalker -> address
                    // The tune's own link first; every reconnect mints a fresh one (a link is single-use).
                    first != null -> first.also { minted = null }
                    else -> host.resolve(source!!, channel.streamUrl)
                }
            },
            userAgent = StreamHeaders.userAgentOf(headers)
                ?: source?.userAgent?.takeIf { it.isNotBlank() }
                ?: StalkerClient.DEFAULT_MAG_USER_AGENT.takeIf { stalker }
                ?: HttpClient.FALLBACK_USER_AGENT.takeIf { LiveStreamQuirks.blocksDefaultUserAgent(channel.streamUrl) }
                ?: HttpClient.DEFAULT_USER_AGENT,
            headers = headers,
            maxVideoHeight = host.maxVideoHeight(),
            sourceId = channel.sourceId,
        )
        var opened: TimeshiftManager.Opened? = null
        var attempt = 1
        while (opened == null && attempt <= TIMESHIFT_OPEN_ATTEMPTS) {
            opened = manager.open(
                key,
                target,
                window,
                TIMESHIFT_FIRST_PIECE_MS,
                if (attempt == 1) leavingWallMs else null,
            )
            if (opened == null && attempt < TIMESHIFT_OPEN_ATTEMPTS) {
                // A copy that never starts is the difference between a tower drop costing 3 s and costing
                // a minute: with no copy there is nothing to rewind, so the same outage has to be ridden
                // out on the live feed. Measured 2026-12-02 — the provider reset the first connection at
                // 16:16, the channel played direct for six minutes, and the next outage was 52 s of black;
                // that morning the same shape, with a copy, cost 3.1 s. The retry only ever runs after a
                // failure, so a healthy tune pays nothing.
                engineLog(
                    "timeshift: '${channel.name}' first connection failed (${manager.lastRefusal ?: "unknown"}) — retrying",
                )
                delay(TIMESHIFT_OPEN_RETRY_MS)
            }
            attempt++
        }
        if (opened == null) {
            // The reason matters to more than logcat: it is the whole answer to "no rewind on this
            // channel", and a television has no log reader. The app mirrors it into its error log.
            val why = manager.lastRefusal ?: "unknown"
            engineLog("timeshift: '${channel.name}' cannot be saved ($why) — playing it directly")
            host.timeshiftRefused(channel.name, why)
            clearTimeshift()
            return TimeshiftStart.FAILED
        }
        ts = opened.session
        // A reader that walks over a hole in this copy leaps forward by it; that is invisible on screen
        // and used to be invisible in the log too. Say it, once per crossing, and let the rewind UI
        // re-state its offset in the same breath instead of waiting for its next tick.
        opened.session.onGapCrossed = { lostMs ->
            reportCopyHole(opened.session, lostMs)
            copyHoleListener?.invoke(lostMs)
        }
        val resumeAt = opened.resumeAtWallMs
        val mode = if (resumeAt == null) SettingsRepository.ResumeMode.ASK else host.timeshiftResumeMode()
        // AUTO opens the copy where the user was; NEVER plays it from the live edge. Neither asks.
        val resumingAt = resumeAt.takeIf { mode == SettingsRepository.ResumeMode.AUTO }
        // Prefer the newest whole piece at or before the saved spot; if every piece back from there is torn the
        // session has nothing playable, and naming the piece the user was on keeps the old behaviour.
        tsFromIndex = resumingAt?.let { opened.session.startableAtOrBefore(it) ?: opened.session.pieceAt(it) }
        // Resuming into the copy is a place the viewer chose, exactly like a rewind: remember it, so a
        // stall's catch-up comes back to it instead of to the edge.
        viewerOffsetMs = resumingAt?.let { at ->
            opened.session.playableEdgeWallMs()?.let { edge -> (edge - at).coerceAtLeast(0L) }
        }
        tsWindowSec = window * 60
        // The copy is plain TS or fragmented MP4 on loopback: no container hint, no fallback address,
        // no licence, and the provider's headers stay with the downloader. A zoom or volume chosen on it
        // is the channel's, so it is kept under the channel's own address when the channel has no key.
        val direct = request(channel, source)
        tsRequest = direct.copy(
            meta = direct.meta.copy(contentKey = direct.meta.contentKey ?: channel.playStreamUrl(source)),
            httpHeaders = null, drmConfig = null, manifestType = null, directSource = null,
        )
        publishTimeshift(resumeAtWallMs = resumeAt.takeIf { mode == SettingsRepository.ResumeMode.ASK && !retry })
        engineLog("timeshift: '${channel.name}' plays from its saved copy")
        return TimeshiftStart.COPY
    }

    private enum class TimeshiftStart {
        /** No copy for this channel: timeshift off, a catch-up channel, a protected one. */
        NONE,
        /** It plays from its saved copy. */
        COPY,
        /** A copy was tried and received nothing in time; the channel plays directly. */
        FAILED,
    }

    /** The user left the channel: stop saving it, but keep it for a return. */
    private fun parkTimeshift() {
        val session = ts ?: return
        host.timeshift?.park(session, timeshiftWatchingWallMs())
        clearTimeshift()
    }

    private fun clearTimeshift() {
        ts?.onGapCrossed = null
        ts = null
        tsRequest = null
        viewerOffsetMs = null
        _localTimeshift.value = null
    }

    /**
     * The copy on screen has just walked over a hole: the feed dropped, and the bytes on the far side are
     * live, so the picture has skipped forward by the hole. Nothing else exists to play, so the skip is
     * right — but it is not something the viewer or the next report should have to infer.
     *
     * The offset is measured here rather than assumed: it is what the rewind follower will show within a
     * second anyway, and quoting the hole's own length keeps the two numbers honest (they are not equal —
     * the reconnected stream also carries whatever lag the provider's edge had).
     */
    private fun reportCopyHole(session: TimeshiftSession, lostMs: Long) {
        if (ts !== session) return
        val watching = timeshiftWatchingWallMs()
        val edge = session.playableEdgeWallMs()
        val behind = if (watching == null || edge == null) null else ((edge - watching) / 1000).coerceAtLeast(0)
        val where = when {
            behind == null -> "the picture moved forward with it"
            behind <= COPY_HOLE_LIVE_SLACK_SEC -> "the picture is back at the live edge"
            else -> "the picture is ${behind}s behind live"
        }
        engineLog("timeshift: the saved copy lost ${(lostMs / 1000).coerceAtLeast(1)}s at a hole — $where")
    }

    private fun publishTimeshift(resumeAtWallMs: Long?) {
        val session = ts ?: return
        _localTimeshift.value = LocalTimeshift(session = session, resumeAtWallMs = resumeAtWallMs)
    }

    /** The copy on screen is further behind its live edge than a player keeps buffered (a pause). */
    private fun behindLive(): Boolean {
        val watching = timeshiftWatchingWallMs() ?: return false
        val edge = ts?.playableEdgeWallMs() ?: return false
        return edge - watching > LIVE_SLACK_MS
    }

    /**
     * Where a player opens the saved copy.
     *
     * [playlist] asks for the HLS document instead of the byte stream. ExoPlayer gets the playlist because it
     * cannot seek reliably in a file that keeps growing (androidx/media #320: duration fixed at first read,
     * seeks clamped to it), and because a playlist can only name segments the downloader has already closed —
     * so it can never begin inside a half-written piece. mpv keeps the byte stream: it seeks fine, and it is
     * the fallback that must not depend on the thing being tested.
     */
    private fun localUrl(playlist: Boolean = false): String? = ts?.takeIf { !it.isClosed }?.let {
        // ExoPlayer is always given the playlist — a cold copy included: the server holds that request
        // for the second or two the first piece needs to close, so the tune has one open rather than a
        // byte stream shown for a moment and then replaced by the playlist. mpv keeps the byte stream
        // (its own path seeks fine and needs no playlist).
        if (playlist) TimeshiftServer.playlistUrlFor(it, tsFromIndex) else TimeshiftServer.urlFor(it, tsFromIndex)
    }

    /**
     * Rewind the saved copy when the stall is the feed running dry, and say whether it did.
     *
     * Both engines read this copy through the same loopback ring, so an engine swap cannot produce a
     * byte the ring does not have; re-opening the copy a little further back does. [MAX_STARVED_REWINDS]
     * caps how long one outage can be papered over (≈2 minutes at the default step), after which the
     * ladder behaves exactly as before.
     */
    private fun rewindStarvedCopy(
        channel: ChannelEntity,
        source: SourceEntity?,
        reason: String,
        token: Int,
    ): Boolean {
        // A decoder that cannot keep up is not a dry feed. Rewinding re-reads the same heavy piece and
        // fails identically ~20 s later, which the viewer sees as the picture jumping backwards over and
        // over instead of one honest failure — let the ladder move the stream to the other engine.
        if (isDecoderSaturation(reason)) {
            engineLog(
                "'${channel.name}' — the engine gave up on the decode itself ($reason), not on the feed; " +
                    "not rewinding the saved copy",
            )
            return false
        }
        val session = ts?.takeIf { !it.isClosed }
        val local = TimeshiftServer.isLocal(engines.exoUrl)
        // Prefer the sample taken when it stalled: by now the engine's own reconnect may have re-primed
        // the buffer, which makes the live number say nothing about why it stopped.
        val ahead = engines.exoBufferedAheadAtStallMs.takeIf { it >= 0L } ?: engines.exoBufferedAheadMs
        // Where the playhead sits in the ring, or — when the engine has already dropped its reader — the
        // copy's own playable edge, which is where a starved playhead was sitting anyway.
        val watching = timeshiftWatchingWallMs() ?: session?.playableEdgeWallMs()
        val piece = watching?.let { at -> session?.pieceAt(at - rewindDepthMs) }
        // Re-opening the piece already on screen is not automatically a no-op: it restarts at that
        // piece's start, which is a real rewind once the playhead has moved on from there. Measured at a
        // cell hand-off — the first rewind lands on the copy's oldest piece, the feed stays dead, and
        // 20 s later "20 s back" is that same piece — so the guard declined the only move left to make.
        val pieceStart = piece?.let { session?.wallStartOf(it) }
        val pieceGainMs = if (watching != null && pieceStart != null) watching - pieceStart else 0L
        val edge = session?.playableEdgeWallMs()
        val behind = if (watching != null && edge != null) edge - watching else -1L
        // A ring that has not grown past the piece it ran dry at cannot give the picture anything: a
        // rewind there re-reads the same dead bytes. Only a copy that has filled in since the last
        // drain is worth going back into.
        val drained = drainedPiece
        val copyEnd = session?.livePieceIndex()
        val stillDrained = drained != null && piece != null && copyEnd != null &&
            piece <= drained && copyEnd <= drained + 1L
        val declined = when {
            session == null -> "the copy is closed"
            !local -> "not playing the copy"
            ahead < 0L -> "the engine reports no media"
            ahead > STARVED_AHEAD_MS -> "still ${ahead}ms ahead"
            starvedRewinds >= MAX_STARVED_REWINDS -> "already rewound $starvedRewinds times"
            watching == null -> "no playhead position"
            piece == null -> "nothing saved ${rewindDepthMs / 1000}s back"
            stillDrained -> "the copy is still drained at piece $drained"
            piece == tsFromIndex && pieceGainMs < STARVED_REWIND_MIN_GAIN_MS -> "already at that piece"
            piece == lastRewindPiece -> REWIND_REPLAY_DECLINE
            else -> null
        }
        if (declined == REWIND_REPLAY_DECLINE && session != null) {
            // The give-up ladder wants the piece the last rewind already re-opened, and a rewind can
            // only replay the ring that is already there — there are no new bytes behind the playhead.
            // Jump to the live edge instead: the same address the HUD's Live button opens
            // (a null from-index — /live.ts for mpv, /live.m3u8 for ExoPlayer), which startOnExo
            // opens once tsFromIndex is null.
            engineLog(
                "'${channel.name}' — the saved copy is drained at piece $piece (${behind}ms behind live): " +
                    "the last rewind already replayed it; opening the live feed",
            )
            // The piece stays recorded: it is still the piece this copy dried up at, and until the copy
            // grows past it a rewind there is the same dead replay the line above just refused.
            drainedPiece = piece
            tsFromIndex = null
            scope.launch { startOnExo(channel, source, token) }
            return true
        }
        if (declined != null) {
            // Only near the starved signature: this is the line that says why a stall was not rewound.
            if (local && ahead in 0..STARVED_LOG_MS) {
                engineLog("'${channel.name}' is starved ($ahead ms ahead, ${behind}ms behind live) but not rewinding: $declined")
            }
            return false
        }
        // Never aim a rewind at a piece that was cut off mid-write: its tail is half a packet and the
        // parser rejects the whole piece (measured 2026-12-14 4:32:20 on the S22, a rejoin onto one
        // answered CONTAINER_MALFORMED and cost the channel its last rung). Walk forward to the first
        // piece that can start; if nothing saved can, decline and let the ladder handle it.
        val start = session?.startableFrom(piece ?: return false) ?: return false
        starvedRewinds++
        lastRewindPiece = piece
        tsFromIndex = start
        val nowMs = System.currentTimeMillis()
        val depth = rewindDepthMs
        if (nowMs - lastStarvedRewindAt > REWIND_ESCALATE_WITHIN_MS) {
            // A fresh stall after a quiet stretch: start shallow again.
            rewindDepthMs = STARVED_REWIND_FIRST_MS
        } else {
            // The feed died again before the shallow rewind paid off — buy more cover next time.
            rewindDepthMs = (rewindDepthMs * 2).coerceAtMost(STARVED_REWIND_MS)
        }
        lastStarvedRewindAt = nowMs
        engineLog(
            "'${channel.name}' has ${ahead}ms ahead of the playhead and is ${behind}ms behind live — the feed " +
                "stopped, not the engine; " +
                "rewinding its saved copy ${depth / 1000}s ($reason)",
        )
        // Detached: re-opening the copy re-arms the watchers, and the watcher that called this would
        // cancel itself at its first suspension point.
        scope.launch { startOnExo(channel, source, token) }
        scheduleCatchUp(channel, token)
        return true
    }

    /**
     * Has nothing arrived from the provider for [COPY_RELOAD_FROZEN_MS]?
     *
     * Measured on the copy's own byte counter, not on its edge: while a piece is still being written its
     * edge is measured against the wall clock and therefore keeps moving even when not one byte has come
     * in — the first version of this check watched the edge and could never fire. A frozen counter is the
     * same signal the report prints as `copy: 0% of realtime`, and it is what separates "the feed is
     * dead" from "the feed is slow".
     */
    private fun copyArrivalFrozen(session: TimeshiftSession, nowMs: Long): Boolean =
        arrivalGate.frozen(session.totalBytesPulled, nowMs)

    /**
     * The ladder is spent and the copy has nothing left: reload the channel from the provider.
     *
     * The last rung, and the only one that can produce a byte the copy does not have. A rewind replays the
     * ring, a hand-over reads the same loopback address, and ExoPlayer's own reconnects re-open the same
     * dead ring — measured 2026-12-14 4:32:35 on the S22, where every rung was asked for a byte that did
     * not exist and the picture stayed frozen for two and a half minutes with the copy at 0%.
     *
     * Costs one black screen, the same one CR4 already pays. Bounded three ways: nothing may have arrived
     * for [COPY_RELOAD_FROZEN_MS], a reload costs a two-minute gap, and a tune may reload [MAX_COPY_RELOADS]
     * times — so a panel that answers a fresh connection with the same dead stream cannot make this a loop.
     *
     * With several sources this is the same rung walking a list; a single-source panel is a list of one.
     */
    private fun reloadDrainedCopy(channel: ChannelEntity, why: String): Boolean {
        val session = ts?.takeIf { !it.isClosed } ?: return false
        val nowMs = System.currentTimeMillis()
        if (!copyArrivalFrozen(session, nowMs)) return false
        if (copyReloads >= MAX_COPY_RELOADS) return false
        if (lastCopyReloadAtMs != 0L && nowMs - lastCopyReloadAtMs < COPY_RELOAD_MIN_GAP_MS) return false
        copyReloads++
        lastCopyReloadAtMs = nowMs
        engineLog(
            "'${channel.name}' — nothing left to read in the saved copy and nothing arrived for " +
                "${COPY_RELOAD_FROZEN_MS / 1000}s ($why): reloading the channel from the provider",
        )
        // Drop the ring first: resuming on it would start on the same dead piece. Detached, because the
        // watcher that called this cancels itself at its first suspension point.
        clearTimeshift()
        scope.launch { tune(channel) }
        return true
    }

    /**
     * The saved copy has nothing older left to replay from where the picture is sitting.
     *
     * Both engines read this ring through the same loopback address, so a hand-off here cannot produce a
     * byte the ring does not have; it only costs the black screen of the swap. Measured at a cell
     * hand-off: ExoPlayer was refused a rewind ("already at that piece"), the ladder handed over 15 s
     * later, and mpv opened the very same piece — it looked like a rescue only because the feed returned
     * at that moment.
     */
    private fun copyHasNothingOlder(): Boolean {
        val session = ts?.takeIf { !it.isClosed } ?: return false
        if (!TimeshiftServer.isLocal(engines.exoUrl)) return false
        // Only the starved signature: a stall with picture still buffered ahead is the ladder's business.
        val ahead = engines.exoBufferedAheadAtStallMs.takeIf { it >= 0L } ?: engines.exoBufferedAheadMs
        if (ahead > STARVED_AHEAD_MS) return false
        val watching = timeshiftWatchingWallMs() ?: session.playableEdgeWallMs() ?: return false
        val piece = session.pieceAt(watching - rewindDepthMs) ?: return false
        if (piece != tsFromIndex) return false
        val start = session.wallStartOf(piece) ?: return false
        return watching - start < STARVED_REWIND_MIN_GAIN_MS
    }

    /**
     * Arm the walk back to the live edge when a picture opens far enough behind the copy's edge that a
     * rejoin would actually gain picture.
     *
     * Both engines need this and neither has a follower of its own: ExoPlayer opens whatever piece it is
     * handed and mpv plays a fixed piece at 1x, so a re-open that lands behind stays behind for the rest
     * of the session (measured 2026-12-14: 48 s back for 42 minutes on the Pixel). A normal open parks a
     * few seconds behind the edge, and walking that back is a jump cut for nothing — hence the gate.
     */
    private fun armCatchUpIfBehind(channel: ChannelEntity, token: Int) {
        val behind = ts?.takeIf { !it.isClosed }?.playableEdgeWallMs()
            ?.let { edge -> timeshiftWatchingWallMs()?.let { edge - it } } ?: return
        if (behind > CATCH_UP_BEHIND_MS + CATCH_UP_MIN_REJOIN_GAIN_MS) scheduleCatchUp(channel, token)
    }

    /**
     * Walk a rewound picture back toward the live edge once the link has proved it holds.
     *
     * A rewind always lands [STARVED_REWIND_MS] back and playback there runs at 1x, so one hand-off
     * leaves the channel permanently behind the broadcast — measured on a commute, `behind live` read
     * 2.5 s, then 4.1 s, then 29.4 s for the rest of the drive, because nothing ever seeks forward.
     * Wait [CATCH_UP_AFTER_MS] of steady playback first: a link that is still flapping must not be
     * thrown back to the edge, where there is no read-ahead at all. Then re-open [CATCH_UP_KEEP_MS]
     * behind the edge, which wipes out the accumulated delay and still leaves a cushion.
     *
     * One attempt per starved rewind, so a bad stretch cannot become a seek loop.
     */
    private fun scheduleCatchUp(channel: ChannelEntity, token: Int) {
        catchUpJob?.cancel()
        // Which engine this pass is walking back to the edge. A hand-off mid-job makes the numbers
        // meaningless (the new engine opens a different URL), so the job steps aside and the hand-off
        // arms its own pass.
        val onExo = _liveOnExo.value
        // Sample the copy's own edge from the moment the job is armed: the first pass then measures
        // how fast that edge moved, not merely where it sits (see the gate below).
        var lastEdge = ts?.takeIf { !it.isClosed }?.playableEdgeWallMs()
        var lastAt = System.currentTimeMillis()
        catchUpJob = scope.launch {
            // One shot was not enough: measured 2026-12-02 on a drive, the rewind fired at 21:20:39 and the
            // playhead then sat 51–55 s behind live for eleven minutes. The single check 30 s later found
            // the buffer still filling (a re-open starts it empty), returned, and nothing ever tried again.
            // Now it retries — but only while the channel is still the one that was rewound.
            var seeks = 0
            // How many passes ended in HOLD, and the last gap measured: the closing line is only true
            // when the picture really did stay behind.
            var holdPasses = 0
            var lastBehind = 0L
            repeat(CATCH_UP_ATTEMPTS) { attempt ->
                delay(if (attempt == 0) CATCH_UP_AFTER_MS else CATCH_UP_RETRY_MS)
                if (!isCurrent(token) || _liveOnExo.value != onExo) return@launch
                val session = ts?.takeIf { !it.isClosed } ?: return@launch
                val watching = timeshiftWatchingWallMs()
                val edge = session.playableEdgeWallMs()
                if (watching == null || edge == null) return@repeat
                val now = System.currentTimeMillis()
                val behind = edge - watching
                val rate = catchUpEdgeRate(lastEdge, edge, lastAt, now).also {
                    lastEdge = edge
                    lastAt = now
                }
                // mpv keeps no readable read-ahead here, so the thin gate is only meaningful on
                // ExoPlayer; on mpv the timing gates above are what keep a rejoin from being a stall.
                val ahead = if (onExo) engines.exoBufferedAheadMs else Long.MAX_VALUE
                lastBehind = behind
                // Where this picture wants to end up: the viewer's own offset when they chose one,
                // otherwise the cushion that keeps a fresh edge from stalling again.
                val aim = catchUpAimMs(viewerOffsetMs)
                when (catchUpStep(behind, rate, ahead, seeks, aim)) {
                    // Not an exit any more. Measured 2026-12-04 5:54 PM: the rejoin landed 8 s behind an
                    // edge that then sprinted (300% of realtime), and because this pass read the aim as
                    // success and returned, nothing was left watching while the picture drifted to 80 s
                    // back for three minutes. Stay armed for the rest of the budget — the SEEK branch
                    // re-aims the moment the gap reopens.
                    CatchUpStep.HOLD -> holdPasses++
                    // The copy's edge is frozen, so "close to live" here is an artefact of the stall, not
                    // a picture near the broadcast — measured 2026-12-03 7:54 AM, and it is exactly when
                    // the viewer is furthest behind. Stay armed and look again.
                    CatchUpStep.WAIT_FROZEN -> engineLog(
                        // A frozen edge is also what makes "behind" negative: the playhead keeps running
                        // on buffered picture while the edge stands still, so the copy is *behind* it.
                        // Reported as "is -85s behind live" that read as a broken sum (2026-12-14, Pixel).
                        if (behind < 0) {
                            "'${channel.name}' copy's edge is ${-behind / 1000}s behind the playhead at " +
                                "${(rate * 100).roundToInt()}% of realtime — keeping the catch-up armed"
                        } else {
                            "'${channel.name}' is ${behind / 1000}s behind live with the copy still at " +
                                "${(rate * 100).roundToInt()}% of realtime — keeping the catch-up armed"
                        },
                    )
                    // Aiming at an edge that is sprinting loses the ground again in seconds: measured
                    // 2026-12-03 5:47 PM, the copy ran 1.25 pieces/s right after the seek and the 8 s
                    // rejoin was 30 s again within sixteen seconds.
                    CatchUpStep.WAIT_RACING -> engineLog(
                        "'${channel.name}' is ${behind / 1000}s behind live and the copy is running at " +
                            "${(rate * 100).roundToInt()}% of realtime — waiting for it to settle before rejoining",
                    )
                    CatchUpStep.WAIT_THIN -> engineLog(
                        "'${channel.name}' is still ${behind / 1000}s behind live and ${ahead.coerceAtLeast(0)}ms " +
                            "ahead — waiting for the buffer before rejoining the edge",
                    )
                    // Within a few seconds of the aim: a rejoin here would cost a jump cut to buy
                    // two seconds, and the aim lands on a piece boundary, so it would land right back
                    // here. Measured 2026-12-10 21:14–21:17 — four cuts in three minutes, three of
                    // them gaining nothing.
                    CatchUpStep.WAIT_CLOSE -> engineLog(
                        "'${channel.name}' is ${behind / 1000}s behind live — close enough that a rejoin " +
                            "would gain little; holding",
                    )
                    CatchUpStep.SEEK -> {
                        if (now - lastRejoinAt < REJOIN_MIN_GAP_MS) {
                            // One stall used to produce three or four edge jumps, each reopening the
                            // player: measured 2026-12-05 on the S22, rejoins at 22:41:28, 22:41:58,
                            // 22:42:13 and 22:42:28 — all chasing the same stall. Wait it out instead.
                            engineLog("'${channel.name}' has held ${behind / 1000}s behind live — holding: rejoined ${(now - lastRejoinAt) / 1000}s ago")
                            return@repeat
                        }
                        seeks++
                        lastRejoinAt = now
                        engineLog(
                            "'${channel.name}' has held ${behind / 1000}s behind live — rejoining " +
                                "${aim / 1000}s behind the edge" +
                                (if (viewerOffsetMs != null) " (the rewind you chose)" else ""),
                        )
                        // Not the viewer's door: seeking through [seekTimeshift] would rewrite what
                        // "where I want to be" means every time the catch-up moved the picture.
                        seekTimeshiftInternal(edge - aim)
                        // Keep the loop running: a copy that skips forward again two seconds later used
                        // to strand the picture for the rest of the session, because this job returned
                        // here and nothing re-armed it.
                    }
                    CatchUpStep.GIVE_UP -> {
                        engineLog(
                            "'${channel.name}' was rejoined $seeks times and the copy keeps skipping ahead — " +
                                "leaving it ${behind / 1000}s behind live",
                        )
                        return@launch
                    }
                }
            }
            // "Behind live" is only a problem relative to where the picture is meant to sit: with a
            // rewind of the viewer's own on, arriving at 30 s behind is the catch-up succeeding.
            val settled = catchUpAimMs(viewerOffsetMs) + CATCH_UP_HOLD_SLACK_MS + CATCH_UP_MIN_REJOIN_GAIN_MS
            if (lastBehind > settled) {
                engineLog(
                    "'${channel.name}' stayed ${lastBehind / 1000}s behind live through " +
                        "${CATCH_UP_ATTEMPTS} catch-up tries — leaving it where it is",
                )
            } else if (holdPasses > 0) {
                rewindDepthMs = STARVED_REWIND_FIRST_MS
                engineLog(
                    if (viewerOffsetMs != null) {
                        "'${channel.name}' is back at the rewind the viewer chose after $holdPasses checks — catch-up done"
                    } else {
                        "'${channel.name}' is holding live after $holdPasses checks — catch-up done"
                    },
                )
            }
        }
    }

    /**
     * The copy could not reconnect (an outage longer than its reconnect budget): the channel is opened again
     * instead. Giving up here left the engine on the copy's closed loopback address, and its own "network
     * restored" retry asked that address for ever (404) — "Reconnecting…" that never ended. A fresh tune
     * starts a new copy when the provider answers, or plays the channel directly when it does not, and the
     * live engines' own outage handling takes it from there.
     */
    private fun onTimeshiftLost(why: String) {
        val lostKey = ts?.channelKey
        val channel = current
        clearTimeshift()
        // Opened again even while the app is hidden: [start] then only remembers it for the return.
        if (channel != null) {
            engineLog("'${channel.name}' — its saved copy lost the connection ($why); opening it again")
            // The copy has just given up: open the channel directly this time rather than spending another
            // twelve seconds on a second copy that is being fed the same dead connection.
            copyLost = true
            // Not the user's tune: a channel paused, perhaps behind another app, stays paused.
            launchTune(startPaused = pausedByUser()) { start(channel, host.sourceOf(channel.sourceId)) }
            return
        }
        // The pane was showing the copy (Back from full screen keeps it saving): preview it directly.
        val pane = lastPreview?.takeIf { timeshiftKey(it.first) == lostKey && TimeshiftServer.isLocal(engines.exoUrl) } ?: return
        engineLog("'${pane.first.name}' — the pane's saved copy lost the connection ($why); previewing it directly")
        preview(pane.first, pane.second)
    }

    private fun timeshiftKey(channel: ChannelEntity): String = "${channel.sourceId}:${channel.id}"

    // --- Engines ----------------------------------------------------------------------------------

    /**
     * Open [channel] on ExoPlayer and watch it. If ExoPlayer already holds this channel — the preview
     * the user just pressed OK on — it is promoted (unmuted) instead of rebuilt.
     */
    private suspend fun startOnExo(channel: ChannelEntity, source: SourceEntity?, token: Int, resolved: String? = null) {
        mpvOutcomeJob?.cancel() // ExoPlayer owns the channel now
        _liveOnExo.value = true
        if (engines.mpvHasStream && singleSessionPanel(channel, source)) {
            // mpv's stop is asynchronous: on a one-connection panel ExoPlayer opening while mpv still holds
            // the previous channel's socket is the app competing with itself for the only session (458).
            // Wait for mpv to let go first; bounded by mpv's release timeout, and only on such a panel.
            engines.mpvStopAndAwaitRelease()
            if (!isCurrent(token)) return // zapped on while mpv released
        } else {
            engines.mpvStop() // mpv lets go of the connection and the decoder before ExoPlayer claims either
        }
        val local = localUrl(playlist = true)
        if (local != null) {
            // The same address is not the same picture after a pause: "live" then means re-opening it.
            if (engines.exoUrl == local && exoHolds(channel) && !behindLive()) {
                promoteExo()
            } else {
                engines.exoReleaseUhdDecoder()
                exoStalkerCmd = null
                setReconnect(null, null)
                val request = tsRequest ?: request(channel, source)
                exoPlay(channel, local, muted = false, request.copy(startPaused = endWaiting()))
            }
            host.onEngineStarted()
            armCatchUpIfBehind(channel, token)
            watchExo(channel, source, token)
            return
        }
        if (host.needsResolve(source)) {
            startOnExoStalker(channel, source!!, token, resolved)
            return
        }
        val url = exoUrlFor(channel, source)
        if (engines.exoUrl == url && exoHolds(channel)) {
            promoteExo() // instant if already playing, otherwise keeps loading
        } else {
            // Leaving a UHD channel: release its 4K decoder before the rebuild (no-op for SD/HD).
            engines.exoReleaseUhdDecoder()
            exoStalkerCmd = null
            setReconnect(null, null)
            exoPlay(channel, url, muted = false, request(channel, source).copy(startPaused = endWaiting()))
        }
        host.onEngineStarted()
        watchExo(channel, source, token)
    }

    private suspend fun startOnExoStalker(channel: ChannelEntity, source: SourceEntity, token: Int, resolved: String?) {
        if (exoStalkerCmd == channel.streamUrl && resolved == null && exoHolds(channel)) {
            promoteExo() // the preview that already holds this command
            setReconnect(channel, source)
            host.onEngineStarted()
            watchExo(channel, source, token)
            return
        }
        exoResolveJob?.cancel()
        engines.exoReleaseUhdDecoder()
        if (resolved != null) {
            // Already minted by this tune: start now, so the caller's next line finds the stream there.
            playExoStalker(channel, source, token, resolved)
            return
        }
        // The channel being left plays on while the link is minted; silenced, it cannot be heard under
        // the new channel's name, for ever if the portal gives no link.
        if (engines.exoUrl != null) engines.exoSetMuted(true)
        // Detached: minting is a network call, and a ladder step that got here from a watcher must not
        // die with that watcher when [watchExo] replaces it.
        exoResolveJob = scope.launch {
            val url = host.resolve(source, channel.streamUrl)
            if (!isCurrent(token)) return@launch // zapped away while minting
            if (url == null) {
                // The channel being left goes first, so the ladder does not mistake its reconnects for
                // this channel's.
                stopExoEngine()
                advance(channel, source, HandOver("the portal gave no link for it"), token, aboutFormat = false)
                return@launch
            }
            playExoStalker(channel, source, token, url)
        }
    }

    private fun playExoStalker(channel: ChannelEntity, source: SourceEntity, token: Int, url: String) {
        exoStalkerCmd = channel.streamUrl
        setReconnect(channel, source)
        exoPlay(channel, url, muted = false, request(channel, source).copy(startPaused = endWaiting()))
        host.onEngineStarted()
        watchExo(channel, source, token)
    }

    /** Put [channel] on ExoPlayer, releasing mpv first when it holds the stream — mpv's stop is
     *  asynchronous, and handing over too early makes the app its own competitor for a session. */
    private suspend fun switchToExo(channel: ChannelEntity, source: SourceEntity?, token: Int) {
        host.onBackToLiveEdge()
        if (!_liveOnExo.value) {
            engines.mpvStopAndAwaitRelease()
            delay(OwnTVPlayer.SURFACE_HANDOFF_MS)
            if (!isCurrent(token)) return
        }
        startOnExo(channel, source, token)
    }

    /**
     * Open [channel] on mpv — a pinned channel, "mpv first", or ExoPlayer having given up.
     *
     * [forceTs] marks the `.ts` rung: "Prefer HLS" must not rewrite the URL. [resolved] is the first
     * rung's already-minted Stalker link; later rungs mint afresh, because a spent link is not reusable.
     */
    private suspend fun startOnMpv(
        channel: ChannelEntity,
        source: SourceEntity?,
        reason: String,
        token: Int,
        forceTs: Boolean = false,
        resolved: String? = null,
    ) {
        engineLog("starting mpv for '${channel.name}' — reason=$reason")
        host.onBackToLiveEdge()
        // What ExoPlayer discovered before it let go: some panels redirect their advertised `.ts` to HLS,
        // and handing mpv that misleading URL traps FFmpeg at the manifest EOF. "Discovered" strictly
        // means ExoPlayer asked for something that was NOT HLS and got HLS anyway — an `.m3u8` we
        // requested teaches nothing about the `.ts` endpoint, and recording it branded a whole panel.
        val exoTuned = engines.exoUrl
        val exoDiscoveredHls = _liveOnExo.value && engines.exoIsHls &&
            exoTuned != null && !LiveStreamQuirks.isExplicitHlsUrl(exoTuned)
        exoWatchJob?.cancel() // mpv owns the channel now
        exoResolveJob?.cancel()
        mpvOutcomeJob?.cancel()
        _liveOnExo.value = false
        exoStalkerCmd = null
        stopExoEngine()
        awaitExoRelease()
        if (!isCurrent(token)) {
            // The only exit that leaves the screen on mpv's surface with nothing loaded. Normal when the
            // user zapped during the release wait; in a support log it tells "abandoned" from "vanished".
            engineLog("mpv handoff for '${channel.name}' abandoned — the channel changed while ExoPlayer released")
            return
        }
        localUrl()?.let { local ->
            setReconnect(null, null)
            engines.mpvPlay(
                local,
                (tsRequest ?: request(channel, source)).copy(expectVideo = true, startPaused = endWaiting()),
            )
            host.onEngineStarted()
            watchMpv(channel, source, token)
            return
        }
        val stalker = host.needsResolve(source)
        val raw = when {
            !stalker -> channel.streamUrl
            resolved != null -> resolved
            else -> host.resolve(source!!, channel.streamUrl) ?: run {
                // Returning here left no ladder, and the channel being left playing on mpv under this one's
                // name. That channel stops, so neither it nor Retry brings it back: the next rung, or the error.
                if (!isCurrent(token)) return
                engines.mpvStop()
                advance(channel, source, HandOver("the portal gave no link for it"), token, aboutFormat = false)
                return
            }
        }
        // Same "Prefer HLS" opt-out as the ExoPlayer URL, but keyed to mpv's OWN verdict: ExoPlayer
        // failing this channel's `.m3u8` says nothing about whether mpv can play it.
        val preferred = if (forceTs || LiveStreamQuirks.lacksHlsVariantMpv(channel.streamUrl)) raw
            else resolveStreamUrl(raw, source)
        // Against the PANEL: the redirect is the provider's, so every later channel starts out knowing.
        if (exoDiscoveredHls) LiveStreamQuirks.rememberHlsRedirect(preferred)
        val url = if (LiveStreamQuirks.isKnownHls(preferred)) LiveStreamQuirks.toHlsUrl(preferred) else preferred
        if (!isCurrent(token)) return // zapped away while minting
        setReconnect(if (stalker) channel else null, source)
        engines.mpvPlay(url, request(channel, source).copy(expectVideo = true, startPaused = endWaiting()))
        host.onEngineStarted()
        watchMpv(channel, source, token)
    }

    /**
     * Let ExoPlayer's decoder go before mpv initialises. Nothing exposes "the MediaCodec is released",
     * so the only alternative to waiting is guessing, and guessing short reproduces the 0x80001000
     * codec-claim failure. Measured at ≈500 ms on a Realtek box.
     *
     * Only the part of the wait that has not already passed since ExoPlayer was last stopped: a tune
     * that starts on mpv with nothing on ExoPlayer for a while has no decoder to wait for, and half a
     * second of black on each of those would be a handover cost charged to a tune that never handed over.
     */
    private suspend fun awaitExoRelease() {
        val stoppedAt = exoStoppedAtMs ?: return
        val left = OwnTVPlayer.SURFACE_HANDOFF_MS - (host.nowMs() - stoppedAt)
        if (left > 0) delay(left)
    }

    private fun stopExoEngine() {
        if (engines.exoUrl != null) exoStoppedAtMs = host.nowMs()
        exoChannel = null
        engines.exoStop()
    }

    // --- Watchers ---------------------------------------------------------------------------------

    private fun watchExo(channel: ChannelEntity, source: SourceEntity?, token: Int) {
        exoWatchJob?.cancel()
        // A stall never reaches [advance] — the engine reconnects it itself — so the rewind has to be
        // offered from the engine's own watchdog. See [LivePreviewEngine.starvedStallHook].
        engines.starvedStallHook = { reason ->
            isStillExo(token) && rewindStarvedCopy(channel, source, reason, token)
        }
        // A rebuild (audio watchdog, setting change) restarts the plumbing, not the programme: ask it
        // to reopen the copy's live edge instead of the piece that happened to be open. Measured
        // 2026-12-13 9:20:04 PM: reopening a stored piece left the Pixel 6.4 minutes behind live.
        engines.edgeUrlProvider = {
            ts?.takeIf { !it.isClosed }?.let {
                // The byte stream at the edge from here on: the old piece index no longer describes what
                // ExoPlayer is reading (watchingWallFor maps such an open by its own anchor, not by the
                // playlist's piece), and the next playlist open is the live edge again.
                tsFromIndex = null
                TimeshiftServer.urlFor(it, null)
            }
        }
        exoWatchJob = scope.launch {
            engines.watchExo(
                channelName = channel.name,
                // A watchdog outlives the tune that armed it; firing after that would stop a stream
                // nobody complained about.
                stillOurs = { isStillExo(token) },
                // Into the ladder rather than straight to mpv: the ladder decides what "next" means —
                // except when the ring is dry and the engine is still reconnecting, where the next rung
                // reads the same drained copy and only costs the swap's black screen.
                handOver = { reason ->
                    if (engines.exoStillReconnecting && copyHasNothingOlder()) {
                        engineLog(
                            "'${channel.name}' stayed starved — the saved copy has nothing older " +
                                "to replay and mpv reads the same copy; leaving ExoPlayer to reconnect",
                        )
                    } else {
                        advance(channel, source, reason, token)
                    }
                },
                onOpened = {
                    exoOpened = true
                    standDownAlarm()
                },
                // A provider back-off is a wait OwnTV agreed to; it is not charged to the budget.
                postponeDeadline = { ladder.postponeDeadline(it) },
                log = ::engineLog,
            )
        }
    }

    /**
     * mpv runs its own retry and format ladder first, so its deadline is looser than ExoPlayer's.
     *
     * After the channel opens, the watch goes on: once mpv's own reconnects are spent it puts its error on
     * screen and stays there, while ExoPlayer — allowed, and never tried — might still play it. That
     * channel is offered to ExoPlayer once per tune, with a fresh budget (the opening one is long spent by
     * then), as ExoPlayer's own after-opening watchdog hands its failures to mpv.
     */
    private fun watchMpv(channel: ChannelEntity, source: SourceEntity?, token: Int) {
        mpvOutcomeJob?.cancel()
        mpvOutcomeJob = scope.launch {
            val outcome = engines.awaitMpvOutcome(MPV_OPEN_TIMEOUT_MS)
            if (!isStillMpv(token)) return@launch
            val reason = when {
                outcome == null -> HandOver("mpv never opened it (${MPV_OPEN_TIMEOUT_MS / 1000}s, no picture and no error)")
                outcome.opened -> {
                    engineLog("'${channel.name}' opened on mpv")
                    standDownAlarm()
                    // mpv has no edge follower of its own: it opens the piece it was handed and plays it
                    // at 1x for as long as it holds, so a hand-off that lands behind stays behind.
                    // Measured 2026-12-14 on the Pixel: 48 s back for 42 minutes after this exact path.
                    armCatchUpIfBehind(channel, token)
                    val failure = engines.awaitMpvFailure()
                    if (!isStillMpv(token) || waitForCopy(channel)) return@launch
                    if (mpvHandedBack || !ladder.hasUntried(onMpv = false)) return@launch
                    mpvHandedBack = true
                    ladder.restartDeadline(host.nowMs(), armedBudgetMs)
                    // Not about the format: the stream played, so the other engine goes first.
                    advance(channel, source, HandOver("mpv lost it after playing: $failure"), token, aboutFormat = false)
                    return@launch
                }
                else -> HandOver.engineError("mpv couldn't play it", outcome.failure?.let(host::failureText) ?: outcome.error)
            }
            // Nowhere left to go used to mean the error screen, even though the address it just failed
            // on came back seconds later. Measured 2026-12-02 16:22: mpv was stopped after its 10s silent
            // open bound, "no fallback left" went up, and the identical URL opened on the next tune in
            // 4.35s. One more open of the same address is cheap next to a black screen, and the tune
            // budget still bounds the total.
            //
            // Not on a one-session panel: there a second mpv open has to wait for the first session to be
            // released, which is the slow path ExoPlayer exists to skip — the retry would sit in that wait
            // and cost more than the hand-back it defers. (Upstream's own test for that case: "ExoPlayer
            // still gets the channel after mpv fails on a one-session panel that is slow to release".)
            if (localUrl() == null && !mpvOpenRetried && !ladder.expired(host.nowMs()) &&
                !singleSessionPanel(channel, source)
            ) {
                mpvOpenRetried = true
                engineLog("'${channel.name}' — mpv could not open it (${outcome?.failure?.let(host::failureText) ?: outcome?.error}); trying the same address once more")
                // Detached: startOnMpv cancels this job at its first suspension point.
                scope.launch {
                    delay(MPV_OPEN_RETRY_MS)
                    if (isStillMpv(token) && ladder.owns(channel.streamUrl)) {
                        startOnMpv(channel, source, reason.text, token)
                    }
                }
                return@launch
            }
            advance(channel, source, reason, token)
        }
    }

    // --- The ladder -------------------------------------------------------------------------------

    private suspend fun arm(
        channel: ChannelEntity,
        source: SourceEntity?,
        preference: EnginePreference,
        token: Int,
        /** When this tune began, so time already spent on it is charged to the budget. */
        startedAtMs: Long = host.nowMs(),
    ) {
        forceTsFor = null
        starvedRewinds = 0
        rewindDepthMs = STARVED_REWIND_FIRST_MS
        lastStarvedRewindAt = 0L
        lastRejoinAt = 0L
        lastRewindPiece = null
        drainedPiece = null
        mpvOpenRetried = false
        copyReloads = 0
        lastCopyReloadAtMs = 0L
        arrivalGate.reset()

        mpvHandedBack = false
        exoOpened = false
        exoHandedOn = false
        armedBudgetMs = budgetMsFor(source)
        ladder.arm(channel.streamUrl, preference, budgetMs = armedBudgetMs, nowMs = startedAtMs) {
            // A saved copy is one address; the ladder is only the two engines.
            ts == null && hasHlsAlternative(channel, source)
        }
        startAlarm(channel, token)
    }

    /** "Give up after" for [source]'s channels: the playlist's own, else the setting; [LiveLadder.NO_BUDGET] for Never. */
    private suspend fun budgetMsFor(source: SourceEntity?): Long {
        val secs = SourceOverrides.liveTuneTimeoutSecsOf(source) ?: host.globalBudgetSecs()
        return if (secs <= 0) LiveLadder.NO_BUDGET else secs * 1000L
    }

    /**
     * The alarm behind "Give up after", so the budget bounds the black screen rather than only the
     * decision to climb another rung: a rung entered at 24 s with a 35 s timeout of its own would
     * otherwise run to 59 s. The deadline is re-read on each pass, so a postponement moves the alarm.
     * A channel that opens stands the alarm down — later stalls belong to the watchdogs.
     */
    private fun startAlarm(channel: ChannelEntity, token: Int) {
        deadlineJob?.cancel()
        deadlineJob = scope.launch {
            while (ladder.owns(channel.streamUrl)) {
                val left = (ladder.deadlineAt() ?: return@launch) - host.nowMs()
                if (left <= 0) break
                delay(left)
            }
            // Both gates matter: the ladder can still own a channel the user walked away from, and this
            // alarm stops an engine — on mpv's side the shared player, which may be showing a film.
            if (!ladder.owns(channel.streamUrl)) return@launch
            if (!isCurrent(token) || waitForCopy(channel)) return@launch
            val detail = "no picture within ${armedBudgetMs / 1000}s of tuning"
            engineLog("'${channel.name}' — giving up: $detail")
            host.recordLadderEvent(_liveOnExo.value, PlayerFailureReason.LIVE_NO_FALLBACK, "'${channel.name}': $detail")
            exoWatchJob?.cancel()
            exoResolveJob?.cancel()
            mpvOutcomeJob?.cancel()
            mpvHandoffJob?.cancel()
            exoHandoffJob?.cancel()
            abandon(channel, detail)
        }
    }

    private fun waitForCopy(channel: ChannelEntity): Boolean {
        val session = ts ?: return false
        val stalled = session.stalledForMs() ?: return false
        if (stalled !in 1L until COPY_LIMIT_MS) return false
        // Both engines read the same empty edge. Keep a reader while neither plays, otherwise the
        // manager parks the downloader. A zap or a downloader failure cancels this tune and reader.
        launchTune(startPaused = pausedByUser()) {
            val grew = session.open(null).use {
                engines.waitForCopy(_liveOnExo.value)
                awaitCopyGrowth(stalled, session::stalledForMs)
            }
            if (ts !== session || session.isClosed || session.stalledForMs() == null) return@launchTune
            if (grew) {
                start(channel, host.sourceOf(channel.sourceId))
            } else {
                abandon(channel, "no data from the saved copy")
            }
        }
        return true
    }

    private fun standDownAlarm() {
        deadlineJob?.cancel()
        deadlineJob = null
    }

    /**
     * Move to the next untried rung after a failure, or give up when there is nothing left. The only
     * place the ladder is climbed, from either engine's watcher — which is what makes "each rung at most
     * once" hold, and that finiteness is what stops a channel bouncing between the engines for ever.
     */
    private suspend fun advance(
        channel: ChannelEntity,
        source: SourceEntity?,
        handOver: HandOver,
        token: Int,
        /** Whether the failure says anything about the stream's format; by default, unless it was a refusal. */
        aboutFormat: Boolean = !handOver.refused,
    ) {
        val reason = handOver.text
        if (!isCurrent(token) || !ladder.owns(channel.streamUrl)) return // a newer tune owns the ladder now
        if ((!_liveOnExo.value || !engines.exoContentBroken) && waitForCopy(channel)) return
        val nowMs = host.nowMs()
        // A saved copy ends where the ring ends: with the upstream silent the playhead reaches that
        // tail and there is nothing left to read. That is the feed failing, not the engine — handing
        // over to mpv only makes a second engine wait on the same drained ring (measured: 10 s timeout,
        // then the identical URL opened in 716 ms once data returned). Rewind the copy instead: a
        // picture from data already on disk, and time for the feed to come back.
        if (_liveOnExo.value && rewindStarvedCopy(channel, source, reason, token)) return
        // ExoPlayer played this channel, then found its content unplayable (not a connection problem).
        // The opening budget is long spent by then, which would refuse mpv, the engine most likely to
        // play it: give this handover a fresh one.
        if (_liveOnExo.value && engines.exoContentBroken) ladder.restartDeadline(nowMs, armedBudgetMs)
        // ExoPlayer played it and then lost it for good (a freeze it could not recover from): mpv gets it
        // once per tune with a fresh budget, as ExoPlayer does when mpv loses a channel ([watchMpv]).
        else if (_liveOnExo.value && exoOpened && !exoHandedOn && ladder.hasUntried(onMpv = true)) {
            exoHandedOn = true
            ladder.restartDeadline(nowMs, armedBudgetMs)
        }
        val outOfTime = ladder.expired(nowMs)
        // A panel refusing the *request* (a busy 458, a 403, a rate limit) says nothing about the format,
        // so nothing may be learned from it.
        val next = ladder.advance(failureWasAboutFormat = aboutFormat, nowMs = nowMs) ?: run {
            val detail = if (outOfTime) "$reason — gave up after ${armedBudgetMs / 1000}s" else reason
            // Nowhere left in the ladder. Before giving up, ask the one question no rung asks: is
            // anything still arriving? With the ring drained and the byte counter stopped, every rung
            // — rewind, hand-over, reconnect — is waiting on bytes that do not exist, and the only move
            // that can produce them is a fresh connection to the provider.
            // Measured 2026-12-14 4:32:35 on the S22: "no fallback left", then two and a half minutes
            // of frozen picture with the copy at 0% of realtime while the log repeated "keeping the
            // catch-up armed" until it was stopped by hand.
            if (reloadDrainedCopy(channel, detail)) return
            // Nowhere to go, but ExoPlayer is still reconnecting a channel that played. Abandoning here
            // sets its gaveUp flag, which stops those reconnects: measured on an upstream outage of ~50s
            // with the link still up (so no "network restored" to resume on), the next connect failure
            // left a black screen until the user pressed Retry. The engine reports "Lost connection"
            // itself once its own ladder is spent.
            if (_liveOnExo.value && engines.exoStillReconnecting) {
                engineLog("'${channel.name}' — no fallback left ($detail); leaving ExoPlayer's own reconnects running")
                return
            }
            engineLog("'${channel.name}' — no fallback left ($detail)")
            host.recordLadderEvent(_liveOnExo.value, PlayerFailureReason.LIVE_NO_FALLBACK, "'${channel.name}': $detail")
            abandon(channel, detail)
            return
        }
        val label = ladder.label(next)
        engineLog("'${channel.name}' falling back to $label ($reason)")
        // A channel that had opened stood the alarm down; the rung it now climbs to is bounded by "Give up
        // after" again (on what is left of the budget, or the fresh one given above), not only by that
        // engine's own open timeout.
        if (deadlineJob?.isActive != true) startAlarm(channel, token)
        // The next engine takes a while to start: a channel the user paused stays paused on it, and a Play or
        // Pause pressed meanwhile counts.
        if (waiting == null) setWaiting(WaitingTune(pausedByUser()))
        // Before the switch, so the record still names the engine that failed.
        host.recordLadderEvent(_liveOnExo.value, PlayerFailureReason.LIVE_FALLBACK, "'${channel.name}': $label — $reason")
        if (next.onMpv == _liveOnExo.value) engines.carrySoundOnly(toMpv = next.onMpv)
        if (next.onMpv) {
            // Detached on purpose. Every automatic rung is dispatched from inside a watcher job, and the
            // handoff cancels those watchers the moment it takes over — run inline it would cancel itself
            // at its first suspension point: mpv's surface up, mpv never asked to load, a black screen.
            mpvHandoffJob?.cancel()
            mpvHandoffJob = scope.launch { startOnMpv(channel, source, reason, token, forceTs = !next.isHls) }
        } else {
            forceTsFor = if (next.isHls) null else channel.streamUrl
            // Detached for the same reason: ExoPlayer taking over cancels mpv's watcher, and on a
            // one-connection panel it then waits for mpv's release — inside that watcher it would be
            // cancelled there, with ExoPlayer never asked to play.
            exoHandoffJob?.cancel()
            exoHandoffJob = scope.launch { switchToExo(channel, source, token) }
        }
    }

    /** Put the failure on screen: a stream that delivers no segment produces no frame AND no error, so
     *  the honest answer is written by whoever decided to stop trying — on the engine the HUD reads. */
    private fun abandon(channel: ChannelEntity, detail: String) {
        val reason = "'${channel.name}': $detail"
        endWaiting()
        if (_liveOnExo.value) engines.exoAbandon(reason) else engines.mpvAbandon(reason)
    }

    private fun cancelLadderJobs() {
        exoResolveJob?.cancel()
        exoWatchJob?.cancel()
        mpvOutcomeJob?.cancel()
        mpvHandoffJob?.cancel()
        exoHandoffJob?.cancel()
        deadlineJob?.cancel()
    }

    // --- Small helpers ----------------------------------------------------------------------------

    /** The tune [token] was taken for is still the one in charge (see [tuneToken]). */
    private fun isCurrent(token: Int): Boolean = token == tuneToken

    private fun isStillExo(token: Int): Boolean = _liveOnExo.value && isCurrent(token)

    private fun isStillMpv(token: Int): Boolean = !_liveOnExo.value && isCurrent(token)

    /** The panel allows one stream at a time: it said so at sync (`max_connections = 1`) or was caught
     *  refusing a second session this run. */
    private fun singleSessionPanel(channel: ChannelEntity, source: SourceEntity?): Boolean =
        source?.maxConnections == 1 || LiveStreamQuirks.isSingleSession(channel.streamUrl)

    private fun blockedBySingleSession(url: String, channel: ChannelEntity): Boolean {
        val blocked = (engines.mpvHasStream && LiveStreamQuirks.isSingleSession(url)) ||
            host.downloadHoldsOnlyStream(channel.sourceId) || host.recordingBlocksPreview(channel)
        _previewBlocked.value = blocked
        return blocked
    }

    /** [blockedBySingleSession] for a Stalker channel before its link exists: what the playlist says about
     *  its session limit, and the download guard. */
    private fun blockedBeforeMint(channel: ChannelEntity, source: SourceEntity?): Boolean {
        val blocked = (engines.mpvHasStream && singleSessionPanel(channel, source)) ||
            host.downloadHoldsOnlyStream(channel.sourceId) || host.recordingBlocksPreview(channel)
        _previewBlocked.value = blocked
        return blocked
    }

    /**
     * Which of the channel's two addresses ExoPlayer should ask for: the "Prefer HLS" `.m3u8`, except on
     * the ladder's `.ts` rung or a channel already caught this session having no working `.m3u8`.
     */
    private fun exoUrlFor(channel: ChannelEntity, source: SourceEntity?): String =
        if (forceTsFor == channel.streamUrl || LiveStreamQuirks.lacksHlsVariant(channel.streamUrl)) channel.streamUrl
        else channel.playStreamUrl(source)

    /** Whether "Prefer HLS" rewrites this channel's URL at all; if not, HLS and TS rungs are one
     *  attempt and the ladder drops the HLS ones. A Stalker command is not a URL. */
    private fun hasHlsAlternative(channel: ChannelEntity, source: SourceEntity?): Boolean =
        !host.needsResolve(source) && channel.playStreamUrl(source) != channel.streamUrl

    /** Whether this channel's panel was caught refusing its own signed segment URLs. Stalker is excluded:
     *  its command has no host to key on until minted — a network call routing must not make. */
    private fun panelRefusesSegments(channel: ChannelEntity, source: SourceEntity?): Boolean =
        !host.needsResolve(source) && LiveStreamQuirks.refusesSegments(channel.playStreamUrl(source))

    /** The engine's own reasons for giving up on the picture, as opposed to the feed running dry. */
    private fun isDecoderSaturation(reason: String): Boolean =
        reason.contains("frames dropped faster than shown", ignoreCase = true) ||
            reason.contains("picture frozen", ignoreCase = true) ||
            reason.contains("no decodable audio track", ignoreCase = true)

    private fun isRequestRefusal(reason: String): Boolean =
        PlayerErrors.httpStatusIn(reason)?.let { LiveStreamQuirks.isRequestRefusal(it) } == true

    private fun panelCertificateUntrusted(channel: ChannelEntity, source: SourceEntity?): Boolean =
        !host.needsResolve(source) && LiveStreamQuirks.distrustsCertificate(channel.playStreamUrl(source))

    /**
     * Install the Stalker reconnect link on both engines while a Stalker channel plays, so a mid-session
     * stream death mints a fresh `create_link` instead of looping on the expired one; cleared otherwise.
     */
    private fun setReconnect(channel: ChannelEntity?, source: SourceEntity?) {
        engines.setReconnectProvider(newLinks(channel, source))
    }

    /** Mints a new link for a Stalker [channel] on every reconnect; null for a channel whose address lasts. */
    private fun newLinks(channel: ChannelEntity?, source: SourceEntity?): ReconnectUrlProvider? {
        if (channel == null || source == null || !host.needsResolve(source)) return null
        return ReconnectUrlProvider {
            try {
                host.resolve(source, channel.streamUrl)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w(ENGINE_TAG, "stalker reconnect re-resolve failed '${channel.name}'", e)
                null
            }
        }
    }

    private fun request(channel: ChannelEntity, source: SourceEntity?) = LiveRequest(
        meta = host.meta(channel),
        userAgent = source?.userAgent,
        prerollSecs = source?.livePrerollSecs?.takeIf { it >= 0 },
        liveBuffer = source?.liveLatencyMode?.let { mode ->
            LiveBuffer.Override(LiveBuffer.effectiveSeconds(LiveLatency.fromName(mode), source.liveLatencyCustomSecs))
        },
        httpHeaders = SourceOverrides.headersWithReferer(channel.httpHeaders, source),
        drmConfig = channel.drmConfig,
        manifestType = channel.manifestType,
        directSource = channel.directSource,
    )

    /** Routing decisions go to logcat unconditionally (`adb logcat -s LiveEngine`) and to the
     *  diagnostics ring. Channel names only — never a stream URL. */
    private fun engineLog(message: String) {
        android.util.Log.i(ENGINE_TAG, message)
        LiveDiagnosticsLog.event("engine: $message")
    }

    /**
     * The [Host] both apps use: pins from [ForceMpvStore], the settings store, the playlist row, and
     * Stalker minting through [StreamUrlResolver]. [label] is the line under the channel name (the
     * television's "#123"); [sourceOf] lets the television read its warm playlist map.
     */
    class CoreHost(
        private val context: Context,
        private val settings: SettingsRepository,
        private val sourceDao: SourceDao,
        private val resolver: StreamUrlResolver,
        private val forceMpvStore: ForceMpvStore,
        private val label: (ChannelEntity) -> String? = { null },
        private val sourceLookup: (suspend (Long) -> SourceEntity?)? = null,
        private val engineStarted: () -> Unit = {},
        private val backToLiveEdge: () -> Unit = {},
        /** Core's `DownloadWatchGuard.holdsOnlyStream`; see [Host.downloadHoldsOnlyStream]. */
        private val downloadHolds: (Long) -> Boolean = { false },
        private val recordingHolds: (ChannelEntity) -> Boolean = { false },
    ) : Host {
        override suspend fun sourceOf(sourceId: Long): SourceEntity? =
            sourceLookup?.invoke(sourceId) ?: sourceDao.getById(sourceId)

        override fun needsResolve(source: SourceEntity?): Boolean = resolver.needsResolve(source)

        override fun downloadHoldsOnlyStream(sourceId: Long): Boolean = downloadHolds(sourceId)
        override fun recordingBlocksPreview(channel: ChannelEntity) = recordingHolds(channel)

        /**
         * "no rewind on this channel" had no answer a user could read: the reason went to logcat,
         * which a television cannot show. It goes into the same on-disk log the player's own failures
         * use, so More → Error log names the channel and the reason.
         */
        override fun timeshiftRefused(channelName: String, why: String) {
            PlaybackErrorLog.report(
                context = context,
                engine = "live",
                live = true,
                title = context.getString(tv.own.owntv.core.R.string.error_log_rewind_unavailable, channelName),
                snapshot = why,
            )
        }

        // A cancelled tune must stay cancelled: read as "no link", it would carry on as a failed mint.
        override suspend fun resolve(source: SourceEntity, cmd: String): String? =
            try {
                resolver.resolve(source, cmd)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w(ENGINE_TAG, "stalker resolve failed", e)
                null
            }

        /** The same words the player's own error screen shows, so a report reads as English. */
        override fun failureText(failure: PlaybackFailure): String =
            runCatching {
                failure.describe { id, args -> context.getString(id, *args.toTypedArray()) }
            }.getOrElse { failure.toString() }

        override suspend fun enginePin(channel: ChannelEntity): Boolean? =
            forceMpvStore.pinFor(pinKey(channel), channel.streamUrl)

        override suspend fun pin(channel: ChannelEntity, onMpv: Boolean) {
            // The stable key, with any legacy URL-keyed entry cleared so an older pin cannot contradict it.
            val key = pinKey(channel)
            forceMpvStore.pin(key ?: channel.streamUrl, onMpv)
            if (key != null) forceMpvStore.forget(channel.streamUrl)
        }

        // Both wait for the settings snapshot, so a tune started at a cold start — Last-channel
        // autoplay — is routed and budgeted by the stored settings, never by defaults.
        override suspend fun globalPreference(): EnginePreference =
            PlaybackSettings.await(settings).liveEnginePreference

        override suspend fun globalBudgetSecs(): Int = PlaybackSettings.await(settings).liveTuneTimeoutSecs

        override fun meta(channel: ChannelEntity): MediaMeta = MediaMeta(
            title = channel.name,
            subtitle = label(channel),
            logoUrl = channel.displayLogoUrl,
            contentKey = pinKey(channel),
        )

        override fun recordLadderEvent(onExo: Boolean, reason: PlayerFailureReason, detail: String) =
            PlaybackErrorLog.event(
                context = context,
                engine = if (onExo) "ExoPlayer" else "mpv",
                live = true,
                reason = reason,
                detail = detail,
            )

        override fun onEngineStarted() = engineStarted()
        override fun onBackToLiveEdge() = backToLiveEdge()

        override val timeshift: TimeshiftManager? by lazy {
            org.koin.core.context.GlobalContext.getOrNull()?.getOrNull<TimeshiftManager>()?.also { manager ->
                // The downloader's own verdicts, into the same ring as the engine's. Logcat is
                // signature-only, so this is the difference between a report that says "the copy
                // stopped" and one that says "address refused".
                manager.onDiagnostic = { line -> LiveDiagnosticsLog.event(line) }
            }
        }

        override suspend fun timeshiftWindowMinutes(): Int? =
            if (settings.timeshiftEnabled.first()) settings.timeshiftWindowMinutes.first() else null

        override suspend fun timeshiftResumeMode(): SettingsRepository.ResumeMode = settings.timeshiftResumeMode.first()

        override suspend fun maxVideoHeight(): Int? =
            PlaybackSettings.await(settings).maxVideoHeight.takeIf { it > 0 }

        private fun pinKey(channel: ChannelEntity): String? =
            enginePinKey(channel.sourceId, tv.own.owntv.core.model.MediaType.LIVE.name, channel.remoteId)
    }

    companion object {
        /** Tag for the engine decisions, so a support log can be filtered to just them. */
        const val ENGINE_TAG = "LiveEngine"

        /**
         * How long mpv gets to produce a picture before the ladder moves on. Looser than ExoPlayer's:
         * mpv walks its own internal retry and format ladder first.
         *
         * With the default "Give up after" (30 s) the tune's alarm ends a silent mpv open before this
         * does. This bound is the one that acts when the budget is off or set above 35 s.
         */
        const val MPV_OPEN_TIMEOUT_MS = 35_000L

        /** How long a new saved copy gets to receive its first bytes before the channel plays directly. */
        const val TIMESHIFT_FIRST_PIECE_MS = 12_000L
        /** One re-open of the copy when its very first connection fails, and how long to wait first. */
        const val TIMESHIFT_OPEN_ATTEMPTS = 2
        const val TIMESHIFT_OPEN_RETRY_MS = 1_500L
        /** One re-open of a live address mpv could not start, before the ladder gives up on it. */
        const val MPV_OPEN_RETRY_MS = 3_000L

        private const val COPY_LIMIT_MS = 90_000L

        internal suspend fun awaitCopyGrowth(stalled: Long, age: () -> Long?): Boolean =
            withTimeoutOrNull(COPY_LIMIT_MS - stalled) {
                while (true) {
                    val current = age() ?: return@withTimeoutOrNull false
                    if (current == 0L) break
                    delay(250)
                }
                true
            } ?: false

        /** What playing a channel directly is left at least, after its saved copy failed to start: the
         *  smallest "Give up after" on offer. */
        private val MIN_DIRECT_BUDGET_MS = LiveLadder.BUDGET_CHOICES_SECS.filter { it > 0 }.min() * 1000L

        /**
         * When "Give up after" counts from for a tune whose saved copy was tried from [startedAtMs] and
         * gave up at [nowMs]. That wait counts, but it can be most of the budget (12 s of 15), leaving
         * playing the channel directly almost nothing: it keeps at least [MIN_DIRECT_BUDGET_MS] (or the
         * whole budget, when a playlist sets a shorter one).
         */
        internal fun budgetStartAfterFailedCopy(startedAtMs: Long, nowMs: Long, budgetMs: Long): Long =
            if (budgetMs == LiveLadder.NO_BUDGET) startedAtMs
            else maxOf(startedAtMs, nowMs - budgetMs + minOf(MIN_DIRECT_BUDGET_MS, budgetMs))

        /** How often [behindLiveMs] looks while somebody shows it. */
        private const val BEHIND_LIVE_POLL_MS = 1_000L

        /** Behind the copy's edge by more than this is not live any more (the rewind counter's own slack). */
        const val LIVE_SLACK_MS = 8_000L

        /** Behind the copy's edge by no more than this after a hole read as "back at the live edge". */
        const val COPY_HOLE_LIVE_SLACK_SEC = 8

        /**
         * At or below this much buffered ahead of the playhead, a saved copy has nothing to read: the
         * ring's tail IS the live edge and the upstream stopped. Measured at a cell hand-off:
         * `pos=151822 buffered=151853` — 31 ms. Not zero because the playhead is never exactly on the
         * last decoded sample.
         */
        const val STARVED_AHEAD_MS = 750L

        /**
         * How far back the FIRST rewind of a run goes. Ray, from the S22's 2026-12-05 report: a feed gap
         * of two or three seconds was answered with a twenty-second rewind, which put the picture 24 s
         * behind live and then needed a rejoin to recover — the cure cost more than the disease. Ten
         * seconds still clears [STARVED_REWIND_MIN_GAIN_MS] on a 4 s piece while halving the delay.
         */
        const val STARVED_REWIND_FIRST_MS = 10_000L

        /** Ceiling for the depth: a repeat stall doubles the rewind up to twenty seconds of picture. */
        const val STARVED_REWIND_MS = 20_000L

        /** A stall further apart than this is a new event: the depth goes back to the shallow first step. */
        const val REWIND_ESCALATE_WITHIN_MS = 90_000L

        /**
         * Minimum gap between two rejoins to the live edge. One stall must produce one jump, not a storm
         * of them: on the S22 three rejoins chased the same stall inside a minute.
         */
        const val REJOIN_MIN_GAP_MS = 60_000L

        /**
         * Re-opening the piece that is already on screen only counts as a rewind if that would move the
         * picture back at least this far. Below it the seek buys nothing and an immediate re-stall would
         * turn the recovery into a seek loop.
         */
        const val STARVED_REWIND_MIN_GAIN_MS = 4_000L

        /** The [rewindStarvedCopy] decline that means the last rewind already re-opened this piece —
         *  accepting it again is the 2026-11-15 replay loop, so the escape is the live edge instead. */
        private const val REWIND_REPLAY_DECLINE = "that piece is the one the last rewind replayed"

        /**
         * A stall this close to dry is worth a log line either way: it is the only place that says why a
         * starved copy was, or was not, rewound.
         */
        const val STARVED_LOG_MS = 2_000L

        /**
         * Attempts per tune, so an outage longer than the ring cannot loop for ever: six attempts is
         * about two minutes of cover, after which the ladder and its budget are back in charge.
         */
        const val MAX_STARVED_REWINDS = 6

        /** How long a rewound picture must hold before it is walked back toward the live edge. */
        const val CATCH_UP_AFTER_MS = 30_000L

        /** How often the catch-up retries while the buffer is too thin to seek from. */
        const val CATCH_UP_RETRY_MS = 15_000L

        /** A playing engine's position must gain this much to count as moving (a frame or two). */
        const val METER_PROGRESS_MS = 400L

        /**
         * How long a playing engine's position may stand still before the behind-live meter stops
         * quoting it. Two seconds of standstill is ordinary at a piece boundary; six is a position
         * that is not describing the picture any more.
         */
        const val METER_STALL_MS = 6_000L

        /** Tries per starved rewind: ~6 minutes at [CATCH_UP_AFTER_MS] + 23 × [CATCH_UP_RETRY_MS]. */
        const val CATCH_UP_ATTEMPTS = 24

        /** Leave this much picture between the rejoined playhead and the live edge. */
        const val CATCH_UP_KEEP_MS = 8_000L

        /** No point rejoining for a delay this small. */
        const val CATCH_UP_BEHIND_MS = 10_000L

        /** How much further behind the aim still counts as having arrived at it. */
        const val CATCH_UP_HOLD_SLACK_MS = CATCH_UP_BEHIND_MS - CATCH_UP_KEEP_MS

        /**
         * Where a catch-up should land: the offset the viewer chose, floored at the cushion a freshly
         * reopened copy needs so it does not stall again on the way in. Null (the viewer is at the
         * edge) still means [CATCH_UP_KEEP_MS].
         *
         * Without this a deliberate rewind lasted only until the next stall: 2026-12-09, the viewer
         * set 30 s back at 07:45, the feed starved at 07:48, and the catch-up put them 8 s behind the
         * edge at 07:49 — a recovery quietly converting intent into "live".
         */
        internal fun catchUpAimMs(viewerOffsetMs: Long?): Long =
            (viewerOffsetMs ?: CATCH_UP_KEEP_MS).coerceAtLeast(CATCH_UP_KEEP_MS)

        /** Only rejoin when the copy has refilled; a thin buffer is the stall's own signature. */
        const val CATCH_UP_MIN_AHEAD_MS = 6_000L

        /**
         * A copy whose own edge is moving at least this share of realtime is delivering again.
         * Below it the edge is frozen or losing ground, and a small "behind live" figure at that
         * moment says nothing about where the picture sits against the broadcast.
         */
        const val CATCH_UP_RECOVERED_RATE = 0.5

        /**
         * Above this the copy's edge is sprinting — a provider burst or a resync after it fell behind.
         * Seeking at an edge that is moving faster than playback is pointless: measured 2026-12-03
         * 5:47 PM, the copy ran 1.25 pieces/s (~2.6× realtime) right after the seek and the 8 s
         * rejoin was 30 s again sixteen seconds later.
         */
        const val CATCH_UP_BURST_RATE = 1.5

        /** Rejoins per starved rewind. A copy that skips ahead this often is not going to stay put. */
        const val CATCH_UP_SEEKS = 6

        /**
         * How long a dead feed must show no new bytes before the channel is reloaded from the provider.
         *
         * A piece is ~8 s and a healthy copy's counter moves every flush, so 8 s of a frozen counter means
         * the feed is dead rather than slow. Shorter would reload on an ordinary hiccup and throw away a
         * ring that still had picture in it.
         */
        const val COPY_RELOAD_FROZEN_MS = 8_000L

        /** One reload per two minutes: a bad stretch must not become a reload loop. */
        const val COPY_RELOAD_MIN_GAP_MS = 120_000L

        /** Reloads per tune, so a panel that answers a fresh connection with the same dead edge stops. */
        const val MAX_COPY_RELOADS = 2

        /**
         * A rejoin has to gain at least this much picture to be worth reopening the player.
         *
         * The aim is a piece boundary, so a rejoin aimed 8 s behind the edge reliably lands ~10 s
         * behind it — past the done-gate by a hair. Measured 2026-12-10 21:14–21:17 on the S22: the
         * picture sat at 10.4 s behind live, every pass read that as "still behind", and the 60 s
         * gate turned it into four jump cuts in three minutes, the last three gaining nothing at all.
         * A cut that buys less than this is a worse experience than being two seconds back.
         */
        const val CATCH_UP_MIN_REJOIN_GAIN_MS = 4_000L

        /**
         * What the catch-up does on one pass. Pure so the whole decision table is testable, and so
         * every branch that waits says why in the report rather than exiting silently.
         */
        internal fun catchUpStep(
            behindMs: Long,
            rate: Double,
            aheadMs: Long,
            seeksDone: Int,
            targetMs: Long = CATCH_UP_KEEP_MS,
        ): CatchUpStep = when {
            behindMs <= targetMs + CATCH_UP_HOLD_SLACK_MS && rate >= CATCH_UP_RECOVERED_RATE -> CatchUpStep.HOLD
            behindMs <= targetMs + CATCH_UP_HOLD_SLACK_MS -> CatchUpStep.WAIT_FROZEN
            // Close enough that a rejoin would spend a jump cut on a couple of seconds.
            behindMs <= targetMs + CATCH_UP_HOLD_SLACK_MS + CATCH_UP_MIN_REJOIN_GAIN_MS -> CatchUpStep.WAIT_CLOSE
            rate > CATCH_UP_BURST_RATE -> CatchUpStep.WAIT_RACING
            aheadMs < CATCH_UP_MIN_AHEAD_MS -> CatchUpStep.WAIT_THIN
            seeksDone >= CATCH_UP_SEEKS -> CatchUpStep.GIVE_UP
            else -> CatchUpStep.SEEK
        }

        /** Two samples closer together than this measure noise, not a rate. */
        const val CATCH_UP_RATE_MIN_SPAN_MS = 5_000L

        /**
         * How fast the copy's own edge moved between two passes, as a share of realtime.
         *
         * Zero — never negative — when there is nothing to compare or the samples are too close
         * together: an unmeasured copy is treated as "not recovered", so the catch-up stays armed
         * instead of declaring the picture rejoined on the strength of one frozen reading.
         */
        internal fun catchUpEdgeRate(from: Long?, to: Long, fromAt: Long, toAt: Long): Double {
            if (from == null) return 0.0
            val span = toAt - fromAt
            if (span < CATCH_UP_RATE_MIN_SPAN_MS) return 0.0
            return ((to - from).toDouble() / span).coerceIn(0.0, 4.0)
        }
    }
}

/**
 * One catch-up pass's verdict. Every waiting branch exists so the exported report says *why* the
 * picture was not walked back, instead of the job exiting in silence.
 */
internal enum class CatchUpStep {
    /** Close to a copy that is delivering again: hold the job, but keep watching. A copy that
     *  sprints afterwards strands the picture, so this is not permission to stop. */
    HOLD,

    /** Close, but the copy's edge is frozen: that number is the stall talking, not the broadcast. */
    WAIT_FROZEN,

    /** The copy is sprinting (burst or resync); a seek at a moving edge lands short again. */
    WAIT_RACING,

    /** Not enough read-ahead to re-open from without an immediate stall. */
    WAIT_THIN,

    /** Behind, but a rejoin would gain less than [CATCH_UP_MIN_REJOIN_GAIN_MS]: the cut is not
     *  worth the seconds it buys, and the aim lands on a piece boundary anyway. */
    WAIT_CLOSE,

    /** Re-open the copy [CATCH_UP_KEEP_MS] behind its edge. */
    SEEK,

    /** Rejoined often enough for one tune; leave the picture where it is and say so. */
    GIVE_UP,
}

/** A provider refusal can be explained by a running recording. Decoder and network errors cannot. */
fun PlaybackFailure.mayConflictWithRecording(): Boolean = when (this) {
    PlaybackFailure.AccountInUse, is PlaybackFailure.StreamUnavailable -> true
    is PlaybackFailure.Raw -> message.contains(tv.own.owntv.core.recording.RecordingRules.SESSION_LIMIT_CODE.toString())
    else -> false
}

