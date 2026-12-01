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
        val tune = lines.lastOrNull { it.contains("engine: tune '") }
            ?.substringAfter("engine: tune '")?.substringBefore("'")
        val engine = lines.lastOrNull { it.contains("opened on ") }?.substringAfter("opened on ")
            ?: lines.lastOrNull { it.contains("engine: tune '") }?.substringAfter("-> ")?.substringBefore(" ")
        if (tune != null) out += "channel: $tune${engine?.let { " · engine: ${it.trim()}" } ?: ""}"
        val state = lines.lastOrNull { it.contains("state_changed state=") }
            ?.substringAfter("state_changed state=")?.substringBefore(" ")
        val health = lines.lastOrNull { it.contains("health posMs=") }
        if (state != null) {
            val position = health?.let { POSITION.find(it)?.groupValues?.get(1)?.toLongOrNull() }
            val buffer = health?.let { BUFFER.find(it)?.groupValues?.get(1)?.toLongOrNull() }
            out += buildString {
                append("state: ${state.lowercase(Locale.US)}")
                position?.let { append(" · position ${clockOf(it)}") }
                buffer?.let { append(" · ahead ${"%.1f".format(Locale.ROOT, it / 1000.0)}s") }
            }
        }
        lines.lastOrNull { it.contains("copy: ") }?.let { line ->
            val percent = COPY_PERCENT.find(line)?.groupValues?.get(1)
            val piece = PIECE.find(line)?.groupValues?.get(1)
            if (percent != null) {
                out += "copy: $percent% of realtime" + (piece?.let { " · piece $it" } ?: "")
            }
        }
        lines.lastOrNull { it.contains("timeshift:") }?.let { out += "buffer: ${it.substringAfter("timeshift:").trim()}" }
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
        val stamps = lines.mapNotNull { STAMP.find(it)?.groupValues?.get(1) }
        if (stamps.size >= 2) out += "span: ${stamps.first()}–${stamps.last()} device clock"

        val stalls = lines.count { it.contains("stallWatchdog armed") }
        var frozenMs = 0L
        var afterStall = false
        for (line in lines) {
            if (line.contains("stopped playing (state=")) afterStall = true
            val recovered = FIRST_FRAME.find(line)
            if (afterStall && recovered != null) {
                frozenMs += recovered.groupValues[1].toLongOrNull() ?: 0L
                afterStall = false
            }
        }
        val rewinds = lines.count { it.contains("rewinding its saved copy") }
        val rejoins = lines.count { it.contains("rejoining") }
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
            return "no stalls; the feed held ${rates.minOrNull() ?: 0}% or better"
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

    private val STAMP = Regex("""^(\d{2}-\d{2} \d{2}:\d{2}:\d{2})""")
    private val COPY_PERCENT = Regex("""copy: (\d+)% of realtime""")
    private val PIECE = Regex("""piece (\d+)""")
    private val POSITION = Regex("""posMs=(\d+)""")
    private val BUFFER = Regex("""bufferMs=(\d+)""")
    private val FIRST_FRAME = Regex("""first frame after (\d+)ms""")
}
