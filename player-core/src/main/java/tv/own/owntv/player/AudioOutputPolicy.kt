package tv.own.owntv.player

import android.content.Context
import android.content.ContextWrapper
import android.media.MediaCrypto
import android.os.Handler
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import tv.own.owntv.core.player.SurroundMode
import tv.own.owntv.player.ffmpeg.FfmpegAudioRenderer

/**
 * Session-wide state for the audio-output safety net, shared by **every** engine (mpv, the Live
 * preview/fullscreen ExoPlayer, the VOD ExoPlayer).
 *
 * Why global and not per-engine: the fault being guarded against lives in the device's audio HAL or
 * in the HDMI/ARC sink, not in a stream. Once one engine has proved that this TV cannot actually
 * play what it claims to support, every other engine must inherit that lesson immediately —
 * otherwise the user zaps to the next channel, lands on the other engine, and loses sound again.
 *
 * In-memory only, deliberately. A latch is a statement about "this output, right now" (an HDMI
 * handshake, a soundbar that woke up in the wrong mode); persisting it would silently downgrade a
 * genuinely capable receiver forever. Changing the setting also clears it — that is the user asking
 * for a fresh attempt.
 */
object AudioOutputPolicy {

    /** Never advance audio for this long while playing with an audio track = the output is dead. */
    const val NO_AUDIO_GRACE_MS = 6_000L

    /** Underruns within [UNDERRUN_WINDOW_MS] that mean the sink is starving, not hiccuping. */
    const val UNDERRUN_LIMIT = 4
    const val UNDERRUN_WINDOW_MS = 10_000L

    /**
     * How long after the player leaves STATE_BUFFERING an underrun still belongs to the stream.
     *
     * A starving feed empties the player and the audio track runs dry for want of data, not because
     * the sink cannot play the format: measured on the S22 2026-12-20, six "audio output underran"
     * rebuilds landed 2–3.5 s after a buffering recovery while the feed was draining. The sink is
     * judged only on a player that has been fed continuously for this long.
     */
    const val UNDERRUN_SETTLE_MS = 5_000L

    @Volatile private var latched = false
    @Volatile var latchReason: String? = null
        private set

    /** True once the output has been caught failing; forces stereo PCM everywhere for this session. */
    val stereoLatched: Boolean get() = latched

    /**
     * True when this mode + the current latch permit anything other than plain stereo PCM.
     * [SurroundMode.STEREO] and a tripped latch are the same answer for different reasons.
     */
    fun allowsMultichannel(mode: SurroundMode): Boolean = mode != SurroundMode.STEREO && !latched

    /** Trip the latch. Idempotent — the first reason is the interesting one. */
    fun latchStereo(reason: String) {
        if (latched) return
        latched = true
        latchReason = reason
        android.util.Log.w("AudioOutputPolicy", "forcing stereo for this session: $reason")
    }

    /** The user changed the surround setting: give the output another chance. */
    fun clearLatch() {
        latched = false
        latchReason = null
    }
}

/**
 * What to do when an [AudioWatchdog] calls the output dead: **one** rebuild per channel or film, then
 * the picture is kept. An output that never starts (an HDMI or ARC fault) fails the rebuilt player the
 * same way, and without this limit the item was opened again every 8 to 12 seconds for ever.
 *
 * Held by whoever rebuilds the player and outside anything a rebuild resets; [reset] on another item.
 */
class AudioRescue {
    enum class Step {
        /** Rebuild as it is: the output is stereo already, so there is nothing to fall back to. */
        REBUILD,
        /** Force stereo for the session, tell the user, rebuild. */
        STEREO_REBUILD,
        /** The rebuild is spent and did not help: leave the picture running. */
        KEEP_PICTURE,
    }

    private var spent = false

    /** Another channel or film. */
    fun reset() { spent = false }

    /**
     * The step for a failure now. [alreadyStereo]: the output was stereo PCM, or multichannel is not
     * allowed (setting or latch). [soundedForMs]: how long this player's sound had been running
     * ([AudioWatchdog.soundedForMs]) — after [SOUND_HELD_MS] the last rebuild did help, and this is a new
     * fault. Not at the first sound: an output that keeps underrunning does sound in between.
     */
    fun next(alreadyStereo: Boolean, soundedForMs: Long): Step {
        if (soundedForMs >= SOUND_HELD_MS) spent = false
        if (spent) return Step.KEEP_PICTURE
        spent = true
        return if (alreadyStereo) Step.REBUILD else Step.STEREO_REBUILD
    }

    companion object {
        const val SOUND_HELD_MS = 60_000L
    }
}

/**
 * A [DefaultRenderersFactory] that can be pinned to plain stereo PCM.
 *
 * When [forceStereo] is set the audio sink is built with [AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES]
 * — Media3's "minimum capabilities supported by all devices": 16-bit stereo PCM, **no encoded
 * passthrough**. `MediaCodecAudioRenderer` asks the sink what it supports before choosing between
 * passthrough and in-app decoding, so capping the sink is what actually removes the bitstream path;
 * a track-selection constraint alone would not (the selector still picks a 5.1 track when it is the
 * only one).
 *
 * The no-argument [DefaultAudioSink.Builder] is deprecated precisely *because* passing a `Context`
 * makes the sink query the real device capabilities and ignore anything set here — which is the one
 * thing we must not let it do. If a future Media3 removes it, the `runCatching` falls back to the
 * stock sink and we lose the guarantee rather than the playback.
 *
 * Every sink carries an [AudioDynamicsProcessor] (night mode / volume levelling), which passes
 * sound through untouched while both are off. With [passthrough] false the sink refuses encoded
 * Dolby/DTS that the device can decode ([DecodedOnlyAudioSink]), so it is decoded here — multichannel
 * PCM still, when the output takes it.
 *
 * Audio decoders: the device's MediaCodec ones first, then — with the FFmpeg audio setting on — FFmpeg
 * ([FfmpegAudio]) for what the chip cannot decode. Never FFmpeg first — it would software-decode AAC and
 * take passthrough away.
 */
@UnstableApi
class OwnTVRenderersFactory(
    context: Context,
    private val forceStereo: Boolean,
    /** A/V-sync offset applied to whichever sink is built — see [AudioDelayClock]. Null = none. */
    private val audioDelay: AudioDelayClock? = null,
    /** False: decode Dolby/DTS in the app instead of bitstreaming it. */
    private val passthrough: Boolean = true,
    /**
     * Never start the video decoder on Media3's placeholder surface (or with none): without a screen
     * surface the codec waits for one, while the load carries on. A codec started on the placeholder is
     * moved to the screen with `setOutputSurface` when it arrives, and on some devices that move keeps the
     * sound but shows no new frames — logged as `setOutputSurface -- failed to set consumer usage
     * (6/BAD_INDEX)` on a Raspberry Pi 4 (`c2.v4l2.avc.decoder`). The Realtek TV decoders already wait.
     */
    private val onSurfaceOnly: Boolean = false,
    /** Frames keep their own timing instead of being lined up with the reported refresh rate — see [DisplayHidingContext]. */
    private val freeFrameTiming: Boolean = false,
) : DefaultRenderersFactory(context) {

    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>,
    ) {
        super.buildVideoRenderers(
            context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
            eventHandler, eventListener, allowedVideoJoiningTimeMs, out,
        )
        val i = out.indexOfFirst { it is MediaCodecVideoRenderer }
        if (i < 0) return
        val timing = if (freeFrameTiming) DisplayHidingContext(context.applicationContext) else null
        // Built as DefaultRenderersFactory builds its own; the options it adds are ones this factory never sets.
        out[i] = OwnTVVideoRenderer(
            onSurfaceOnly, timing,
            MediaCodecVideoRenderer.Builder(timing ?: context)
                .setCodecAdapterFactory(codecAdapterFactory)
                .setMediaCodecSelector(mediaCodecSelector)
                .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
                .setEnableDecoderFallback(enableDecoderFallback)
                .setEventHandler(eventHandler)
                .setEventListener(eventListener)
                .setMaxDroppedFramesToNotify(MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY),
            context.applicationContext,
        )
    }

    private class OwnTVVideoRenderer(
        private val onSurfaceOnly: Boolean,
        private val timing: DisplayHidingContext?,
        builder: MediaCodecVideoRenderer.Builder,
        private val context: Context,
    ) : MediaCodecVideoRenderer(builder) {
        override fun supportsFormat(mediaCodecSelector: MediaCodecSelector, format: Format): Int =
            super.supportsFormat(mediaCodecSelector, decodable(mediaCodecSelector, format))

        override fun getDecoderInfos(
            mediaCodecSelector: MediaCodecSelector,
            format: Format,
            requiresSecureDecoder: Boolean,
        ): List<MediaCodecInfo> =
            super.getDecoderInfos(mediaCodecSelector, decodable(mediaCodecSelector, format), requiresSecureDecoder)

        override fun getMediaCodecConfiguration(
            codecInfo: MediaCodecInfo,
            format: Format,
            crypto: MediaCrypto?,
            codecOperatingRate: Float,
        ): MediaCodecAdapter.Configuration = super.getMediaCodecConfiguration(
            codecInfo,
            if (codecInfo.mimeType == MimeTypes.VIDEO_H265) DolbyVisionBaseLayer.of(format) ?: format else format,
            crypto,
            codecOperatingRate,
        )

        /** [format], or its base layer when only that can be decoded here — see [DolbyVisionBaseLayer]. */
        private fun decodable(selector: MediaCodecSelector, format: Format): Format {
            val base = DolbyVisionBaseLayer.of(format) ?: return format
            val fits = selector.getDecoderInfos(MimeTypes.VIDEO_DOLBY_VISION, false, false)
                .any { it.isFormatSupported(context, format) }
            return if (fits) format else base
        }

        // Only a codec still to be started is refused the stand-in: a running one keeps being moved, because
        // releasing it instead costs a black screen until the next keyframe (up to 2 s measured on the TCL).
        override fun shouldUsePlaceholderSurface(codecInfo: MediaCodecInfo): Boolean =
            (!onSurfaceOnly || codec != null) && super.shouldUsePlaceholderSurface(codecInfo)

        // Android 15's surface-less mode is the same start, moved later.
        override fun shouldUseDetachedSurface(codecInfo: MediaCodecInfo): Boolean =
            (!onSurfaceOnly || codec != null) && super.shouldUseDetachedSurface(codecInfo)

        // Media3 builds its vsync sampler here, on the first start, and only here.
        override fun onStarted() {
            if (timing == null) return super.onStarted()
            timing.hideDisplay = true
            try {
                super.onStarted()
            } finally {
                timing.hideDisplay = false
            }
        }
    }

    /**
     * Media3 moves each frame's release onto the vsync of the refresh rate Android reports, sampled from
     * the display. Some televisions show video on a plane of their own at another rate: a TCL television
     * reports 60 Hz while its video plane runs at 50 Hz, so a 25 fps film's frames were each due at 33 or
     * 50 ms instead of 40, and landed on the 50 Hz plane unevenly, with 80 ms holds; mpv, which does not
     * line up, played the same file evenly. With no display service Media3 builds no sampler and releases
     * each frame at its own time, smoothed to the frame rate.
     *
     * The display is hidden only while the renderer starts — the one call that builds the sampler — so
     * every other display question (Dolby Vision support, among them) is answered as usual. If a later
     * Media3 builds the sampler elsewhere, frames are simply lined up again, as with the setting off.
     */
    internal class DisplayHidingContext(base: Context) : ContextWrapper(base) {
        /** Only ever set on the playback thread, around the renderer's start. */
        @Volatile var hideDisplay = false

        // The renderer keeps the application context of what it is given.
        override fun getApplicationContext(): Context = this

        override fun getSystemService(name: String): Any? =
            if (hideDisplay && name == DISPLAY_SERVICE) null else super.getSystemService(name)
    }

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioOutputPlaybackParams: Boolean,
    ): AudioSink? {
        var sink = buildBaseAudioSink(context, enableFloatOutput, enableAudioOutputPlaybackParams) ?: return null
        if (!passthrough && !forceStereo) sink = DecodedOnlyAudioSink(sink)
        return if (audioDelay != null) DelayedClockAudioSink(sink, audioDelay) else sink
    }

    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler,
        eventListener: AudioRendererEventListener,
        out: ArrayList<Renderer>,
    ) {
        super.buildAudioRenderers(
            context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
            audioSink, eventHandler, eventListener, out,
        )
        val i = out.indexOfFirst { it is MediaCodecAudioRenderer }
        // Built as DefaultRenderersFactory builds its own.
        if (i >= 0) {
            out[i] = OwnTVAudioRenderer(
                context, codecAdapterFactory, mediaCodecSelector, enableDecoderFallback, eventHandler, eventListener, audioSink,
            )
        }
        if (FfmpegAudio.available) out.add(FfmpegAudioRenderer(eventHandler, eventListener, audioSink))
    }

    private fun buildBaseAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioOutputPlaybackParams: Boolean,
    ): AudioSink? {
        // What DefaultRenderersFactory builds itself, plus the processor.
        fun deviceSink(): AudioSink = DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
            .setAudioProcessors(arrayOf(AudioDynamicsProcessor()))
            .build()
        if (!forceStereo) return deviceSink()
        return runCatching<AudioSink?> {
            @Suppress("DEPRECATION")
            DefaultAudioSink.Builder()
                .setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
                // Capping the capabilities only removes passthrough: decoders still hand over 5.1 PCM
                // (Media3 asks them for every channel they have), so mix it down here.
                .setAudioProcessors(arrayOf(StereoDownmix.processor(), AudioDynamicsProcessor()))
                .build()
        }.getOrElse {
            android.util.Log.w("AudioOutputPolicy", "stereo-only sink unavailable, using device capabilities", it)
            deviceSink()
        }
    }
}

/**
 * Dolby Vision profile 7 (UHD Blu-ray) is an ordinary HDR10 HEVC picture with an enhancement layer that
 * hardly any TV chip decodes. Media3 falls back to the HEVC decoder for profiles 4 and 8 only, so for 7 it
 * took the chip's Dolby Vision decoder although none lists that profile, and no picture ever came. An HEVC
 * decoder skips the enhancement data and shows the HDR10 picture.
 */
@UnstableApi
internal object DolbyVisionBaseLayer {
    /** The base layer of a profile 7 [format], as plain HEVC; null for every other format. */
    fun of(format: Format): Format? {
        if (format.sampleMimeType != MimeTypes.VIDEO_DOLBY_VISION) return null
        val codecs = format.codecs ?: return null
        if (!codecs.startsWith("dvhe.07") && !codecs.startsWith("dvh1.07")) return null
        return format.buildUpon().setSampleMimeType(MimeTypes.VIDEO_H265).setCodecs(null).build()
    }
}

/**
 * A sink that will not take encoded audio the app can decode (a device decoder or FFmpeg), so the
 * renderer decodes it instead of bitstreaming it. A format nothing here decodes is still passed through:
 * sound from the receiver beats silence (and on the live engine, "no decoder" is what hands a channel to mpv).
 */
@UnstableApi
class DecodedOnlyAudioSink(sink: AudioSink) : ForwardingAudioSink(sink) {
    override fun supportsFormat(format: Format): Boolean =
        if (mustDecode(format)) false else super.supportsFormat(format)

    override fun getFormatSupport(format: Format): Int =
        if (mustDecode(format)) AudioSink.SINK_FORMAT_UNSUPPORTED else super.getFormatSupport(format)

    private fun mustDecode(format: Format): Boolean {
        val mime = format.sampleMimeType ?: return false
        return mustDecode(mime, deviceDecoder = FfmpegAudio::deviceDecodes, ffmpeg = FfmpegAudio::supports)
    }

    companion object {
        /** Encoded [mime] must be decoded in the app: something here can decode it. PCM never. */
        fun mustDecode(mime: String, deviceDecoder: (String) -> Boolean, ffmpeg: (String) -> Boolean): Boolean =
            mime != MimeTypes.AUDIO_RAW && (deviceDecoder(mime) || ffmpeg(mime))
    }
}

/**
 * "Stereo only": a channel mixer that folds any decoded layout down to two channels. A layout without a
 * matrix would fail the sink outright, so every count a decoder can hand over (1–8) has one, in
 * Android's channel order with Android's own downmix coefficients.
 *
 * Not Media3's `createForConstantPower`: in 1.11.1 its 3–6 channel arrays are written as a left row and
 * a right row, but the mixer reads one row per *input* channel — 5.1 would put the LFE on the right
 * speaker only and most of front-right on the left.
 */
@UnstableApi
object StereoDownmix {
    private const val H = 0.7071f
    // Each channel's (left, right) share.
    private val FL = 1f to 0f
    private val FR = 0f to 1f
    private val FC = H to H
    private val LFE = 0.5f to 0.5f
    private val BL = H to 0f
    private val BR = 0f to H
    private val BC = 0.5f to 0.5f
    private val SL = H to 0f
    private val SR = 0f to H

    private fun layout(channels: Int): List<Pair<Float, Float>> = when (channels) {
        1 -> listOf(H to H)
        2 -> listOf(FL, FR)
        3 -> listOf(FL, FR, FC)
        4 -> listOf(FL, FR, BL, BR)
        5 -> listOf(FL, FR, FC, BL, BR)
        6 -> listOf(FL, FR, FC, LFE, BL, BR)
        7 -> listOf(FL, FR, FC, LFE, BL, BR, BC)
        else -> listOf(FL, FR, FC, LFE, BL, BR, SL, SR)
    }

    fun matrices(): List<ChannelMixingMatrix> = (1..8).map { n ->
        ChannelMixingMatrix(n, 2, layout(n).flatMap { (l, r) -> listOf(l, r) }.toFloatArray())
    }

    fun processor(): ChannelMixingAudioProcessor =
        ChannelMixingAudioProcessor().apply { matrices().forEach(::putChannelMixingMatrix) }
}

/**
 * Watches an ExoPlayer's audio output and reports the two failures a user experiences as "picture
 * but no sound" and "sound keeps cutting out".
 *
 * This is a listener plus a [poll] that the owning engine calls from the health tick it already
 * runs — it deliberately owns no timer of its own, so it cannot keep an engine alive after release.
 *
 * Detection, in order of confidence:
 *
 *  1. **`onAudioSinkError`** — the sink told us outright. Immediate. Excludes
 *     `UnexpectedDiscontinuityException`, which reports a gap in the *stream's* timestamps and is
 *     self-healing; see [onAudioSinkError].
 *  2. **Armed but never advancing.** `onAudioInputFormatChanged` proves an audio track was selected
 *     and handed to a decoder; `onAudioPositionAdvancing` fires when the AudioTrack's playback head
 *     actually starts moving, i.e. when sound genuinely leaves the device. If the first happens and
 *     the second does not within [AudioOutputPolicy.NO_AUDIO_GRACE_MS] of *playing* time, the output
 *     accepted the format and produced silence — the exact RMK62 signature. Playing time, not wall
 *     clock: a channel that spends eight seconds buffering has not failed at anything.
 *  3. **Repeated underruns.** One is a hiccup; [AudioOutputPolicy.UNDERRUN_LIMIT] inside
 *     [AudioOutputPolicy.UNDERRUN_WINDOW_MS] is a sink that cannot keep up with the format it said
 *     it could play.
 *
 * A hit calls back once per player instance; the owner is expected to latch stereo and rebuild.
 */
@UnstableApi
class AudioWatchdog(private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() }) : AnalyticsListener {

    /** Set when a failure is detected; consumed by [poll]. Cleared on [reset]. */
    @Volatile private var pendingReason: String? = null
    @Volatile private var fired = false

    @Volatile private var armed = false
    @Volatile private var advancing = false
    @Volatile private var advancingSinceMs = 0L
    /** Accumulated *playing* milliseconds since the audio format was accepted. */
    @Volatile private var playingSinceArmMs = 0L
    @Volatile private var lastTickMs = 0L

    /** The player's playback state as last reported (see [onPlaybackStateChanged]). */
    @Volatile private var playbackState: Int = Player.STATE_IDLE
    /** When the player last entered STATE_BUFFERING; 0 = not seen. */
    @Volatile private var lastBufferingAtMs = 0L

    private val underrunTimes = ArrayDeque<Long>()
    @Volatile private var playingFromMs: Long? = null

    override fun onIsPlayingChanged(eventTime: AnalyticsListener.EventTime, isPlaying: Boolean) {
        // Ready and playing excludes startup, pauses and buffering. Let the sink refill after each gap.
        playingFromMs = eventTime.realtimeMs.takeIf { isPlaying }
    }

    /** The audio format currently feeding the sink, for the stream-info readout. */
    @Volatile var audioFormat: Format? = null
        private set
    /** True when the renderer chose passthrough (the TV/receiver decodes) rather than in-app decode. */
    @Volatile var passthrough = false
        private set
    /** Whether an audio decoder is running: from [onAudioDecoderInitialized] to [onAudioDecoderReleased].
     *  See [onAudioPositionAdvancing]. */
    @Volatile private var decoderInitialized = false

    /**
     * The failing output was already plain stereo PCM: two channels or fewer, and decoded here — either
     * a format that can never be bitstreamed (AAC, MP3, Opus…), or a decoder was seen running for it.
     * Latching the session to stereo cannot change such an output, so the owner should rebuild this
     * player without latching — the latch would only take surround away from every later stream.
     */
    val outputWasStereoPcm: Boolean
        get() {
            val format = audioFormat ?: return false
            if (format.channelCount !in 1..2) return false
            return !canBitstream(format.sampleMimeType) || (decoderInitialized && !passthrough)
        }

    /** How long sound has been leaving the device in the current format; 0 while it has not started. */
    val soundedForMs: Long
        get() = if (advancing) android.os.SystemClock.elapsedRealtime() - advancingSinceMs else 0L

    /** Call when a new load starts. */
    fun reset() {
        playingFromMs = null
        pendingReason = null; fired = false
        armed = false; advancing = false
        playingSinceArmMs = 0L; lastTickMs = 0L
        synchronized(underrunTimes) { underrunTimes.clear() }
        playbackState = Player.STATE_IDLE; lastBufferingAtMs = 0L
        audioFormat = null; passthrough = false; decoderInitialized = false
    }

    /**
     * The player ran out of the stream (a starving feed, a reconnect): from here the audio track goes
     * dry for want of data, not because the sink cannot play the format. Forget the underruns counted
     * up to now, and ignore the ones reported as it resumes — [UNDERRUN_SETTLE_MS] of continuous
     * playback must follow before an underrun is charged to the sink again.
     */
    override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, playbackState: Int) {
        this.playbackState = playbackState
        if (playbackState == Player.STATE_BUFFERING) {
            lastBufferingAtMs = clock()
            synchronized(underrunTimes) { underrunTimes.clear() }
        }
    }

    override fun onAudioInputFormatChanged(
        eventTime: AnalyticsListener.EventTime,
        format: Format,
        decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
    ) {
        // The format actually reaching the sink, including the one chosen at startup — without this a
        // log only ever showed what the user switched *to*, never what they switched *from*, so a
        // stereo→5.1 change was indistinguishable from a change between two identical formats.
        android.util.Log.i(
            "AudioOutputPolicy",
            "audio format -> ${format.sampleMimeType} ${format.channelCount}ch ${format.sampleRate}Hz " +
                "lang=${format.language} reuse=${decoderReuseEvaluation?.result}",
        )
        audioFormat = format
        armed = true
        advancing = false
        // Not decoderInitialized: Media3 can report the decoder before the format it was created for, and
        // clearing it here then read a decoded stream as passthrough. The decoder's own lifecycle owns it.
        playingSinceArmMs = 0L
        lastTickMs = 0L
    }

    override fun onAudioDecoderInitialized(
        eventTime: AnalyticsListener.EventTime,
        decoderName: String,
        initializedTimestampMs: Long,
        initializationDurationMs: Long,
    ) {
        decoderInitialized = true
        // Media3 names the pass-through "decoder" after the encoding it is bitstreaming, and never
        // after a real codec. This catches the path where a codec *is* created; the other path is
        // caught in [onAudioPositionAdvancing].
        passthrough = decoderName.startsWith("audio.raw", ignoreCase = true) ||
            decoderName.startsWith("audio.passthrough", ignoreCase = true)
        // Whether the TV is decoding the bitstream or we are is the single most useful fact about an
        // audio problem, and it was only ever visible in the stream-info overlay, never in a log.
        android.util.Log.i(
            "AudioOutputPolicy",
            "audio decoder: $decoderName (init ${initializationDurationMs}ms, passthrough=$passthrough)",
        )
    }

    override fun onAudioDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
        decoderInitialized = false
        android.util.Log.i("AudioOutputPolicy", "audio decoder released: $decoderName")
    }

    override fun onAudioPositionAdvancing(
        eventTime: AnalyticsListener.EventTime,
        playoutStartSystemTimeMs: Long,
    ) {
        // Reported again after every re-buffer; the sound has been running since the first.
        if (!advancing) advancingSinceMs = android.os.SystemClock.elapsedRealtime()
        advancing = true
        // The renderer has committed to a path by the time sound actually leaves the device, so this
        // is the safe moment to conclude what it chose. **No decoder at all** means MediaCodec was
        // bypassed and the encoded stream is going straight to the TV — Media3 reports no decoder
        // whatsoever on that path, so the decoder *name* checked above never arrives and passthrough
        // read `false` for every bitstreamed E-AC3/AC3/DTS track. Deferring to here rather than
        // deciding in onAudioInputFormatChanged avoids the window where the decoder simply has not
        // been created yet.
        // Only a format the sink can bitstream can be on that path: AAC or MP3 without a decoder event is a
        // decoder this listener did not hear about, not passthrough.
        if (!decoderInitialized && !passthrough && canBitstream(audioFormat?.sampleMimeType)) {
            passthrough = true
            android.util.Log.i("AudioOutputPolicy", "audio path: passthrough — the TV is decoding this stream")
        }
    }

    override fun onAudioUnderrun(
        eventTime: AnalyticsListener.EventTime,
        bufferSize: Int,
        bufferSizeMs: Long,
        elapsedSinceLastFeedMs: Long,
    ) {
        val now = clock()
        // Individual underruns were silent until the limit tripped, which made "sound keeps cutting
        // out" impossible to confirm from a log: below the limit there was no evidence at all, and at
        // the limit only a verdict. One line each is cheap — healthy playback produces none.
        android.util.Log.w(
            "AudioOutputPolicy",
            "audio underrun: buffer=${bufferSize}B/${bufferSizeMs}ms, ${elapsedSinceLastFeedMs}ms since last feed",
        )
        // Not a statement about the sink while the stream is not feeding the player: the track ran dry
        // for want of data. Only a player that has played continuously for UNDERRUN_SETTLE_MS is judged.
        val sinceBuffering = now - lastBufferingAtMs
        if (playbackState == Player.STATE_BUFFERING ||
            (lastBufferingAtMs != 0L && sinceBuffering < AudioOutputPolicy.UNDERRUN_SETTLE_MS)
        ) {
            android.util.Log.i(
                "AudioOutputPolicy",
                "audio underrun not counted: the stream was buffering ${sinceBuffering}ms ago",
            )
            return
        }
        // Upstream: the first second after playback starts is the sink filling, not an underrun.
        val started = playingFromMs ?: return
        if (eventTime.realtimeMs - started < 1_000L) return
        val hit = synchronized(underrunTimes) {
            underrunTimes.addLast(now)
            while (underrunTimes.isNotEmpty() && now - underrunTimes.first() > AudioOutputPolicy.UNDERRUN_WINDOW_MS) {
                underrunTimes.removeFirst()
            }
            underrunTimes.size >= AudioOutputPolicy.UNDERRUN_LIMIT
        }
        if (hit) raise("audio output underran ${AudioOutputPolicy.UNDERRUN_LIMIT}× in ${AudioOutputPolicy.UNDERRUN_WINDOW_MS / 1000}s")
    }

    override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
        // A timestamp discontinuity is a statement about the *stream*, not about the output. Media3
        // raises it whenever a buffer's presentation time lands more than 200ms from where the running
        // frame count says it should (DefaultAudioSink), then re-anchors its own clock and carries on
        // playing — a routine event on files whose container timestamps jump. Treating it as sink
        // failure latched a whole session to stereo over one imperfect file, and since forcing a stereo
        // sink cannot repair a gap that lives in the file, the rebuilt player hit the same spot and
        // tripped again: repeated mid-film restarts on a device whose audio was never in trouble.
        // If the output really is dead, the no-advance tier catches it seconds later anyway.
        if (audioSinkError is AudioSink.UnexpectedDiscontinuityException) {
            android.util.Log.i(
                "AudioOutputPolicy",
                "audio timestamp discontinuity: ${audioSinkError.actualPresentationTimeUs - audioSinkError.expectedPresentationTimeUs}us " +
                    "off expected — the sink resyncs itself, not treating this as an output failure",
            )
            return
        }
        raise("audio sink error: ${audioSinkError.message ?: audioSinkError.javaClass.simpleName}")
    }

    private fun raise(reason: String) {
        if (fired) return
        fired = true
        pendingReason = reason
    }

    /**
     * Advance the "playing time since armed" clock and return a failure reason once, or null.
     * [isPlaying] must be the player's real playing state — paused time must not count.
     */
    fun poll(isPlaying: Boolean): String? {
        pendingReason?.let { pendingReason = null; return it }
        if (!armed || advancing) { lastTickMs = 0L; return null }
        val now = clock()
        if (!isPlaying) { lastTickMs = 0L; return null }
        if (lastTickMs != 0L) playingSinceArmMs += (now - lastTickMs).coerceAtMost(2_000L)
        lastTickMs = now
        if (playingSinceArmMs < AudioOutputPolicy.NO_AUDIO_GRACE_MS) return null
        if (fired) return null
        fired = true
        val what = audioFormat?.let { MimeTypes.normalizeMimeType(it.sampleMimeType ?: "") } ?: "audio"
        return "no sound from the audio output after ${AudioOutputPolicy.NO_AUDIO_GRACE_MS / 1000}s ($what)"
    }

    /** Formats an Android audio sink can send to the TV undecoded; everything else is always decoded here. */
    private fun canBitstream(mimeType: String?): Boolean = mimeType in BITSTREAM_MIME_TYPES

    private companion object {
        /** What a sink can bitstream (Media3's passthrough encodings); see [canBitstream]. */
        val BITSTREAM_MIME_TYPES = setOf(
            MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC, MimeTypes.AUDIO_AC4,
            MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS, MimeTypes.AUDIO_DTS_UHD_P2,
            MimeTypes.AUDIO_TRUEHD,
        )
    }
}
