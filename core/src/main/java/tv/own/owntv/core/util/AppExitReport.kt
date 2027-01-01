package tv.own.owntv.core.util

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import tv.own.owntv.core.network.HttpClient
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Why the app was closed the last times, as Android itself recorded it.
 *
 * [CrashRecorder] only sees a Java exception. A crash in native code (libmpv, a decoder), a hang and a
 * kill by the system end the process without one, so a report about "the app closes itself" used to hold
 * nothing about it. Android 11 and later keep the reason, and for a native crash (12 and later) or a hang
 * also where it happened.
 *
 * Only thread and function names, the signal and the abort message are taken from Android's crash file.
 * Its memory and log sections can hold stream addresses and are never read.
 */
object AppExitReport {

    private const val MAX_EXITS = 8
    private const val MAX_FRAMES = 40

    /** The recorded exits of the app's main process, newest first; null when there are none to tell. */
    fun read(context: Context): String? =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) null else runCatching { readExits(context) }.getOrNull()

    @RequiresApi(Build.VERSION_CODES.R)
    private fun readExits(context: Context): String? {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return null
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        return manager.getHistoricalProcessExitReasons(context.packageName, 0, 0)
            .filter { it.processName == context.packageName && !isUpdate(it.reason) }
            .take(MAX_EXITS)
            .joinToString("\n") { exit ->
                buildString {
                    append("[${stamp.format(Date(exit.timestamp))}] ${reasonName(exit.reason)} · status ${exit.status} · importance ${exit.importance}")
                    exit.description?.takeIf { it.isNotBlank() }?.let { append("\n  ${HttpClient.redactUrl(it)}") }
                    runCatching { trace(exit) }.getOrNull()?.let { append("\n").append(it.prependIndent("  ")) }
                }
            }
            .takeIf { it.isNotBlank() }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun trace(exit: ApplicationExitInfo): String? = when {
        exit.reason == ApplicationExitInfo.REASON_ANR ->
            exit.traceInputStream?.bufferedReader()?.useLines(::mainThreadOf)
        // Android 11 keeps no file for a native crash.
        exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            exit.traceInputStream?.use { nativeCrashOf(it.readBytes()) }
        else -> null
    }

    /** An update closes the app every time and says nothing about a fault: 15 and 16 are its two reasons. */
    private fun isUpdate(reason: Int) = reason == 15 || reason == 16

    /** By number, because the later ones have no constant on the oldest Android that has this list. */
    internal fun reasonName(reason: Int): String = when (reason) {
        1 -> "EXIT_SELF"
        2 -> "SIGNALED"
        3 -> "LOW_MEMORY"
        4 -> "CRASH"
        5 -> "CRASH_NATIVE"
        6 -> "ANR"
        7 -> "INITIALIZATION_FAILURE"
        8 -> "PERMISSION_CHANGE"
        9 -> "EXCESSIVE_RESOURCE_USAGE"
        10 -> "USER_REQUESTED"
        11 -> "USER_STOPPED"
        12 -> "DEPENDENCY_DIED"
        13 -> "OTHER"
        14 -> "FREEZER"
        else -> "REASON_$reason"
    }

    /** The main thread's stack from Android's hang file, which lists every thread, blank lines between. */
    internal fun mainThreadOf(lines: Sequence<String>): String? =
        lines.dropWhile { !it.startsWith("\"main\"") }
            .takeWhile { it.isNotBlank() }
            .take(MAX_FRAMES)
            .joinToString("\n") { it.trim() }
            .takeIf { it.isNotBlank() }

    /**
     * Signal, abort message and the crashing thread's stack from Android's `Tombstone` protobuf
     * (`system/core/debuggerd/proto/tombstone.proto`); the numbers are its field numbers.
     */
    internal fun nativeCrashOf(tombstone: ByteArray): String? {
        val fields = protoFields(tombstone)
        val crashedThread = fields.firstOrNull { it.number == 6 }?.value
        val signal = fields.firstOrNull { it.number == 10 }?.bytes?.let(::protoFields).orEmpty()
        val thread = fields.asSequence().filter { it.number == 16 }
            .mapNotNull { entry -> entry.bytes?.let(::protoFields) }
            .firstOrNull { entry -> entry.firstOrNull { it.number == 1 }?.value == crashedThread }
            ?.firstOrNull { it.number == 2 }?.bytes?.let(::protoFields).orEmpty()
        val lines = buildList {
            signal.text(2)?.let { add("signal: $it ${signal.text(4).orEmpty()}".trim()) }
            fields.text(14)?.let { add("abort: ${HttpClient.redactUrl(it)}") } // a library may name the stream in it
            thread.text(2)?.let { add("thread: $it") }
            thread.filter { it.number == 4 }.take(MAX_FRAMES).forEachIndexed { i, field ->
                val frame = field.bytes?.let(::protoFields).orEmpty()
                val offset = frame.firstOrNull { it.number == 1 }?.value ?: 0L
                val library = frame.text(6)?.substringAfterLast('/').orEmpty()
                add("#$i ${java.lang.Long.toHexString(offset)} $library ${frame.text(4).orEmpty()}".trim())
            }
        }
        return lines.joinToString("\n").takeIf { it.isNotBlank() }
    }

    private class ProtoField(val number: Int, val value: Long?, val bytes: ByteArray?)

    private fun List<ProtoField>.text(number: Int): String? =
        firstOrNull { it.number == number }?.bytes?.decodeToString()?.takeIf { it.isNotBlank() }

    /** One protobuf message's fields; throws on a damaged file, which [readExits] turns into "no trace". */
    private fun protoFields(message: ByteArray): List<ProtoField> {
        var at = 0
        fun varint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                val b = message[at++].toInt()
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
            }
        }
        fun take(count: Int): ByteArray = message.copyOfRange(at, at + count).also { at += count }
        return buildList {
            while (at < message.size) {
                val tag = varint().toInt()
                val number = tag ushr 3
                when (tag and 7) {
                    0 -> add(ProtoField(number, varint(), null))
                    1 -> add(ProtoField(number, null, take(8)))
                    2 -> add(ProtoField(number, null, take(varint().toInt())))
                    5 -> add(ProtoField(number, null, take(4)))
                    else -> error("Unknown wire type")
                }
            }
        }
    }
}
