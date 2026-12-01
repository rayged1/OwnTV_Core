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
        lines.lastOrNull { it.contains("ms behind live") }?.let { line ->
            BEHIND.find(line)?.groupValues?.get(1)?.let {
                out += "behind live: ${"%.1f".format(Locale.ROOT, it.toLong() / 1000.0)}s at the last check"
            }
        }
        lines.lastOrNull { it.contains("copy: ") }?.let { line ->
            val percent = COPY_PERCENT.find(line)?.groupValues?.get(1)
            val piece = PIECE.find(line)?.groupValues?.get(1)
            if (percent != null) {
                out += "copy: $percent% of realtime" + (piece?.let { " · piece $it" } ?: "")
            }
        }
        return out
    }

    /**
     * The arithmetic, and one sentence of verdict.
     *
     * The verdict is written carefully: it names what the numbers support and nothing more. A copy
     * that stayed at realtime while the picture froze points at the player; one that fell below it
     * points at the path the bytes came over. Both can be true at once, which is why the sentence
     * leads with the measurement rather than a culprit.
     */
    fun summary(lines: List<String>): List<String> {
        val out = mutableListOf<String>()
        val stamped = lines.mapNotNull { line -> stampMs(line)?.let { it to line } }
        if (stamped.size >= 2) {
            out += "span: ${stamped.first().first.let(::stampOf)}–${stamped.last().first.let(::stampOf)} device clock"
        }

        val stalls = lines.count { it.contains("stallWatchdog armed") }
        // Frozen time is measured between the stall and the state line that says the picture is back.
        // The "first frame after 76ms" line looks like the same number and is not: it is the time from
        // the reopen to that frame, so it undercounts a 3.1s freeze by a factor of forty.
        var frozenMs = 0L
        var stalledAt: Long? = null
        for ((at, line) in stamped) {
            if (line.contains("stopped playing (state=")) {
                stalledAt = at
            } else if (stalledAt != null && line.contains("state_changed state=READY")) {
                frozenMs += at - stalledAt
                stalledAt = null
            }
        }
        if (stalledAt != null && stamped.isNotEmpty()) frozenMs += stamped.last().first - stalledAt
        val rewinds = lines.count { it.contains("rewinding its saved copy") }
        val rejoins = lines.count { it.contains("— rejoining") }
        out += "playback: $stalls stalls · ${"%.1f".format(Locale.ROOT, frozenMs / 1000.0)}s frozen · " +
            "$rewinds rewinds · $rejoins rejoins"

        val rates = lines.mapNotNull { COPY_PERCENT.find(it)?.groupValues?.get(1)?.toIntOrNull() }
        if (rates.isNotEmpty()) {
            val sorted = rates.sorted()
            val median = sorted[sorted.size / 2]
            val below = rates.count { it < HEALTHY_PERCENT }
            out += "feed: min ${sorted.first()}% · median $median% · below realtime in $below of ${rates.size} samples"
            out += "verdict: " + verdict(stalls, rates, below)
        } else if (stalls > 0) {
            out += "verdict: $stalls freezes with no copy-rate samples — the copy line needs Detailed playback logging on"
        } else {
            out += "verdict: nothing to explain — no stalls recorded"
        }
        return out
    }

    private fun verdict(stalls: Int, rates: List<Int>, below: Int): String {
        if (stalls == 0) {
            // A copy that fills from empty always starts below realtime; saying "held 90% or better"
            // next to "below realtime in 2 of 3 samples" reads as a contradiction.
            return if (below > 0) {
                "no stalls, though $below of ${rates.size} samples were below realtime and none cost a freeze"
            } else {
                "no stalls; the feed held realtime throughout"
            }
        }
        val worst = rates.minOrNull() ?: 0
        return when {
            below == 0 -> "$stalls freezes while the feed kept up at realtime — look at the player, not the network"
            worst >= HEALTHY_PERCENT - 5 -> "$stalls freezes with only small dips (worst $worst%) — borderline, either side"
            else -> "$stalls freezes after the feed fell to $worst% of realtime — the connection under it, not the provider's picture"
        }
    }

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

    /** Below this the copy is being written slower than it is being watched. */
    private const val HEALTHY_PERCENT = 95

    /** "12-01 16:16:23.033" → milliseconds on a clock that only ever needs to be self-consistent. */
    private fun stampMs(line: String): Long? {
        val m = STAMP.find(line) ?: return null
        val (month, day, hour, minute, second, milli) = m.destructured
        val minutes = ((month.toLong() * 31 + day.toLong()) * 24 + hour.toLong()) * 60 + minute.toLong()
        return minutes * 60_000L + second.toLong() * 1_000L + milli.toLong()
    }

    private fun stampOf(ms: Long): String {
        val minutes = ms / 60_000L
        val milli = ms % 60_000L
        val minute = minutes % 60
        val hour = (minutes / 60) % 24
        val day = (minutes / (60 * 24)) % 31
        val month = minutes / (60 * 24 * 31)
        return String.format(Locale.ROOT, "%02d-%02d %02d:%02d:%02d.%03d", month, day, hour, minute, milli / 1000, milli % 1000)
    }

    private val STAMP = Regex("""^(\d{2})-(\d{2}) (\d{2}):(\d{2}):(\d{2})\.(\d{3})""")
    private val BEHIND = Regex("""(\d+)ms behind live""")
    private val COPY_PERCENT = Regex("""copy: (\d+)% of realtime""")
    private val PIECE = Regex("""piece (\d+)""")
    private val POSITION = Regex("""posMs=(\d+)""")
    private val BUFFER = Regex("""bufferMs=(\d+)""")
    private val FIRST_FRAME = Regex("""first frame after (\d+)ms""")
}
