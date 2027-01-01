package tv.own.owntv.player

import tv.own.owntv.core.player.EnginePreference

/**
 * Which engine a live tune opens on, and which ladder it is armed with.
 *
 * Both apps used to make this decision in their own copy of the same twenty lines, and the copies had
 * drifted (the phone once ignored ExoPlayer pins). It is pure so the order of authority is pinned by a
 * unit test rather than by two code reviews.
 */
object LiveRouting {

    data class Route(
        val onMpv: Boolean,
        /** What the ladder is armed with — not always the setting; see [decide]. */
        val preference: EnginePreference,
        /** One line for the support log: which engine, and which rule chose it. */
        val why: String,
    )

    /** RTSP, RTMP, UDP and RTP: ExoPlayer has no reader for them here, mpv has. */
    fun onlyMpvOpens(url: String): Boolean = url.substringBefore("://", "").lowercase().let { scheme ->
        scheme == "rtsp" || scheme == "rtsps" || scheme == "udp" || scheme == "rtp" || scheme.startsWith("rtmp")
    }

    /**
     * The inputs in descending authority:
     *
     *  1. **A protected channel is ExoPlayer's, always.** mpv ships no CDM, so it cannot fetch a key
     *     from a licence server; handing one over can only produce a failure. It outranks the pin as
     *     well as the setting, because it is a fact about the stream.
     *  2. **An address only mpv can open** ([onlyMpvOpens]) — a fact about the stream as well.
     *  3. **The per-channel pin** ("compatibility mode") — the user saying so about this one channel.
     *  4. **A learned lesson**: the panel was caught refusing its own signed segment URLs, which
     *     ExoPlayer can never satisfy, or ExoPlayer refused its certificate, which mpv does not check.
     *     Only while the setting allows both engines and the channel is unpinned — a lesson the app
     *     taught itself may not overturn a choice the user made.
     *  5. **The setting** — this playlist's own, else the global one (resolved by the caller).
     *
     * A pin that contradicts an "only" setting re-opens the handover for that one channel. Otherwise
     * the exception channel would be locked to the engine the user just said cannot play it, with the
     * ladder forbidden from ever reaching the one that can — a dead end of the app's own making.
     */
    fun decide(
        setting: EnginePreference,
        pin: Boolean?,
        drmProtected: Boolean,
        panelRefusesSegments: Boolean,
        untrustedCertificate: Boolean = false,
        onlyMpvOpens: Boolean = false,
    ): Route {
        if (onlyMpvOpens && !drmProtected) return Route(true, EnginePreference.MPV_ONLY, "mpv (address type)")
        val lessonApplies = pin == null && setting.allowsHandover
        val refusing = lessonApplies && panelRefusesSegments
        val untrusted = lessonApplies && untrustedCertificate
        val onMpv = !drmProtected && (pin ?: (refusing || untrusted || setting.startsOnMpv))
        val preference = when {
            drmProtected -> EnginePreference.EXO_ONLY
            setting.allowsHandover -> EnginePreference.firstOn(onMpv)
            onMpv == setting.startsOnMpv -> setting
            else -> EnginePreference.firstOn(onMpv)
        }
        val engine = if (onMpv) "mpv" else "exoplayer"
        val why = when {
            drmProtected -> "exoplayer (drm)"
            pin != null -> "$engine (pinned)"
            refusing -> "mpv (panel refuses segments)"
            untrusted -> "mpv (untrusted certificate)"
            else -> "$engine (setting)"
        }
        return Route(onMpv, preference, why)
    }
}
