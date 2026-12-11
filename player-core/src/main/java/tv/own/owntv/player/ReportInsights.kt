package tv.own.owntv.player

import android.app.ActivityManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The playback report's context, session and verdict — the parts that are not a log tail.
 *
 * [PlaybackErrorLog.export] used to be a header and the diagnostics ring, which left the reader to
 * work out the surroundings from the lines themselves. Three things were always missing: what the
 * phone was (a report that cannot name its core costs a round trip), what is playing *right now* (the
 * ring is history), and the arithmetic nobody should do by hand — how long it played, how many times
 * it froze, and how fast the feed was actually writing.
 *
 * Everything here is derived from the ring or from the system. Nothing is transmitted anywhere until
 * Ray exports the file himself.
 */
internal object ReportInsights {

    /** One line per fact, in a fixed order, so two reports can be read against each other. */
    fun environment(context: Context): List<String> = buildList {
        val version = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            // longVersionCode is API 28; core still runs on 26.
            @Suppress("DEPRECATION")
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()
            "${info.versionName} ($code)"
        }.getOrNull() ?: "unknown"
        add("app: $version · core: ${tv.own.owntv.core.BuildConfig.CORE_VERSION}")
        add("device: ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        val config = context.resources.configuration
        val orientation = if (config.orientation == Configuration.ORIENTATION_LANDSCAPE) "landscape" else "portrait"
        add("screen: ${config.screenWidthDp}x${config.screenHeightDp}dp $orientation · locale ${localeOf(config)}")
        batteryAndThermal(context)?.let(::add)
        storage(context)?.let(::add)
        memory(context)?.let(::add)
    }

    /**
     * What is on screen now, read off the newest lines of the ring.
     *
     * Deliberately parsed rather than plumbed: the ring already carries every one of these facts at
     * the moment they changed, and a live wiring would have to be threaded through both activities,
     * both tuners and the preview to say the same thing.
     */
    fun session(lines: List<String>): List<String> {
        val out = mutableListOf<String>()
        // "engine: tune 'CNN: ETV' -> exoplayer (setting) [EXO_FIRST]"
        val tune = lines.lastOrNull { it.contains("tune '") }
        val channel = tune?.substringAfter("tune '")?.substringBefore("' ->")
        val route = tune?.substringAfter("' ->")?.trim()
        if (channel != null) {
            out += "channel: $channel" + (route?.let { " · started $it" } ?: "")
        }
        // The newest state line carries position and what is buffered ahead of it.
        // "state_changed state=READY playWhenReady=true isPlaying=true pos=36 buffered=1059 ..."
        val state = lines.lastOrNull { it.contains("state_changed state=") }
        val stateName = state?.substringAfter("state_changed state=")?.substringBefore(' ')
        if (stateName != null) {
            val position = POSITION.find(state)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val buffer = BUFFER.find(state)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            out += buildString {
                append("state: ${stateName.lowercase(Locale.ROOT)}")
                if (position > 0) append(" · at ${clockOf(position)}")
                // buffered is where the buffer ends, not how much is in front of the playhead.
                val ahead = buffer - position
                if (ahead > 0) append(" · ahead ${"%.1f".format(Locale.ROOT, ahead / 1000.0)}s")
            }
        }
        // "… is 4172ms behind live — the feed stopped, not the engine"
        //
        // The app stops writing this line once the picture is within a few seconds of the edge — that
        // is what "live" means — so on a channel that came back the newest one can be minutes old.
        // 2026-12-09's report quoted "behind live: 54.4s at the last check" from 07:49:02 while its own
        // log showed the catch-up rejoining at 07:49:07 and four clean minutes at the edge after it.
        // Stamp the figure, and name the rejoin when there is one, rather than leaving a stale number
        // where a current one belongs.
        lines.lastOrNull { it.contains("ms behind live") }?.let { line ->
            BEHIND.find(line)?.groupValues?.get(1)?.let { ms ->
                val at = stampMs(line)
                val rejoined = rejoinedAfter(lines, at)
                out += buildString {
                    append("behind live: ${"%.1f".format(Locale.ROOT, ms.toLong() / 1000.0)}s")
                    if (at != null) append(" at ${clockStamp(at)}")
                    when {
                        rejoined != null -> append(" — then rejoined the edge at ${clockStamp(rejoined)}")
                        at != null -> append(" (the last one written)")
                        else -> append(" at the last check")
                    }
                }
            }
        }
        lines.lastOrNull { it.contains("copy: ") }?.let { line ->
            val piece = PIECE.find(line)?.groupValues?.get(1)
            val percent = COPY_PERCENT.find(line)?.groupValues?.get(1)
            // "copy: -41% of realtime (-3351ms media in 8003ms wall) · piece 127" — the copy's own edge
            // moved backwards, which is the provider re-anchoring the stream, not a slow feed. The
            // percentage reads as nonsense and the old pattern skipped the line entirely, so say it.
            val back = COPY_REANCHOR.find(line)?.groupValues?.get(1)?.toLongOrNull()
            when {
                percent != null -> out += "copy: $percent% of realtime" + (piece?.let { " · piece $it" } ?: "")
                back != null -> out += "copy: the stream re-anchored, the copy went back " +
                    "${"%.1f".format(Locale.ROOT, -back / 1000.0)}s" + (piece?.let { " · piece $it" } ?: "")
            }
        }
        // "video decoder: c2.qti.avc.decoder (hardware, init 74ms) 1920x1080"
        lines.lastOrNull { it.contains("video decoder: ") }?.let { line ->
            val name = line.substringAfter("video decoder: ").substringBefore(" (")
            val kind = when {
                line.contains("(hardware") -> "hardware"
                line.contains("(software") -> "software"
                line.contains("(device") -> "device"
                else -> null
            }
            val resolution = RESOLUTION.find(line)?.value
            out += "decoder: $name" + (kind?.let { " · $it" } ?: "") + (resolution?.let { " · $it" } ?: "")
        }
        // How much the copy cost — the counter core keeps on the session, printed by the app's sampler.
        lines.lastOrNull { body(it).startsWith("data: ") }?.let { line -> out += body(line) }
        // The link itself — transport, speed, band — which needs no permission and is written
        // whenever report details are on.
        lines.lastOrNull { body(it).matches(Regex("""network: (wifi|mobile) · .+""")) }?.let { line ->
            out += body(line)
        }
        // The radio at the last sample, when the Wi-Fi switch was on: name, signal, link, band.
        lines.lastOrNull { body(it).startsWith("wifi: ") }?.let { stamped ->
            val raw = body(stamped)
            WIFI.find(raw)?.let { m ->
                out += "wifi: ${m.groupValues[4]} · ${m.groupValues[1]} dBm · " +
                    "${m.groupValues[2]} Mbps · ${m.groupValues[3]}"
            }
        }
        // The cellular radio, on a phone that is playing over its own data.
        lines.lastOrNull { body(it).startsWith("radio: ") }?.let { stamped ->
            val raw = body(stamped)
            RADIO.find(raw)?.let { m ->
                out += "radio: ${m.groupValues[1]} · ${m.groupValues[2]} dBm · " +
                    "level ${m.groupValues[3]} of 4 · ${m.groupValues[4]}" +
                    (if (m.groupValues[5] == "roaming") " · roaming" else "")
            }
        }
        // The last connect to the provider's host: the only line that can say "them, not us".
        lines.lastOrNull { body(it).startsWith("probe: ") }?.let { stamped ->
            val raw = body(stamped)
            PROBE.find(raw)?.let { m ->
                out += if (m.groupValues[1].isEmpty()) {
                    "probe: the provider's host did not answer within 3s"
                } else {
                    "probe: ${m.groupValues[1]}ms to the provider's host"
                }
            }
        }
        return out
    }

    /**
     * The arithmetic, and one sentence of verdict.
     *
     * The verdict is written carefully: it names what the numbers support and nothing more. The
     * read-ahead floor and the radio decide the sentence; the copy line is quoted as evidence but
     * never as a threshold, because it reads under realtime on a feed that is keeping up perfectly.
     */
    fun summary(lines: List<String>): List<String> {
        val out = mutableListOf<String>()
        val stamped = lines.mapNotNull { line -> stampMs(line)?.let { it to line } }
        if (stamped.size >= 2) {
            out += "span: ${stamped.first().first.let(::stampOf)}–${stamped.last().first.let(::stampOf)} device clock"
        }

        val stalls = lines.count { it.contains("stallWatchdog armed") }
        // Frozen time is measured between the stall and the line that says the picture is BACK — from
        // whichever engine is playing it. ExoPlayer announces a picture with `state_changed state=READY`;
        // mpv has no such line and announces its first position instead, so a hand-off that recovered
        // perfectly used to run the counter on to the end of the ring (measured 2026-12-02: 4m40s of
        // healthy mpv playback counted as 329s frozen and turned a 52s outage into a 332s headline).
        // A stall whose engine never came back ends at the give-up or at the next tune — the moment the
        // app stopped trying — and never at whatever the ring happens to end on.
        var frozenMs = 0L
        var stalledAt: Long? = null
        val stallStamps = mutableListOf<Long>()
        val windows = mutableListOf<Pair<Long, Long>>()
        val rates = mutableListOf<Pair<Long, Int>>()
        val leads = mutableListOf<Long>()
        for ((at, line) in stamped) {
            COPY_PERCENT.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { rates += at to it }
            // `bufferMs` on a health line is the duration ahead of the playhead, not an absolute end.
            LEAD.find(line)?.groupValues?.get(1)?.toLongOrNull()?.let { leads += it }
            when {
                line.contains("stopped playing (state=") -> {
                    val since = stalledAt
                    if (since != null) {
                        frozenMs += at - since
                        windows += since to at
                    }
                    stalledAt = at
                    stallStamps += at
                }
                stalledAt != null && (pictureIsBack(line) || engineStoppedTrying(line)) -> {
                    // Smart-cast: the branch guard already proved it is not null, so the `?: at`
                    // that used to sit here was dead weight and warned on every build.
                    val since = stalledAt
                    frozenMs += at - since
                    windows += since to at
                    stalledAt = null
                }
            }
        }
        stalledAt?.let { since ->
            if (stamped.isNotEmpty()) {
                frozenMs += stamped.last().first - since
                windows += since to stamped.last().first
            }
        }
        val rewinds = lines.count { it.contains("rewinding its saved copy") }
        val rejoins = lines.count { it.contains("— rejoining") }
        // A hole is neither a stall nor a rewind: the picture never stopped, it jumped forward. Counting
        // it here is what stops "0 stalls · 0 rewinds" from reading as "nothing happened at all".
        val holes = stamped.mapNotNull { (at, line) ->
            COPY_HOLE.find(line)?.groupValues?.get(1)?.toLongOrNull()?.let { at to it }
        }
        val playback = StringBuilder(
            "playback: $stalls stalls · ${"%.1f".format(Locale.ROOT, frozenMs / 1000.0)}s frozen · " +
                "$rewinds rewinds · $rejoins rejoins",
        )
        when (holes.size) {
            1 -> playback.append(" · 1 hole (${holes.first().second}s skipped)")
            in 2..Int.MAX_VALUE ->
                playback.append(" · ${holes.size} holes (${holes.joinToString("+") { "${it.second}s" }} skipped)")
        }
        out += playback.toString()

        // How much picture was in hand at the playhead, which is what a stall eats first.
        if (leads.isNotEmpty()) {
            val sortedLeads = leads.sorted()
            out += "lead: min ${"%.1f".format(Locale.ROOT, sortedLeads.first() / 1000.0)}s · " +
                "median ${"%.1f".format(Locale.ROOT, sortedLeads[sortedLeads.size / 2] / 1000.0)}s ahead of the playhead"
        }

        // The radio, when the app was allowed to record it. Both lines are measurements; neither
        // names a culprit, and a report without Wi-Fi samples simply has neither.
        val wifi = stamped.mapNotNull { (at, line) ->
            WIFI.find(line)?.let { m ->
                WifiSample(
                    at = at,
                    dbm = m.groupValues[1].toIntOrNull() ?: return@let null,
                    mbps = m.groupValues[2].toIntOrNull() ?: return@let null,
                    band = m.groupValues[3],
                    ssid = m.groupValues[4].trim(),
                )
            }
        }
        if (wifi.isNotEmpty()) {
            val band = wifi.groupingBy { it.band }.eachCount().maxByOrNull { it.value }?.key ?: wifi.first().band
            val best = wifi.maxByOrNull { it.dbm }?.dbm ?: 0
            val worst = wifi.minByOrNull { it.dbm } ?: wifi.first()
            out += "wifi: $band · signal $best to ${worst.dbm} dBm across ${wifi.size} samples" +
                (if (worst.dbm < best) " · worst at ${clockStamp(worst.at)}" else "")
            // The samples taken around a stall are the ones that answer the question it was
            // exported to answer: did the air go, or did the provider?
            val around = if (windows.isEmpty()) emptyList() else wifi.filter { s ->
                windows.any { (a, b) -> s.at in (a - STALL_WINDOW_PAD_MS)..(b + STALL_WINDOW_PAD_MS) }
            }
            if (around.isNotEmpty()) {
                val low = around.minByOrNull { it.dbm } ?: around.first()
                val slow = around.minByOrNull { it.mbps } ?: around.first()
                out += "wifi at the stalls: down to ${low.dbm} dBm at ${clockStamp(low.at)} · link down to ${slow.mbps} Mbps"
            }
        }

        // The cellular radio, when the phone was playing over its own data.
        val radio = stamped.mapNotNull { (at, line) ->
            RADIO.find(line)?.let { m ->
                RadioSample(
                    at = at,
                    netType = m.groupValues[1],
                    dbm = m.groupValues[2].toIntOrNull() ?: return@let null,
                    level = m.groupValues[3].toIntOrNull() ?: return@let null,
                    carrier = m.groupValues[4].trim(),
                    roaming = m.groupValues[5] == "roaming",
                )
            }
        }
        if (radio.isNotEmpty()) {
            val best = radio.maxByOrNull { it.dbm } ?: radio.first()
            val worst = radio.minByOrNull { it.dbm } ?: radio.first()
            val net = radio.groupingBy { it.netType }.eachCount().maxByOrNull { it.value }?.key ?: worst.netType
            out += "radio: $net on ${worst.carrier} · signal ${best.dbm} to ${worst.dbm} dBm" +
                (if (worst.level < best.level) " · level ${worst.level} of 4 at the worst" else "") +
                (if (radio.any { it.roaming }) " · roamed" else "")
            // Only stalls that happened. With none, "at the stalls" is a sentence about nothing —
            // 1.40 printed one anyway by falling back to the whole session.
            val around = if (windows.isEmpty()) emptyList() else radio.filter { r ->
                windows.any { (a, b) -> r.at in (a - STALL_WINDOW_PAD_MS)..(b + STALL_WINDOW_PAD_MS) }
            }
            if (around.isNotEmpty()) {
                val low = around.minByOrNull { it.dbm } ?: around.first()
                out += "radio at the stalls: down to ${low.dbm} dBm at ${clockStamp(low.at)} (level ${low.level} of 4)"
            }
        }

        // How long the provider's host took to accept a connection. A stall with a fast probe points
        // at the player or the stream; a timeout points at the provider or the route to it.
        val probes = stamped.mapNotNull { (at, line) ->
            PROBE.find(line)?.let { m ->
                ProbeSample(at, m.groupValues[1].toLongOrNull())
            }
        }
        if (probes.isNotEmpty()) {
            val answered = probes.mapNotNull { it.ms }
            val timeouts = probes.count { it.ms == null }
            if (answered.isNotEmpty()) {
                val sorted = answered.sorted()
                val median = sorted[sorted.size / 2]
                // The median is the wrong headline on its own: 2026-12-10 9:12 PM on the S22 read
                // "median 107ms · 0 of 15 did not answer" while one connect took 2253ms, 22 s before
                // the first stall — and the 1439ms one 30 s before the next dip. A probe that answers
                // in two seconds is not the provider being healthy, so the worst one is named too.
                val worst = probes.maxByOrNull { it.ms ?: 0L }
                val slow = answered.count { it >= PROBE_SLOW_MS }
                out += "probe: median ${median}ms to the provider's host" +
                    (worst?.ms?.let { " · worst ${it}ms at ${clockStamp(worst.at)}" } ?: "") +
                    (if (slow > 0) " · $slow of ${probes.size} over ${PROBE_SLOW_MS / 1000}s" else "") +
                    " · $timeouts of ${probes.size} did not answer in 3s"
            } else {
                out += "probe: the provider's host never answered (${probes.size} tries)"
            }
            val around = if (windows.isEmpty()) emptyList() else probes.filter { p ->
                windows.any { (a, b) -> p.at in (a - STALL_WINDOW_PAD_MS)..(b + STALL_WINDOW_PAD_MS) }
            }
            val failed = around.filter { it.ms == null }
            if (failed.isNotEmpty()) {
                out += "probe at the stalls: no answer at ${clockStamp(failed.first().at)}"
            }
        }

        // Whether the picture came back to live after a recovery. On 2026-12-02 it did not: one 3.1 s
        // stall, then 51–55 s behind live for the remaining eleven minutes, and nothing in the report
        // said so. A late-but-smooth picture is still not live TV.
        val behind = stamped.mapNotNull { (at, line) ->
            BEHIND_LIVE.find(line)?.groupValues?.get(1)?.toLongOrNull()?.let { at to it }
        }
        if (behind.size >= 2) {
            val late = behind.filter { it.second > LATE_BEHIND_MS }
            if (late.size >= 2 && late.size * 2 >= behind.size) {
                var lo = late.minOf { it.second } / 1000
                var hi = late.maxOf { it.second } / 1000
                // A single artifact — a re-open against a long copy reads the whole copy as lag —
                // would otherwise turn "52 s" into "3 s to 869 s". When the spread is that wide,
                // report the middle and say so.
                val wild = hi > 0 && lo > 0 && hi > lo * 3
                if (wild) {
                    lo = late.map { it.second }.sorted()[late.size / 2] / 1000
                    hi = lo
                }
                val first = clockStamp(late.first().first)
                val minutes = (late.last().first - late.first().first) / 60_000
                // A hole is one way a late window ends without a stall: the picture did not catch up,
                // it skipped. Saying "never rejoined" over a picture that IS back at the edge is the
                // opposite of what happened — 2026-12-08's drive read exactly that way. The catch-up's
                // own "— rejoining" line is the other way, and it was not checked at all: 2026-12-09's
                // report ended "never rejoined the broadcast" five seconds before its log said
                // "rejoining 8s behind the edge", on a picture that then ran four minutes at the edge.
                // Whichever comes first is the one that ended the window.
                val holeAfter = holes.firstOrNull { it.first > late.last().first }
                val rejoinAfter = rejoinedAfter(lines, late.last().first)
                val ending = when {
                    holeAfter != null && (rejoinAfter == null || holeAfter.first <= rejoinAfter) ->
                        "the picture was smooth, then the copy took a ${holeAfter.second}s hole at " +
                            "${clockStamp(holeAfter.first)} and it went back to live"
                    rejoinAfter != null ->
                        "the picture was smooth and it rejoined the edge at ${clockStamp(rejoinAfter)}"
                    else -> "the picture was smooth but never rejoined the broadcast"
                }
                out += if (wild) {
                    "late: about $lo s behind live from $first for ${if (minutes >= 1) "${minutes}m" else "under a minute"} — $ending"
                } else {
                    "late: $lo s to $hi s behind live from $first for ${if (minutes >= 1) "${minutes}m" else "under a minute"} — $ending"
                }
            }
        }

        // Two facts the verdict may use, null when they were never measured.
        val radioOk: Boolean? = when {
            wifi.isNotEmpty() -> wifi.minOf { it.dbm } >= -75
            radio.isNotEmpty() -> radio.minOf { it.dbm } >= -105
            else -> null
        }
        val probesOk: Boolean? = if (probes.isEmpty()) null else probes.none { it.ms == null }

        if (rates.isNotEmpty()) {
            val sorted = rates.map { it.second }.sorted()
            val median = sorted[sorted.size / 2]
            // No "below realtime in N of M" count. The copy line reads under realtime on a feed that is
            // plainly keeping up — measured 2026-12-04 over eighteen minutes on a 98 Mbps link, 89%
            // median while the read-ahead never fell below 8 s and nothing stalled — so a count against
            // a threshold nothing passes printed the same alarming sentence in every report, including
            // the clean ones. What the picture had in hand is the measurement that answers the
            // question, and that is the `lead:` line above.
            out += "feed: min ${sorted.first()}% · median $median% over ${sorted.size} samples " +
                "(${rates.first().first.let(::stampOf)}–${rates.last().first.let(::stampOf)})"
            // A sample is only evidence about a stall if it was taken around that stall. Two sessions in
            // one ring (morning and evening) made a verdict from the morning's samples read as if it
            // explained the evening's freeze, so count what is actually covered and say so.
            val sampled = stallStamps.count { st -> rates.any { kotlin.math.abs(it.first - st) <= 90_000L } }
            val sessions = sessionsOf(stamped)
            val stalledSessions = sessions.mapNotNull { sessionLine(it) }
            if (sessions.size > 1) {
                // Several tunes in one ring are several events. On 2026-12-10 one verdict covered a
                // morning stall on a -83 dBm access point and an afternoon stall on a 43 Mbps link, and
                // it quoted the morning's signal as the cause of both.
                out += "verdict: $stalls ${if (stalls == 1) "freeze" else "freezes"} in " +
                    "${stalledSessions.size} of ${sessions.size} sessions — named below, because one ring " +
                    "can hold several different events"
                out += stalledSessions
            } else {
                // The link and the provider's host both look fine, but the bytes arrived dry: that is
                // the one case the copy-rate and the read-ahead cannot tell apart, and it is the one
                // Ray actually had — 2026-12-10 9:13 PM, 1.6 Mbps pulled on a 43 Mbps link while the
                // playhead drained to 0.5 s. Name the bytes, not the radio.
                out += "verdict: " + (
                    dryVerdict(stalls, pulledRate(stamped.map { it.second }), radioOk, probesOk)
                        ?: verdict(
                            stalls = stalls,
                            worst = sorted.first(),
                            sampled = sampled,
                            of = stallStamps.size,
                            radioOk = radioOk,
                            probesOk = probesOk,
                            minLeadMs = leads.minOrNull(),
                        )
                    )
            }
        } else if (stalls > 0) {
            // No usable copy-rate sample — which is exactly what a fully re-anchored copy produces,
            // since its media delta is negative and the sample line is skipped. The byte deltas still
            // answer the question, so ask them before blaming the logging level.
            out += "verdict: " + (
                dryVerdict(stalls, pulledRate(stamped.map { it.second }), radioOk, probesOk)
                    ?: "$stalls freezes with no copy-rate samples — the copy line needs Detailed playback logging on"
                )
        } else {
            out += "verdict: nothing to explain — no stalls recorded"
        }
        return out
    }

    /**
     * Whether [line] says a picture is on screen again, for either engine.
     *
     * ExoPlayer: the state machine reaching READY. mpv: its own first decoded position, or the controller
     * reporting the hand-off complete. Both are the moment the black screen ended.
     */
    private fun pictureIsBack(line: String): Boolean =
        line.contains("state_changed state=READY") ||
            line.contains("mpv live first position after") ||
            line.contains("opened on mpv")

    /** The app stopped trying: a ladder give-up, the tune deadline, or a new tune replaces this one. */
    private fun engineStoppedTrying(line: String): Boolean =
        line.contains("no fallback left") ||
            line.contains("giving up: no picture") ||
            line.contains("stopped playing (state=") ||
            line.contains("tune '")

    /**
     * [radioOk] = the Wi-Fi signal never fell below -75 dBm (or the cell signal stayed above -105
     * dBm); [probesOk] = no probe timed out. Both null when the report has no such measurement,
     * which is not the same as "the link was bad".
     *
     * The read-ahead is what decides the sentence: it is what a stall eats first, and it is the one
     * number in a report that says whether the picture actually drained. The copy line is bookkeeping
     * that reads under realtime on a feed that is keeping up perfectly, so it is quoted but never
     * used as a threshold.
     */
    private fun verdict(
        stalls: Int,
        worst: Int,
        sampled: Int,
        of: Int,
        radioOk: Boolean?,
        probesOk: Boolean?,
        minLeadMs: Long?,
    ): String {
        val lead = minLeadMs?.let { "%.1f".format(Locale.ROOT, it / 1000.0) }
        if (stalls == 0) {
            return when {
                lead == null -> "no stalls; the picture never froze, and this report has no read-ahead samples"
                minLeadMs >= HOLD_LEAD_MS -> "no stalls; the read-ahead never fell below ${lead}s"
                else -> "no stalls, though the read-ahead fell to ${lead}s and it cost no freeze"
            }
        }
        if (sampled == 0) {
            return "$stalls freezes with no copy-rate sample at the time — the feed line above is from " +
                "another session, so it explains nothing about these"
        }
        val word = if (stalls == 1) "freeze" else "freezes"
        if (sampled < of) {
            return "$stalls $word; the feed reached $worst% but only $sampled of them have a copy sample at the time, so the feed line does not cover the rest"
        }
        // What the radio and the provider's own host say, when the report has them. Without this the
        // verdict blamed "the connection" on a drive where the link read -44 dBm and all 17 probes
        // answered — a copy-rate dip is not evidence against the air.
        val linkBad = radioOk == false || probesOk == false
        val starved = minLeadMs != null && minLeadMs < HOLD_LEAD_MS
        val held = minLeadMs != null && minLeadMs >= HOLD_LEAD_MS
        return when {
            held -> "$stalls $word while the read-ahead never fell below ${lead}s — the copy line dipped to " +
                "$worst% without starving the picture, so it does not explain these"
            starved && linkBad -> "$stalls $word after the read-ahead fell to ${lead}s with the radio or " +
                "the provider's host failing alongside — the connection under it, not the provider's picture"
            starved -> "$stalls $word after the read-ahead fell to ${lead}s — whatever starved it is the cause"
            linkBad -> "$stalls $word while the radio or the provider's host failed — the connection under it"
            else -> "$stalls $word with nothing in this report measuring the radio or the read-ahead against " +
                "them — it cannot say which side"
        }
    }

    /** One tune-to-tune run in the ring: its own stalls, its own measurements, its own cause. */
    private data class SessionSpan(val name: String?, val start: Long, val end: Long, val lines: List<String>)

    /** The slowest window the copy pulled bytes in, and the run's own average — both in Mbps. */
    private data class Pull(val minMbps: Double, val atMs: Long, val avgMbps: Double)

    /**
     * Split the ring into playback sessions at every tune.
     *
     * A ring holds a whole day on Ray's phone. Lines written before the first tune belong to no
     * channel; they are carried only when they contain a stall, so a freeze with no channel named is
     * still reported instead of vanishing between two sessions.
     */
    private fun sessionsOf(stamped: List<Pair<Long, String>>): List<SessionSpan> {
        if (stamped.isEmpty()) return emptyList()
        val tunes = stamped.mapIndexedNotNull { i, (at, line) ->
            TUNE.find(line)?.groupValues?.get(1)?.let { name -> Triple(i, at, name) }
        }
        if (tunes.isEmpty()) {
            return listOf(SessionSpan(null, stamped.first().first, stamped.last().first, stamped.map { it.second }))
        }
        val out = mutableListOf<SessionSpan>()
        val leading = stamped.subList(0, tunes.first().first)
        if (leading.any { it.second.contains("stallWatchdog armed") }) {
            out += SessionSpan(null, leading.first().first, leading.last().first, leading.map { it.second })
        }
        tunes.forEachIndexed { n, tune ->
            val from = tune.first
            val to = if (n + 1 < tunes.size) tunes[n + 1].first else stamped.size
            val slice = stamped.subList(from, to)
            out += SessionSpan(
                name = tune.third,
                start = slice.first().first,
                end = slice.last().first,
                lines = slice.map { it.second },
            )
        }
        return out
    }

    /**
     * One session in one line — only when it had stalls of its own.
     *
     * The cause is decided from this session's numbers alone. That is the whole point: on 2026-12-10
     * the morning's -83 dBm access point and the afternoon's provider stall were reported as one
     * event, and the afternoon line would otherwise still quote the morning's signal.
     */
    private fun sessionLine(s: SessionSpan): String? {
        val stalls = s.lines.count { it.contains("stallWatchdog armed") }
        if (stalls == 0) return null
        var frozen = 0L
        var stalledAt: Long? = null
        for (line in s.lines) {
            val at = stampMs(line) ?: continue
            when {
                line.contains("stopped playing (state=") -> {
                    stalledAt?.let { frozen += at - it }
                    stalledAt = at
                }
                stalledAt != null && (pictureIsBack(line) || engineStoppedTrying(line)) -> {
                    // Smart-cast through the guard: the branch already proved it is not null.
                    val since = stalledAt
                    frozen += at - since
                    stalledAt = null
                }
            }
        }
        stalledAt?.let { frozen += (s.end - it).coerceAtLeast(0) }

        val rewinds = s.lines.count { it.contains("rewinding its saved copy") }
        val worstWifi = s.lines.mapNotNull { line ->
            WIFI.find(line)?.let { m ->
                val dbm = m.groupValues[1].toIntOrNull() ?: return@let null
                dbm to stampMs(line)
            }
        }.minByOrNull { it.first }
        val probeTimeouts = s.lines.count { it.contains("probe: timeout") }
        val pull = pulledRate(s.lines)

        val facts = buildList {
            add("$stalls ${if (stalls == 1) "stall" else "stalls"}")
            add("${"%.1f".format(Locale.ROOT, frozen / 1000.0)}s frozen")
            if (rewinds > 0) add("$rewinds ${if (rewinds == 1) "rewind" else "rewinds"}")
        }
        val cause = when {
            worstWifi != null && worstWifi.first < -75 ->
                "the link went: ${worstWifi.first} dBm" + (worstWifi.second?.let { " at ${clockStamp(it)}" } ?: "")
            probeTimeouts > 0 -> "the provider's host stopped answering"
            pull != null && pull.avgMbps > 0.5 && pull.minMbps < pull.avgMbps * 0.4 ->
                "the stream ran dry: ${"%.1f".format(Locale.ROOT, pull.minMbps)} Mbps at " +
                    "${clockStamp(pull.atMs)} against ${"%.1f".format(Locale.ROOT, pull.avgMbps)} for the run"
            else -> "no cause named in this session"
        }
        val name = s.name?.let { "'$it' — " }.orEmpty()
        return "  · ${clockStamp(s.start)}–${clockStamp(s.end)} $name${facts.joinToString(" · ")} · $cause"
    }

    /**
     * What the copy actually received between two `data:` lines, and the run's average.
     *
     * This is the measurement that separates "the stream stopped" from "the air stopped": the report
     * has logged `data: 233 MB pulled · 30.3 MB/min · 4.7 Mbps average` all along, and the deltas
     * between two of them are the bytes that arrived. On 2026-12-10 16:10 the phone pulled 3 MB in
     * 30 s (0.8 Mbps) on a 43 Mbps link — 15 s of arithmetic the summary never did for him.
     */
    private fun pulledRate(lines: List<String>): Pull? {
        val samples = lines.mapNotNull { line ->
            val m = PULLED.find(line) ?: return@mapNotNull null
            val mb = m.groupValues[1].toLongOrNull() ?: return@mapNotNull null
            val at = stampMs(line) ?: return@mapNotNull null
            at to mb
        }
        if (samples.size < 2) return null
        val spanMs = samples.last().first - samples.first().first
        if (spanMs <= 0) return null
        val avg = (samples.last().second - samples.first().second) * 8.0 / (spanMs / 1000.0)
        var min = Double.MAX_VALUE
        var atMin = samples.first().first
        samples.zipWithNext().forEach { (a, b) ->
            val dt = b.first - a.first
            if (dt > 0) {
                val mbps = (b.second - a.second) * 8.0 / (dt / 1000.0)
                if (mbps < min) {
                    min = mbps
                    atMin = b.first
                }
            }
        }
        if (min == Double.MAX_VALUE) return null
        return Pull(min.coerceAtLeast(0.0), atMin, avg)
    }

    /**
     * The one sentence a clean-looking link and a starved playhead add up to.
     *
     * Null unless the bytes prove it: the radio and the probes have to be clean, and the slowest
     * window the copy pulled in has to be under 40% of the run's own average. On 2026-12-10 9:13 PM
     * that window was 1.6 Mbps against 7.1 Mbps — 90 s of arithmetic nobody should have to do by hand.
     */
    private fun dryVerdict(stalls: Int, pulled: Pull?, radioOk: Boolean?, probesOk: Boolean?): String? {
        if (stalls <= 0 || pulled == null) return null
        if (radioOk != true || probesOk != true) return null
        if (pulled.avgMbps <= 0.5 || pulled.minMbps >= pulled.avgMbps * 0.4) return null
        return "$stalls ${if (stalls == 1) "freeze" else "freezes"} while the stream pulled only " +
            "${oneDecimal(pulled.minMbps)} Mbps at ${clockStamp(pulled.atMs)} against " +
            "${oneDecimal(pulled.avgMbps)} for the run — the provider stopped feeding it, not your connection"
    }

    /** One decimal place for a Mbps figure, in a fixed locale so a phone's locale cannot print 1,6. */
    private fun oneDecimal(value: Double): String = "%.1f".format(Locale.ROOT, value)

    private fun batteryAndThermal(context: Context): String? {
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return null
        val battery = runCatching {
            context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
                ?.let { intent ->
                    val level = intent.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1)
                    if (level >= 0 && scale > 0) (100 * level / scale) else null
                }
        }.getOrNull()
        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) thermalName(power.currentThermalStatus) else null
        return buildString {
            append("power: battery ${battery?.let { "$it%" } ?: "unknown"}")
            thermal?.let { append(" · thermal $it") }
            if (power.isPowerSaveMode) append(" · power save on")
        }
    }

    private fun thermalName(status: Int): String = when (status) {
        PowerManager.THERMAL_STATUS_NONE -> "none"
        PowerManager.THERMAL_STATUS_LIGHT -> "light"
        PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
        PowerManager.THERMAL_STATUS_SEVERE -> "severe"
        PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
        else -> "unknown"
    }

    private fun storage(context: Context): String? = runCatching {
        val folder = tv.own.owntv.core.timeshift.TimeshiftStorage.root(context)
        val free = StatFs(folder.absolutePath).availableBytes
        "timeshift drive: ${"%.1f".format(Locale.ROOT, free / 1_073_741_824.0)} GB free"
    }.getOrNull()

    private fun memory(context: Context): String? = runCatching {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        val heapMb = (Runtime.getRuntime().maxMemory() / 1_048_576.0).roundToInt()
        "memory: ${info.availMem / 1_048_576} MB system free · ${heapMb} MB heap · low memory ${info.lowMemory}"
    }.getOrNull()

    private fun localeOf(config: Configuration): String {
        val locales = config.locales
        return if (locales.isEmpty) "unknown" else locales[0].toString()
    }

    private fun clockOf(ms: Long): String {
        val total = ms / 1000
        val hours = total / 3600
        val minutes = (total % 3600) / 60
        val seconds = total % 60
        return if (hours > 0) {
            String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.ROOT, "%d:%02d", minutes, seconds)
        }
    }

    /**
     * Read-ahead below this means the picture was genuinely starved, whatever the copy line says.
     * Measured 2026-12-04: a stall lands at 30-160 ms of lead, and a healthy run never went under 8 s,
     * so anything in the seconds between is a drained buffer and not a bookkeeping wobble.
     */
    private const val HOLD_LEAD_MS = 4_000L

    /**
     * "12-01 04:16:23.033 PM" → milliseconds on a clock that only ever needs to be self-consistent.
     *
     * The meridiem is optional on purpose: the ring writes 12-hour now, but a report exported before
     * 2026-12-09 — and every fixture in the tests — carries a bare 24-hour hour, and both have to land
     * on the same axis for a late window to be measurable at all.
     */
    private fun stampMs(line: String): Long? {
        val m = STAMP.find(line) ?: return null
        val (month, day, rawHour, minute, second, milli, meridiem) = m.destructured
        val hour = rawHour.toLong().let { h ->
            if (meridiem.isEmpty()) h else (h % 12L) + if (meridiem == "PM") 12L else 0L
        }
        val minutes = ((month.toLong() * 31 + day.toLong()) * 24 + hour) * 60 + minute.toLong()
        return minutes * 60_000L + second.toLong() * 1_000L + milli.toLong()
    }

    /**
     * When the catch-up next put the picture back at the edge after [since], or null when it did not.
     *
     * The "— rejoining" line is the only evidence a report has that the picture went back to live:
     * the behind-live sample that would confirm it is never written, because on the far side of the
     * rejoin the picture is *at* the edge and the app has nothing late to report.
     */
    private fun rejoinedAfter(lines: List<String>, since: Long?): Long? {
        for (line in lines) {
            if (!line.contains("— rejoining")) continue
            val at = stampMs(line) ?: continue
            if (since == null || at > since) return at
        }
        return null
    }

    /** One `radio:` sample: network type, signal, Android's own 0–4 level, carrier, roaming. */
    private data class RadioSample(
        val at: Long,
        val netType: String,
        val dbm: Int,
        val level: Int,
        val carrier: String,
        val roaming: Boolean,
    )

    /** One `probe:` sample: null `ms` means the provider's host did not accept a connection in 3s. */
    private data class ProbeSample(val at: Long, val ms: Long?)

    /** One `wifi:` sample: when it was taken, the signal, the link, the band and the network name. */
    private data class WifiSample(val at: Long, val dbm: Int, val mbps: Int, val band: String, val ssid: String)

    /** Hour, minute and second of a stamp — the precision a stall timeline needs, on Ray's clock. */
    private fun clockStamp(ms: Long): String {
        val minutes = ms / 60_000L
        val hour24 = ((minutes / 60) % 24).toInt()
        val hour = if (hour24 % 12 == 0) 12 else hour24 % 12
        return String.format(
            Locale.ROOT,
            "%d:%02d:%02d %s",
            hour,
            minutes % 60,
            (ms % 60_000L) / 1000,
            if (hour24 < 12) "AM" else "PM",
        )
    }

    private fun stampOf(ms: Long): String {
        val minutes = ms / 60_000L
        val milli = ms % 60_000L
        val minute = minutes % 60
        val hour24 = ((minutes / 60) % 24).toInt()
        val hour = if (hour24 % 12 == 0) 12 else hour24 % 12
        val day = (minutes / (60 * 24)) % 31
        val month = minutes / (60 * 24 * 31)
        return String.format(
            Locale.ROOT,
            "%02d-%02d %02d:%02d:%02d.%03d %s",
            month, day, hour, minute, milli / 1000, milli % 1000,
            if (hour24 < 12) "AM" else "PM",
        )
    }

    private val STAMP = Regex("""^(\d{2})-(\d{2}) (\d{2}):(\d{2}):(\d{2})\.(\d{3})(?: (AM|PM))?""")
    private val BEHIND = Regex("""(\d+)ms behind live""")
    private val COPY_PERCENT = Regex("""copy: (\d+)% of realtime""")

    /**
     * `copy: -41% of realtime (-3351ms media in 8003ms wall)` — the copy's edge went backwards.
     *
     * Seen for 30 straight seconds on 2026-12-10 9:12–9:13 PM while the piece counter climbed 112 →
     * 127: the provider was re-delivering an earlier point in its own timeline, which is a restart of
     * the stream and not a slow one. Group 1 is the negative media delta in ms.
     */
    private val COPY_REANCHOR = Regex("""copy: -\d+% of realtime \((-\d+)ms media in \d+ms wall\)""")
    /** `health … bufferMs=…` — the duration of picture in hand ahead of the playhead. */
    private val LEAD = Regex("""health posMs=\d+ bufferMs=(\d+)""")
    /**
     * `wifi: -58dBm 144Mbps 5GHz MyNetwork-5G` — written by the app every 30s when the report's
     * Wi-Fi switch is on. Signal is the one measurement that separates "the provider dropped the
     * channel" from "the car drove through a dead spot", and nothing else in this report can.
     */
    private val WIFI = Regex("""wifi: (-?\d+)dBm (\d+)Mbps (\S+) (.+)$""")
    /**
     * `radio: LTE · -104dBm · level 2 of 4 · T-Mobile · home` — the cellular half, written by a phone
     * that is playing over its own data. On a phone sharing a hotspot this line is absent, because the
     * radio that matters there is the Wi-Fi link to the hotspot and `wifi:` already carries it.
     */
    private val RADIO = Regex("""radio: (\S+) · (-?\d+)dBm · level (\d) of 4 · (.+?) · (home|roaming)$""")
    /**
     * `probe: 41ms` or `probe: timeout` — a bare TCP connect to the provider's own host, so "the
     * provider stopped answering" and "the link went away" are not the same sentence any more.
     */
    private val PROBE = Regex("""probe: (?:(\d+)ms|timeout)$""")

    /**
     * Every line in the ring is stamped `MM-dd HH:mm:ss.SSS ` before the message, so `startsWith`
     * against an unstamped prefix silently matched nothing — `data:` and every `wifi:`/`radio:` echo
     * never reached `--- playing now ---` in 1.40 even though the summary block found them (it used
     * `find`, which is not anchored). Strip the stamp once, then compare plainly.
     */
    /**
     * How far outside a stall window a sample still counts as "at the stall". The samplers run every
     * 30 s and a stall can last 3 s, so ±5 s almost never caught one — on the 2026-12-02 drive the
     * report had a stall and printed no `wifi at the stalls` line at all. One sample interval either
     * side is the honest span: it says what the link was doing as the picture went, not long after.
     */
    private const val STALL_WINDOW_PAD_MS = 35_000L

    /**
     * How far the picture sat from the broadcast. Two wordings, both in the same ring: the sampler
     * writes `51710ms behind live at the playhead`, the starved-copy path writes
     * `has 72ms ahead of the playhead and is 3955ms behind live`. Anchoring on the first wording
     * only meant the TV — which never writes it — could never report being behind live at all.
     */
    private val BEHIND_LIVE = Regex("""(\d+)ms behind live""")

    /**
     * `engine: tune 'CNN: ETV' -> exoplayer (setting) [EXO_FIRST]` — the line that says a new playback
     * session began, and on which channel. A ring can hold several, and each one's stall has its own
     * cause.
     */
    private val TUNE = Regex("""engine: tune '([^']+)'""")

    /** `data: 233 MB pulled · 30.3 MB/min · 4.7 Mbps average` — bytes the copy actually received. */
    private val PULLED = Regex("""data: (\d+) MB pulled""")

    /** Past this, the picture is not live TV any more; one sample interval of slack is not late. */
    private const val LATE_BEHIND_MS = 15_000L

    /**
     * A connect to the provider's host this slow is the host being busy, not a healthy answer.
     *
     * 1 s: on 2026-12-10 the two worst probes (2253 ms at 9:12:02 PM, 1439 ms at 9:20:05 PM) each
     * preceded a collapse in the pulled rate, while the sample median stayed at 107 ms.
     */
    private const val PROBE_SLOW_MS = 1_000L

    /**
     * `timeshift: the saved copy lost 28s at a hole — the picture is back at the live edge`, written by
     * the copy's reader the moment the picture walks over a gap the feed left behind.
     *
     * Without this line a hole is invisible in a report: the picture simply stops being late (the
     * sampler has nothing to print once it is back at the edge), which reads exactly like a rewind that
     * never ended. 2026-12-08, S22: a 28 s leap took a deliberate 30 s cushion back to live over a feed
     * timeout, and the export said `0 rejoins · never rejoined the broadcast`.
     */
    private val COPY_HOLE = Regex("""lost (\d+)s at a hole""")

    private val STAMP_PREFIX = Regex("""^\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}(?: (?:AM|PM))? """)

    private fun body(line: String): String = line.replaceFirst(STAMP_PREFIX, "")
    private val RESOLUTION = Regex("""(\d{3,4}x\d{3,4})""")
    private val PIECE = Regex("""piece (\d+)""")
    private val POSITION = Regex("""posMs=(\d+)""")
    private val BUFFER = Regex("""bufferMs=(\d+)""")
    private val FIRST_FRAME = Regex("""first frame after (\d+)ms""")
}