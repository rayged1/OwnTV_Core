package tv.own.owntv.core.recording

import tv.own.owntv.core.database.entity.RecordingEntity
import tv.own.owntv.core.download.isServerDownload
import tv.own.owntv.core.live.CatchupWindow
import tv.own.owntv.core.model.RecordingFailure
import tv.own.owntv.core.model.RecordingStatus
import java.util.Calendar

/**
 * When a recording should actually run, and which ones get in each other's way.
 *
 * Arithmetic only — no `AlarmManager`, no database, no clock of its own — so every rule here can be
 * checked in a unit test. [RecordingScheduler] does the Android part.
 */
object RecordingSchedule {

    /** Minutes before the programme starts, and after it ends, by default. */
    const val DEFAULT_PRE_ROLL_MINUTES = 1
    const val DEFAULT_POST_ROLL_MINUTES = 3

    /** The most either padding may be set to. Beyond this a padding is a second recording. */
    const val MAX_ROLL_MINUTES = 30

    /**
     * How long "record what I'm watching" runs on a channel with **no guide data**.
     *
     * With a programme on screen the recording ends when that programme does, padding included.
     * Without one there is nothing to end on, and a recording with no end time fills the disk — so it
     * gets a generous fixed run instead. Two hours covers a film or a match, and the user can stop it
     * at any moment from the player or the Recordings screen, which is the normal way it ends.
     */
    const val NO_GUIDE_RUNTIME_MINUTES = 120

    /**
     * The extra head start taken when exact alarms are not available.
     *
     * Without `SCHEDULE_EXACT_ALARM` the alarm is inexact and Android may run it minutes late — and
     * late is the one direction a recording cannot afford, because the missed minutes are the
     * beginning of the programme. Starting early costs disk space; starting late costs the opening.
     */
    const val INEXACT_HEAD_START_MINUTES = 3

    /**
     * The window to record, from the programme's own guide times.
     *
     * Both paddings exist because EPG times drift: providers round to five minutes, programmes
     * overrun, and a guide that is ninety seconds out is entirely ordinary. The padding is what turns
     * "the guide said 21:00" into "the programme is on the recording".
     */
    fun windowFor(
        programmeStartMs: Long,
        programmeStopMs: Long,
        preRollMinutes: Int = DEFAULT_PRE_ROLL_MINUTES,
        postRollMinutes: Int = DEFAULT_POST_ROLL_MINUTES,
        exactAlarms: Boolean = true,
    ): LongRange {
        val head = preRollMinutes.coerceIn(0, MAX_ROLL_MINUTES) +
            if (exactAlarms) 0 else INEXACT_HEAD_START_MINUTES
        val tail = postRollMinutes.coerceIn(0, MAX_ROLL_MINUTES)
        val start = programmeStartMs - head * MINUTE_MS
        // A guide that lists a stop at or before its start is not unheard of. One minute of recording
        // is a truthful "we tried"; a negative window would never run at all.
        val stop = maxOf(programmeStopMs + tail * MINUTE_MS, start + MINUTE_MS)
        return start..stop
    }

    /** What the clock reads [minutes] after midnight, [dayOffset] days from [nowMs]'s day, also when the clocks change. */
    fun clockTime(nowMs: Long, dayOffset: Int, minutes: Int): Long = Calendar.getInstance().apply {
        timeInMillis = nowMs
        add(Calendar.DAY_OF_YEAR, dayOffset)
        set(Calendar.HOUR_OF_DAY, minutes / 60)
        set(Calendar.MINUTE, minutes % 60)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    /** [manualWindow] from the clock times typed for one day; an end at or before the start is read off the next day's clock. */
    fun manualTimes(nowMs: Long, dayOffset: Int, startMinutes: Int, stopMinutes: Int): Pair<Long, Long> {
        val start = clockTime(nowMs, dayOffset, startMinutes)
        if (stopMinutes <= startMinutes) return start to clockTime(nowMs, dayOffset + 1, stopMinutes)
        val stop = clockTime(nowMs, dayOffset, stopMinutes)
        // A start in the hour the clocks skip lands an hour later, at or behind the stop.
        return start to if (stop > start) stop else start + (stopMinutes - startMinutes) * MINUTE_MS
    }

    /**
     * The window for a **manual** recording — a channel and two clock times the user picked, with no
     * guide behind them (#2). An end at or before the start means the next day ("23:00 to 01:00"), so
     * the longest is a whole day (25 hours when the clocks go back). A window already under way starts now; one already over is null.
     */
    fun manualWindow(startMs: Long, stopMs: Long, now: Long): LongRange? {
        val stop = if (stopMs <= startMs) stopMs + DAY_MS else stopMs
        if (stop - startMs > DAY_MS + 60 * MINUTE_MS || stop <= now) return null
        return maxOf(startMs, now)..stop
    }

    /**
     * Is this a **catch-up** recording — a programme that has already aired, being pulled from the
     * provider's archive now — rather than a live one waiting for its moment?
     *
     * Derived rather than stored, and the derivation is true by construction: a catch-up recording's
     * window begins *after* the programme it captures has ended, which can never be the case for a
     * live one. That is why [RecordingEntity] keeps two windows.
     *
     * It matters to the recorder because a finite source **ends**. An archive stream returns
     * end-of-body when it has served the whole programme, and a live stream never does — so the same
     * end-of-body is "finished" for one and "the provider dropped us, reconnect" for the other.
     */
    fun isCatchUp(recording: RecordingEntity): Boolean = recording.programmeStopMs <= recording.startMs

    /**
     * The window for recording a past programme from the archive: starting **now**, and running for
     * as long as the programme itself did.
     *
     * No pre-roll and no post-roll. Those exist to absorb EPG drift at the live edge; an archive
     * request already names the exact times it wants, and padding here would only record the end of
     * the previous programme.
     */
    fun catchUpWindowFor(programmeStartMs: Long, programmeStopMs: Long, now: Long): LongRange {
        val duration = (programmeStopMs - programmeStartMs).coerceAtLeast(MINUTE_MS)
        // A slack tail so a server that streams the archive slower than real time is not cut off
        // mid-programme. The recording ends on `#EXT-X-ENDLIST` or end-of-body long before this.
        return now..(now + duration + ARCHIVE_SLACK_MS)
    }

    /**
     * Can this programme still be fetched from [catchupDays] of archive? A provider that keeps seven
     * days has nothing to offer for last month, and a programme that has not finished airing is not
     * in the archive yet.
     */
    fun isWithinArchive(programmeStopMs: Long, catchupDays: Int, now: Long): Boolean {
        if (programmeStopMs > now) return false
        return programmeStopMs >= now - CatchupWindow.days(catchupDays) * DAY_MS
    }

    /**
     * A scheduled recording whose window has closed without it ever running — the app was off, or
     * the device was. There is nothing to retry, so it becomes MISSED with a reason rather than
     * sitting in the list forever claiming it is about to start.
     */
    fun hasBeenMissed(recording: RecordingEntity, now: Long): Boolean =
        recording.status == RecordingStatus.SCHEDULED && now >= recording.stopMs

    /**
     * When to wake up for this recording — its start, or right now if it is already overdue but its
     * window is still open. Null when there is nothing left to wake up for.
     */
    fun wakeAtFor(recording: RecordingEntity, now: Long): Long? = when {
        recording.status != RecordingStatus.SCHEDULED -> null
        now >= recording.stopMs -> null
        else -> maxOf(recording.startMs, now)
    }

    /**
     * Whether Retry on a failed or missed recording can still do anything: record, while its window is
     * open, or send what was recorded to its server at any time. Otherwise it would only be closed out as
     * missed again.
     */
    fun canRetry(recording: RecordingEntity, now: Long): Boolean =
        (recording.status == RecordingStatus.FAILED || recording.status == RecordingStatus.MISSED) &&
            (now < recording.stopMs || isUnsent(recording))

    /** Recorded, but its server was away or full: the recording still waits on this device. */
    fun isUnsent(recording: RecordingEntity): Boolean =
        recording.status == RecordingStatus.FAILED && isServerDownload(recording.filePath) &&
            (recording.failure == RecordingFailure.SERVER_UNAVAILABLE || recording.failure == RecordingFailure.NO_SPACE) &&
            recording.bytes >= RecordingRules.MIN_PLAYABLE_BYTES

    private const val MINUTE_MS = 60_000L
    private const val DAY_MS = 24 * 60 * MINUTE_MS

    /**
     * Extra time allowed on an archive fetch beyond the programme's own length. The recording
     * normally ends well inside it, on `#EXT-X-ENDLIST` or end-of-body; this only protects a server
     * that serves the archive slower than real time.
     */
    private const val ARCHIVE_SLACK_MS = 10 * MINUTE_MS
}
