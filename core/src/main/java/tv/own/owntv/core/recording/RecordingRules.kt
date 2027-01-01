package tv.own.owntv.core.recording

import tv.own.owntv.core.R
import tv.own.owntv.core.live.StreamRefusal
import tv.own.owntv.core.model.RecordingFailure
import tv.own.owntv.core.model.RecordingStatus
import tv.own.owntv.core.storage.StorageAccess
import java.util.Locale

/**
 * Every decision the recorder makes that is arithmetic rather than I/O, kept apart from it so each
 * one can be tested without a network, a disk or a clock.
 *
 * [RecordingEngine] does the reading and writing; this says what the reading and writing *mean*.
 */
object RecordingRules {
    fun canSchedule(status: RecordingStatus?): Boolean = status == null || status == RecordingStatus.FAILED ||
        status == RecordingStatus.MISSED || status == RecordingStatus.CANCELLED

    /**
     * The floor free space may not fall through, 500 MB.
     *
     * Not zero, and never an eviction: a recording that runs out of room **stops and says so**,
     * keeping everything it captured, and it never deletes a download or another recording to make
     * space. Leaving half a gigabyte behind is what stops a full volume from taking the rest of
     * the device down with it.
     */
    const val RESERVE_BYTES = 500L * 1024L * 1024L

    /** HTTP 458 — "your account's session is already in use", the same code the player treats as BUSY. */
    const val SESSION_LIMIT_CODE = 458

    /**
     * Less than this is not a recording. One six-second segment of even an audio-only channel is
     * about 48 kB; recordings that were only playlist text were 12 and 20 kB and were shown as ready to watch.
     */
    const val MIN_PLAYABLE_BYTES = 32L * 1024L

    /** The beginning of an HTML page or a JSON message: text that starts with one of their brackets. */
    fun looksLikePage(start: String): Boolean {
        val text = start.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        return (text.startsWith('<') || text.startsWith('{')) &&
            text.none { it == '\uFFFD' || (it < ' ' && it !in "\t\r\n") }
    }

    /** True while there is still room to write. [freeBytes] is the target volume's usable space. */
    fun hasSpace(freeBytes: Long): Boolean = freeBytes > RESERVE_BYTES

    /**
     * **The stop condition.** A live stream never returns end-of-body, so this — and nothing else —
     * is what ends a recording: the wall clock reaching the window's end.
     */
    fun shouldStop(now: Long, stopMs: Long): Boolean = now >= stopMs

    /**
     * Whether a recording has run so far past its stop time that it must be cut off rather than
     * asked to stop politely.
     *
     * [shouldStop] is checked between reads, so a socket that has gone quiet without closing would
     * otherwise hold a recording open forever — the read blocks and the clock is never consulted
     * again. This is the backstop the drain loop uses, and it is why the stop is reliable rather
     * than merely likely.
     */
    fun isOverrunning(now: Long, stopMs: Long): Boolean = now >= stopMs + OVERRUN_GRACE_MS

    /**
     * What a recording that could not start should be recorded as.
     *
     * Always [RecordingStatus.MISSED], never FAILED: nothing was written, the programme has gone,
     * and the difference matters to the user — FAILED invites a retry that cannot work.
     */
    fun missedBecause(reason: StreamRefusal): RecordingFailure = when (reason) {
        // Both mean "the provider had nothing left to give", and they read differently only because
        // one-connection accounts are the common case and deserve their own sentence.
        StreamRefusal.SINGLE_CONNECTION -> RecordingFailure.NO_CONNECTION
        StreamRefusal.ALL_IN_USE -> RecordingFailure.CLASH
        StreamRefusal.RESERVED_FOR_WATCHING -> RecordingFailure.NO_CONNECTION
    }

    /**
     * How a recording that actually ran should be closed out.
     *
     * **Any real amount of video is a success** — at least [MIN_PLAYABLE_BYTES]. A `.ts` file is playable to whatever point it reached, so
     * ten minutes of a programme that dropped is a recording the user can watch, not a failure — and
     * marking it FAILED would hide a file that is on disk. One that ran out of room keeps that reason
     * beside it: the programme is cut short for good, and the user has to know why.
     *
     * Less than that is a failure whatever the reason: there is no programme to offer.
     */
    fun outcomeOf(bytes: Long, failure: RecordingFailure): Pair<RecordingStatus, RecordingFailure> = when {
        bytes >= MIN_PLAYABLE_BYTES -> RecordingStatus.COMPLETED to
            (if (failure == RecordingFailure.NO_SPACE) failure else RecordingFailure.NONE)
        failure != RecordingFailure.NONE -> RecordingStatus.FAILED to failure
        else -> RecordingStatus.FAILED to RecordingFailure.STREAM_UNAVAILABLE
    }

    /**
     * How long to wait before reconnecting after attempt [attempt], capped so a channel that is down
     * for an hour is still retried every half minute rather than once more at bedtime.
     */
    fun retryDelayMs(attempt: Int): Long =
        (RETRY_BASE_MS * attempt).coerceAtMost(RETRY_MAX_MS)

    /** Whether a connection that lasted [ranMs] was a good one, so that the next drop is waited out briefly again. */
    fun wasHealthy(ranMs: Long): Boolean = ranMs >= HEALTHY_MS

    /** Reasons that will be the same in three seconds, so connecting again is pointless. */
    fun isFinal(failure: RecordingFailure): Boolean = when (failure) {
        RecordingFailure.NO_SPACE, RecordingFailure.ENCRYPTED, RecordingFailure.DRM_PROTECTED,
        RecordingFailure.SEPARATE_SOUND -> true
        else -> false
    }

    /**
     * Whether a recording cut off from outside stays open to be picked up again. The system may stop the
     * work at any moment; as long as the programme runs, that is an interruption and not its end. A stop
     * by the user is the end.
     */
    fun staysOpen(stoppedByUser: Boolean, now: Long, stopMs: Long): Boolean = !stoppedByUser && !shouldStop(now, stopMs)

    /**
     * The file one recording is written to, relative to the `TV/` folder:
     * `BBC One - The Nine O'Clock News - 2026-09-12 21-00.ts`.
     *
     * The channel and the date are in the name because a file manager sorts by name and a user
     * looking for last Tuesday's news has nothing else to go on — and because two showings of the
     * same programme must not overwrite each other. `.ts` and not `.mp4` on purpose: a `.ts` is
     * playable while it is still being written and survives being cut off, which is exactly what an
     * interrupted recording is.
     */
    fun fileName(channelName: String, title: String, startMs: Long): String {
        val stamp = java.text.SimpleDateFormat(STAMP_PATTERN, Locale.US).format(java.util.Date(startMs))
        val stem = StorageAccess.sanitize(
            listOf(channelName, title).filter { it.isNotBlank() }.joinToString(" - ").ifBlank { "recording" },
        )
        return "$stem - $stamp.ts"
    }

    /**
     * What a **muxed** recording is called, given the name [fileName] chose.
     *
     * A DASH recording whose audio and video arrived separately comes out of the muxer as an MP4, so
     * it must not keep the `.ts` name: `.ts` is chosen above because a transport stream is playable
     * while it is still being written and survives being cut off, and neither is true of this file.
     * A file manager, a media scanner and an external player all go by the extension.
     */
    fun muxedNameOf(name: String): String = "${name.substringBeforeLast('.', name)}$MUXED_EXTENSION"

    /**
     * The name of the [number]th file of a recording that needed more than one: `… 21-00 (2).ts`. Part of
     * the format: this is how the other files of a recording are found again after a crash.
     */
    fun partName(name: String, number: Int, extension: String): String =
        "${name.substringBeforeLast('.', name)} ($number).$extension"

    /**
     * How large one file on the volume behind [path] may get before a recording goes on in the next, or null
     * for no limit. [mounts] is `/proc/mounts`. FAT32 takes just under 4 GiB; the margin is for the segment
     * being written. Android often hides the volume's kind behind its own layer. Its name is then looked for
     * among the raw mounts, and when that says nothing the drive's refusal decides (see [RecordingOutput]).
     */
    fun fileLimitFor(path: String, mounts: String): Long? {
        val folders = path.split('/').filter { it.isNotEmpty() }
        val fat = mounts.lineSequence().map { it.split(' ') }.filter { it.size > 2 && it[2] in FAT32_TYPES }.any { (_, at) ->
            val mount = at.split('/').filter { it.isNotEmpty() }
            mount.isNotEmpty() && (folders.take(mount.size) == mount ||
                (folders.firstOrNull() == "storage" && folders.getOrNull(1) == mount.last()))
        }
        return if (fat) FAT32_PART_BYTES else null
    }

    /**
     * The sentence shown on a recording that failed or was missed, or null when there is nothing to
     * explain. Lives in core because both apps show the same list and a reason worded two ways is a
     * reason the user cannot compare.
     */
    fun displayTextOf(failure: RecordingFailure, res: android.content.res.Resources): String? = when (failure) {
        RecordingFailure.NONE -> null
        RecordingFailure.NO_SPACE -> res.getString(R.string.recording_failed_no_space)
        RecordingFailure.NO_CONNECTION -> res.getString(R.string.recording_failed_no_connection)
        RecordingFailure.CLASH -> res.getString(R.string.recording_failed_clash)
        RecordingFailure.NETWORK -> res.getString(R.string.recording_failed_network)
        RecordingFailure.STREAM_UNAVAILABLE -> res.getString(R.string.recording_failed_unavailable)
        RecordingFailure.CHANNEL_GONE -> res.getString(R.string.recording_failed_channel_gone)
        RecordingFailure.ENCRYPTED -> res.getString(R.string.recording_failed_encrypted)
        RecordingFailure.DRM_PROTECTED -> res.getString(R.string.recording_failed_drm)
        RecordingFailure.METERED_CONNECTION -> res.getString(R.string.recording_failed_metered)
        RecordingFailure.FOLDER_UNAVAILABLE -> res.getString(R.string.content_downloads_reason_folder)
        RecordingFailure.SERVER_UNAVAILABLE -> res.getString(R.string.sync_error_unreachable)
        RecordingFailure.SEPARATE_SOUND -> res.getString(R.string.recording_failed_separate_sound)
        RecordingFailure.UNKNOWN -> res.getString(R.string.recording_failed_unknown)
    }

    /** What a muxed recording is, as opposed to the `.ts` a live recording normally gets. */
    private const val MUXED_EXTENSION = ".mp4"

    private val FAT32_TYPES = setOf("vfat", "msdos")
    internal const val FAT32_PART_BYTES = 3_900_000_000L

    private const val HEALTHY_MS = 60_000L
    private const val RETRY_BASE_MS = 3_000L
    private const val RETRY_MAX_MS = 30_000L
    private const val STAMP_PATTERN = "yyyy-MM-dd HH-mm"

    /** How far past its stop time a recording may run before it is cancelled outright. */
    private const val OVERRUN_GRACE_MS = 15_000L
}
