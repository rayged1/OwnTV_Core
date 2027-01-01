package tv.own.owntv.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

/**
 * The app's single point of contact with the rest of the system's audio: **audio focus** and a
 * **MediaSession**. Before this, OwnTV neither requested focus nor published a session, so two
 * apps could play over each other and the TV's transport keys / Assistant "pause" never reached the
 * player.
 *
 * It is engine-agnostic on purpose. OwnTV plays through mpv *and* two ExoPlayer engines, and which one
 * owns the speaker changes with the content; all three already implement [PlaybackEngine], so this class
 * only ever talks to that interface. `OwnTVShell` is the one place that knows which engine is live, so it
 * [attach]es it and passes `null` when the player closes.
 *
 * ### Focus policy: duck, don't pause
 * A TV is not a phone. A navigation prompt, a doorbell camera notification or an Assistant reply must not
 * stop a live channel — a paused live stream falls behind the edge and comes back either late or as a
 * fresh reconnect, and a paused film loses the moment being watched. So:
 *
 * | Focus change | What we do |
 * |---|---|
 * | `LOSS_TRANSIENT_CAN_DUCK` | nothing — `setWillPauseWhenDucked(false)` means the platform attenuates our stream itself, with no HUD-visible volume change |
 * | `LOSS_TRANSIENT` | duck by [DUCK_DB] ourselves and restore on the next gain |
 * | `LOSS` (permanent) | **pause**, and abandon focus. This one is another app taking the speaker for good; continuing is the "two apps playing at once" bug |
 * | `GAIN` | restore the pre-duck volume; playback that we paused stays paused (the user chose the other app) |
 *
 * ### …unless the host is a phone
 * That table is the right answer for a television and the wrong one for a handset: a phone call must
 * **stop** the film, not play it quietly under the caller's voice, and the user expects it back when
 * the call ends. So the policy is a constructor choice — [FocusPolicy.DUCK] is what the TV app has
 * always done and stays the default, [FocusPolicy.PAUSE] is what the mobile app passes. A notification
 * sound still only ducks under either policy: it is `CAN_DUCK`, and the platform attenuates us itself.
 * Under PAUSE a `CAN_DUCK` pauses only while the phone is ringing or in a call (some dialers ask for a
 * duck, not a pause) — see [FocusPolicy.onTransientLoss]. A VoIP call that takes no focus at all is
 * caught from the mode change itself ([FocusPolicy.pausesForMode], Android 12 and later).
 *
 * [pauseWhenOutputDisconnects] is the other phone-shaped difference: pulling headphones out mid-film
 * must not carry on through the loudspeaker. It is off by default, because a television's speakers
 * cannot be unplugged from underneath it.
 */
class PlaybackSession(
    private val context: Context,
    private val focusPolicy: FocusPolicy = FocusPolicy.DUCK,
    private val pauseWhenOutputDisconnects: Boolean = false,
    private val seekOnStandaloneSkip: Boolean = false,
) {

    /** What losing audio focus transiently should do to playback. See the class doc. */
    enum class FocusPolicy {
        /** Quieten by [DUCK_DB] and keep playing — a television. */
        DUCK,

        /** Pause for a call or another app's transient focus, duck under a notification, and resume on
         *  the next gain unless the user paused by hand — a phone. */
        PAUSE,
        ;

        /**
         * What a transient focus loss does under this policy. [audioMode] is `AudioManager.mode` at the
         * moment of the loss. A phone used to ask the platform to turn every duck into a pause, so a
         * notification sound stopped the film; now only a call does, read from the mode because some
         * dialers hand out `CAN_DUCK` for a ringing phone.
         */
        internal fun onTransientLoss(canDuck: Boolean, audioMode: Int): FocusReaction = when (this) {
            DUCK -> if (canDuck) FocusReaction.NOTHING else FocusReaction.DUCK
            PAUSE -> if (!canDuck || audioMode in CALL_MODES) FocusReaction.PAUSE else FocusReaction.NOTHING
        }

        /**
         * Whether a change of `AudioManager.mode` to [audioMode] pauses playback by itself. WhatsApp rings
         * and talks without ever taking audio focus from us — it only switches the mode — so on a phone
         * the mode is watched as well. A television never pauses for a call.
         */
        internal fun pausesForMode(audioMode: Int): Boolean = this == PAUSE && audioMode in CALL_MODES
    }

    /** See [FocusPolicy.onTransientLoss]. NOTHING on a `CAN_DUCK` means the platform attenuates us. */
    internal enum class FocusReaction { NOTHING, DUCK, PAUSE }

    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private val audioManager by lazy { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    private var engine: PlaybackEngine? = null

    private val _active = MutableStateFlow(false)

    /**
     * True while an engine is attached — both apps attach whatever is playing and pass `null` only when
     * playback has really stopped, so this is the one "is anything playing" both can share. A pause does
     * not clear it; a switch from a channel to a film may clear it for a moment.
     */
    val active: StateFlow<Boolean> = _active.asStateFlow()

    /**
     * How many times Play, Pause or Stop was pressed on a control of this session: the media card, the lock
     * screen, a headset. An app that paused playback itself on leaving the screen compares it before it
     * plays again on return: a press in between is the newer decision, and it stands.
     */
    var userCommands: Int = 0
        private set

    /**
     * What "previous" from a headset or the media notification does on a live channel — go back to the
     * channel watched before. A live engine has no previous item of its own, so without it the
     * button did nothing. Assigned once by the app's live screen; null keeps the old no-op.
     */
    var livePrevious: (() -> Unit)? = null

    /** "Next" on a live channel, which no engine can answer either: only the app knows its list. Null does nothing. */
    var liveNext: (() -> Unit)? = null
    private var collectJob: Job? = null
    private var session: MediaSession? = null

    private var hasFocus = false
    /** Volume the user had set before we ducked, or null when not ducked. */
    private var preDuckVolume: Int? = null
    /** The level the duck actually set, so [unduck] can tell "still where we left it" from "the user
     *  changed the volume while ducked". */
    private var duckedTo: Int? = null

    /**
     * Make [engine] the one this session represents, or `null` when nothing is playing any more (the
     * player closed). Safe to call repeatedly with the same engine.
     */
    fun attach(engine: PlaybackEngine?) {
        if (this.engine === engine) return
        collectJob?.cancel()
        // A different engine (or none) starts a fresh session as far as controllers are concerned, so the
        // next publish must send the metadata even if the title happens to match.
        lastMetaKey = null
        interruption = null
        this.engine = engine
        _active.value = engine != null
        if (engine == null) {
            unduck()
            abandonFocus()
            unregisterNoisy()
            unregisterModeWatch()
            runCatching { session?.apply { isActive = false; release() } }
            session = null
            return
        }
        // A dead or refusing MediaSession must never take the player down with it: the session is a
        // convenience for other controllers on the TV, the video is the point. Every other system call
        // in this class is already guarded; these were the last three that were not.
        val s = runCatching { session ?: createSession().also { session = it } }.getOrNull()
        runCatching { s?.isActive = true }
        registerNoisy()
        registerModeWatch()
        collectJob = combine(
            engine.isPlaying,
            engine.currentMeta,
            engine.position,
            engine.duration,
            engine.playRequestedUpdates(),
        ) { playing, meta, position, duration, requested -> State(playing, requested, meta, position, duration, engine.isLiveContent) }
            .onEach(::publish)
            .launchIn(scope)
    }

    /**
     * The phone is ringing or in a call that playback pauses for. A host that has to free its streams when
     * the call's own screen covers it asks this, to tell the call from the user leaving.
     */
    val inCall: Boolean
        get() = focusPolicy.pausesForMode(runCatching { audioManager.mode }.getOrDefault(AudioManager.MODE_NORMAL))

    /** The Play/Pause button of the app's own media notification: the same press as one on the lock screen. */
    fun togglePlayPause() {
        userCommands++
        interruption = null
        withEngine { it.togglePlayPause() }
    }

    /**
     * The platform session's token, or null while nothing is attached.
     *
     * A host that shows a media notification needs it: hanging `MediaStyle` on this token is what puts
     * the transport controls on the lockscreen and lets the system draw the seek bar from the state
     * this class already publishes. The television has no such notification and never reads it.
     */
    val token: MediaSession.Token?
        get() = runCatching { session?.sessionToken }.getOrNull()

    /** The parts of [State] that actually reach `MediaMetadata`; see [publish]. */
    private data class MetaKey(val title: String, val subtitle: String, val durationMs: Long)

    private var lastMetaKey: MetaKey? = null

    private data class State(
        val playing: Boolean,
        /** Asked to play, loading included: what the card's button goes by. */
        val requested: Boolean,
        val meta: MediaMeta,
        val positionMs: Long,
        val durationMs: Long,
        val live: Boolean,
    )

    private fun publish(state: State) {
        // Focus is held only while we are actually making sound. Keeping it through a pause left every
        // other app on the TV ducked (or locked out) for as long as the user left the player paused.
        //
        // The one exception is a pause THIS class performed for a call or a navigation prompt: the
        // resume is driven by the AUDIOFOCUS_GAIN callback, and abandoning the request is what stops
        // that callback ever arriving. Dropping focus here would leave the film paused for good.
        if (interruption?.stillOwed(state.meta.title, state.playing) == false) interruption = null
        if (state.playing) requestFocus() else if (interruption == null) abandonFocus()
        val s = session ?: return
        runCatching {
            // Metadata only when it actually changed. This is driven by a combine() that also
            // carries the position, so it fires on every position tick — but the title, subtitle and
            // duration only change when the ITEM does. Rebuilding and re-publishing MediaMetadata dozens
            // of times a second was pure waste, and every controller on the TV had to process each one.
            // The playback state below still updates every tick: a controller needs the moving position.
            val metaKey = MetaKey(
                title = state.meta.title.orEmpty(),
                subtitle = state.meta.subtitle.orEmpty(),
                // Live has no meaningful duration; -1 tells a controller "not seekable/unknown".
                durationMs = if (state.live) -1L else state.durationMs,
            )
            if (metaKey != lastMetaKey) {
                lastMetaKey = metaKey
                s.setMetadata(
                    MediaMetadata.Builder()
                        .putString(MediaMetadata.METADATA_KEY_TITLE, metaKey.title)
                        .putString(MediaMetadata.METADATA_KEY_ARTIST, metaKey.subtitle)
                        .putLong(MediaMetadata.METADATA_KEY_DURATION, metaKey.durationMs)
                        .build(),
                )
            }
            var actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or
                PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS
            if (!state.live) {
                actions = actions or PlaybackState.ACTION_SEEK_TO or
                    PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND
            }
            s.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(actions)
                    .setState(
                        if (state.playing || state.requested) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                        state.positionMs,
                        if (state.playing) 1f else 0f,
                    )
                    .build(),
            )
        }
    }

    private fun createSession(): MediaSession = MediaSession(context, SESSION_TAG).apply {
        setCallback(object : MediaSession.Callback() {
            // The platform acts on a transport key's DOWN only. On the TCL the system sometimes hands the
            // session the UP alone (MediaSessionService logged only ACTION_UP for Play/Pause), and the
            // press was lost: the remote's Play/Pause did nothing on a playing channel. An UP whose DOWN
            // never came is acted on here; a normal DOWN + UP still goes the platform's way.
            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                @Suppress("DEPRECATION")
                val ev = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    ?: return super.onMediaButtonEvent(mediaButtonIntent)
                if (ev.keyCode in TRANSPORT_KEYS) {
                    if (ev.action == KeyEvent.ACTION_DOWN) {
                        transportDown = ev.keyCode
                    } else if (ev.action == KeyEvent.ACTION_UP) {
                        val orphan = transportDown != ev.keyCode
                        transportDown = null
                        if (orphan) {
                            when (ev.keyCode) {
                                KeyEvent.KEYCODE_MEDIA_PLAY -> onPlay()
                                KeyEvent.KEYCODE_MEDIA_PAUSE -> onPause()
                                else -> withEngine { if (it.playRequested) onPause() else onPlay() }
                            }
                            return true
                        }
                    }
                }
                return super.onMediaButtonEvent(mediaButtonIntent)
            }
            // Either transport button is the user speaking for themselves, so any resume this class
            // still owed is cancelled: their choice is newer than the interruption's.
            override fun onPlay() {
                userCommands++
                withEngine { interruption = null; if (!it.playRequested) it.togglePlayPause() }
            }
            override fun onPause() {
                userCommands++
                pauseByChoice()
            }
            // Nothing here may tear the player down — this session doesn't own the UI. "Stop" from a
            // system control therefore means "silence it", which is a pause the user can undo.
            override fun onStop() = onPause()
            override fun onSeekTo(pos: Long) = withEngine {
                if (!it.isLiveContent) it.seekBy(pos - it.position.value)
            }
            // Settings → Seek step, the same value the on-screen buttons use: a Bluetooth remote or the
            // system media notification must not move by a different amount than the HUD does.
            override fun onFastForward() = withEngine {
                if (!it.isLiveContent) it.seekBy(it.seekStepMs.value)
            }
            override fun onRewind() = withEngine {
                if (!it.isLiveContent) it.seekBy(-it.seekStepMs.value)
            }
            override fun onSkipToNext() = skip(forward = true)
            override fun onSkipToPrevious() = skip(forward = false)

            private fun skip(forward: Boolean) = withEngine {
                val seek = it.nav.value.skipSeekMs(seekOnStandaloneSkip, it.isLiveContent, forward, it.seekStepMs.value)
                when {
                    seek != null -> it.seekBy(seek)
                    it.isLiveContent -> (if (forward) liveNext else livePrevious)?.invoke()
                    forward -> it.next()
                    else -> it.previous()
                }
            }
        })
    }

    /** Callbacks arrive on a binder thread; every engine here is main-thread-only. */
    private fun withEngine(block: (PlaybackEngine) -> Unit) {
        val e = engine ?: return
        scope.launch { runCatching { block(e) } }
    }

    // --- Audio focus ------------------------------------------------------------------------------

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                unduck()
                resumeAfterInterruption()
            }
            // Transient: duck on a television, pause on a phone only for a call — see the class doc.
            // Ducking a live stream costs a quiet moment; pausing one costs the live edge, which is why
            // the TV never does it. A call, on the other hand, is not something to talk over.
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                val canDuck = change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
                val mode = runCatching { audioManager.mode }.getOrDefault(AudioManager.MODE_NORMAL)
                when (focusPolicy.onTransientLoss(canDuck, mode)) {
                    FocusReaction.DUCK -> duck()
                    FocusReaction.PAUSE -> pauseForInterruption()
                    FocusReaction.NOTHING -> {}
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasFocus = false
                unduck()
                // Permanent: another app has taken the speaker for good, so this is the user's own
                // choice and playback must NOT come back by itself on the next gain.
                pauseByChoice()
            }
        }
    }

    // A pause takes effect asynchronously. A playing tick before the first paused tick is
    // still the old state. Playing again afterwards is a new decision by the user.
    internal class Interruption(private val title: String?) {
        private var sawPause = false
        private var cancelled = false

        fun stillOwed(currentTitle: String?, playing: Boolean): Boolean {
            if (title != currentTitle || (playing && sawPause)) cancelled = true
            if (!playing) sawPause = true
            return !cancelled
        }
    }

    private var interruption: Interruption? = null

    private fun pauseByChoice() {
        interruption = null
        withEngine {
            // An already paused engine emits no new state to trigger publish().
            if (it.playRequested) it.togglePlayPause() else abandonFocus()
        }
    }

    /** The transport key whose DOWN the session has seen and whose UP is still to come. */
    private var transportDown: Int? = null

    private fun pauseForInterruption() {
        withEngine {
            if (!it.playRequested) return@withEngine // already paused: nothing owed, nothing to do
            interruption = Interruption(it.currentMeta.value.title)
            it.togglePlayPause()
        }
    }

    private fun resumeAfterInterruption() {
        withEngine {
            val pause = interruption ?: return@withEngine
            interruption = null
            if (!it.playRequested) {
                if (pause.stillOwed(it.currentMeta.value.title, playing = false)) it.togglePlayPause()
                else abandonFocus()
            }
        }
    }

    // --- Headphones and Bluetooth -----------------------------------------------------------------

    /**
     * Unplugging headphones or walking out of Bluetooth range: pause, and do **not** arm a resume.
     * Plugging back in must not blast a film out of a pocket, so this deliberately does not go through
     * [pauseForInterruption].
     */
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY) return
            pauseByChoice()
        }
    }

    private var noisyRegistered = false

    private fun registerNoisy() {
        // Same reason as in requestFocus: this device's headphone jack has nothing to do with a
        // stream playing on a television.
        if (!pauseWhenOutputDisconnects || noisyRegistered || engine?.playsLocally == false) return
        noisyRegistered = runCatching {
            ContextCompat.registerReceiver(
                context,
                noisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.isSuccess
    }

    private fun unregisterNoisy() {
        if (!noisyRegistered) return
        noisyRegistered = false
        runCatching { context.unregisterReceiver(noisyReceiver) }
    }

    // --- Calls that never take focus ----------------------------------------------------------------

    /** The `AudioManager.OnModeChangedListener` while registered (Android 12+, phone policy only). Typed
     *  as Any so the class is never named on an older device. */
    private var modeListener: Any? = null

    private fun registerModeWatch() {
        // Same reason as in requestFocus: a call on this phone has nothing to do with a cast stream.
        if (focusPolicy != FocusPolicy.PAUSE || modeListener != null || engine?.playsLocally == false) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val listener = AudioManager.OnModeChangedListener(::onModeChanged)
        if (runCatching { audioManager.addOnModeChangedListener(ContextCompat.getMainExecutor(context), listener) }.isSuccess) {
            modeListener = listener
        }
    }

    private fun unregisterModeWatch() {
        val listener = modeListener ?: return
        modeListener = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { audioManager.removeOnModeChangedListener(listener as AudioManager.OnModeChangedListener) }
        }
    }

    /** A call rang or started without taking focus (see [FocusPolicy.pausesForMode]); back to normal is its
     *  end. A resume owed after a regular call arrives here and on the focus gain alike — it runs once. */
    private fun onModeChanged(mode: Int) {
        if (focusPolicy.pausesForMode(mode)) pauseForInterruption()
        else if (mode == AudioManager.MODE_NORMAL) resumeAfterInterruption()
    }

    private val focusRequest by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build(),
            )
            // False under both policies, so the platform attenuates us for a notification sound by
            // itself. True made the system turn that duck into a pause on a phone; a call is caught
            // from the audio mode instead (see onTransientLoss).
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener(focusListener)
            .build()
    }

    private fun requestFocus() {
        if (hasFocus) return
        // An engine playing somewhere else is making no sound here, so there is nothing to hold focus
        // for — and holding it would duck or lock out every other app on this device for nothing.
        if (engine?.playsLocally == false) return
        val granted = runCatching { audioManager.requestAudioFocus(focusRequest) }
            .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        // A refusal is not a reason to refuse to play: some TV builds deny focus to background-capable
        // apps and playing silently-unmanaged is still better than not playing.
        hasFocus = granted
    }

    private fun abandonFocus() {
        if (!hasFocus) return
        hasFocus = false
        runCatching { audioManager.abandonAudioFocusRequest(focusRequest) }
    }

    // --- Ducking ----------------------------------------------------------------------------------

    private fun duck() {
        val e = engine ?: return
        if (preDuckVolume != null) return
        val current = e.volume.value
        preDuckVolume = current
        val target = VolumeCurve.shiftedByDb(current, DUCK_DB)
        duckedTo = target
        withEngine { it.adjustVolume(target - current) }
    }

    private fun unduck() {
        val previous = preDuckVolume ?: return
        val ducked = duckedTo
        preDuckVolume = null
        duckedTo = null
        withEngine { e ->
            // If the volume is no longer where the duck left it, the user changed it while we were
            // ducked. That is a newer decision than the level saved before ducking, so restoring the old
            // one would silently undo it.
            if (ducked != null && e.volume.value != ducked) return@withEngine
            e.adjustVolume(previous - e.volume.value)
        }
    }

    private companion object {
        const val SESSION_TAG = "OwnTV"
        val TRANSPORT_KEYS = setOf(
            KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        )
        /** How far down a manual duck goes — quiet enough to talk over, loud enough not to look broken.
         *  In dB, so it is the same drop on every engine and from any starting volume (a quarter of
         *  the HUD number used to be −12 dB on ExoPlayer and −36 dB, effectively mute, on mpv). */
        const val DUCK_DB = -12.0
        /** `AudioManager.mode` values meaning the phone is ringing or in a call (voice or VoIP). */
        val CALL_MODES = setOf(
            AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION,
        )
    }
}

// Some phones expose only Previous and Next in their media panel, even for one film.
internal fun NavState.skipSeekMs(enabled: Boolean, live: Boolean, forward: Boolean, stepMs: Long): Long? = when {
    !enabled || live || hasPrev || hasNext -> null
    forward -> stepMs
    else -> -stepMs
}
