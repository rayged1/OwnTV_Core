package tv.own.owntv.core.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone
import tv.own.owntv.core.database.entity.RecordingEntity
import tv.own.owntv.core.download.ServerDownloadTarget
import tv.own.owntv.core.model.RecordingFailure
import tv.own.owntv.core.model.RecordingStatus

/** Pre-roll and post-roll arithmetic, and which recordings were missed or are due. */
class RecordingScheduleTest {

    private val minute = 60_000L
    /** 2026-09-12 21:00 and 22:00 as plain numbers — the arithmetic has no opinion about calendars. */
    private val nine = 1_757_710_800_000L
    private val ten = nine + 60 * minute

    // --- A manual recording: a channel and two times, no guide (#2) ---

    @Test
    fun `a manual window ending after it starts is taken as it is`() {
        assertEquals(nine..ten, RecordingSchedule.manualWindow(nine, ten, now = nine - 30 * minute))
    }

    @Test
    fun `an end before the start rolls to the next day`() {
        // 23:00 to 01:00: the user means tonight into tomorrow, not two hours back in time.
        val eleven = nine + 120 * minute
        val window = RecordingSchedule.manualWindow(eleven, eleven - 22 * 60 * minute, now = nine)
        assertEquals(eleven..(eleven + 120 * minute), window)
    }

    @Test
    fun `the same start and end is a whole day, the most allowed`() {
        val window = RecordingSchedule.manualWindow(ten, ten, now = nine)
        assertEquals(ten..(ten + 24 * 60 * minute), window)
    }

    @Test
    fun `a manual window longer than a day is refused`() {
        assertNull(RecordingSchedule.manualWindow(ten, ten + 25 * 60 * minute + minute, now = nine))
    }

    @Test
    fun `a manual window already under way starts now`() {
        assertEquals((nine + 10 * minute)..ten, RecordingSchedule.manualWindow(nine, ten, now = nine + 10 * minute))
    }

    @Test
    fun `a manual window that has already ended is refused`() {
        assertNull(RecordingSchedule.manualWindow(nine, ten, now = ten))
    }

    @Test
    fun `the times typed are kept when the clocks change`() {
        val zone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
        try {
            fun at(month: Int, day: Int, hour: Int) = Calendar.getInstance().apply { clear(); set(2027, month, day, hour, 0) }.timeInMillis
            // Forward in the night to 28 March, back in the night to 31 October.
            assertEquals(at(Calendar.MARCH, 28, 10) to at(Calendar.MARCH, 28, 11), RecordingSchedule.manualTimes(at(Calendar.MARCH, 27, 12), 1, 600, 660))
            assertEquals(at(Calendar.MARCH, 27, 23) to at(Calendar.MARCH, 28, 5), RecordingSchedule.manualTimes(at(Calendar.MARCH, 27, 12), 0, 1380, 300))
            // 02:30 does not exist in that night.
            RecordingSchedule.manualTimes(at(Calendar.MARCH, 27, 12), 1, 150, 180).let { (start, stop) -> assertEquals(30 * minute, stop - start) }
            val (start, stop) = RecordingSchedule.manualTimes(at(Calendar.OCTOBER, 30, 9), 0, 600, 600)
            assertEquals(start..stop, RecordingSchedule.manualWindow(start, stop, now = start - minute))
        } finally {
            TimeZone.setDefault(zone)
        }
    }

    // --- The recorded window ---

    @Test
    fun `the window is the programme plus its paddings`() {
        val window = RecordingSchedule.windowFor(nine, ten, preRollMinutes = 2, postRollMinutes = 5)
        assertEquals(nine - 2 * minute, window.first)
        assertEquals(ten + 5 * minute, window.last)
    }

    @Test
    fun `no padding records exactly the programme`() {
        val window = RecordingSchedule.windowFor(nine, ten, preRollMinutes = 0, postRollMinutes = 0)
        assertEquals(nine, window.first)
        assertEquals(ten, window.last)
    }

    @Test
    fun `an inexact alarm is compensated for by starting earlier`() {
        // Late is the one direction a recording cannot afford: the missed minutes are the beginning
        // of the programme. Starting early costs disk space, which is the cheaper mistake.
        val exact = RecordingSchedule.windowFor(nine, ten, 1, 3, exactAlarms = true)
        val inexact = RecordingSchedule.windowFor(nine, ten, 1, 3, exactAlarms = false)
        assertTrue(inexact.first < exact.first)
        assertEquals(
            RecordingSchedule.INEXACT_HEAD_START_MINUTES * minute,
            exact.first - inexact.first,
        )
        // The end is unaffected — a late alarm does not make a programme finish later.
        assertEquals(exact.last, inexact.last)
    }

    @Test
    fun `an absurd padding is clamped rather than obeyed`() {
        val window = RecordingSchedule.windowFor(nine, ten, preRollMinutes = 9_999, postRollMinutes = -5)
        assertEquals(nine - RecordingSchedule.MAX_ROLL_MINUTES * minute, window.first)
        assertEquals(ten, window.last)
    }

    @Test
    fun `a guide that ends a programme before it starts still produces a usable window`() {
        // Not hypothetical: providers publish these. A negative window would simply never run.
        val window = RecordingSchedule.windowFor(nine, nine - 10 * minute, 0, 0)
        assertTrue(window.last > window.first)
    }

    private fun row(
        id: Long,
        sourceId: Long = 1,
        start: Long = nine,
        stop: Long = ten,
        status: RecordingStatus = RecordingStatus.SCHEDULED,
    ) = RecordingEntity(
        id = id,
        profileId = 1,
        sourceId = sourceId,
        channelId = id,
        channelName = "Channel $id",
        streamUrl = "http://example.invalid/$id",
        title = "Programme $id",
        programmeStartMs = start,
        programmeStopMs = stop,
        startMs = start,
        stopMs = stop,
        status = status,
    )

    // --- Missed, and when to wake up ---

    @Test
    fun `a scheduled recording whose window has closed has been missed`() {
        assertTrue(RecordingSchedule.hasBeenMissed(row(1), now = ten + 1))
        assertFalse(RecordingSchedule.hasBeenMissed(row(1), now = ten - 1))
    }

    @Test
    fun `a recording that already ran is not missed, whatever the clock says`() {
        assertFalse(RecordingSchedule.hasBeenMissed(row(1, status = RecordingStatus.COMPLETED), now = ten + 1))
        assertFalse(RecordingSchedule.hasBeenMissed(row(1, status = RecordingStatus.FAILED), now = ten + 1))
    }

    @Test
    fun `the wake-up time is the start, or now when the window is already open`() {
        assertEquals(nine, RecordingSchedule.wakeAtFor(row(1), now = nine - 10 * minute))
        // Already begun: wake immediately and record what is left rather than waiting for a moment
        // that has passed.
        val now = nine + 5 * minute
        assertEquals(now, RecordingSchedule.wakeAtFor(row(1), now))
    }

    @Test
    fun `there is nothing to wake up for once the window has closed`() {
        assertNull(RecordingSchedule.wakeAtFor(row(1), now = ten + 1))
        assertNull(RecordingSchedule.wakeAtFor(row(1, status = RecordingStatus.COMPLETED), now = nine - minute))
    }

    @Test
    fun `a failed or missed recording can be retried only while its window is open`() {
        assertTrue(RecordingSchedule.canRetry(row(1, status = RecordingStatus.FAILED), now = ten - 1))
        assertTrue(RecordingSchedule.canRetry(row(1, status = RecordingStatus.MISSED), now = ten - 1))
        assertFalse(RecordingSchedule.canRetry(row(1, status = RecordingStatus.FAILED), now = ten + 1))
        assertFalse(RecordingSchedule.canRetry(row(1, status = RecordingStatus.COMPLETED), now = ten - 1))
    }

    @Test
    fun `one that could not be sent to its server can be sent at any time`() {
        val unsent = row(1, status = RecordingStatus.FAILED).copy(
            filePath = ServerDownloadTarget("nas", listOf("TV"), "News.ts", "TV").store(),
            failure = RecordingFailure.SERVER_UNAVAILABLE, bytes = 80_000,
        )
        assertTrue(RecordingSchedule.canRetry(unsent, now = ten + 1))
        assertTrue(RecordingSchedule.canRetry(unsent.copy(failure = RecordingFailure.NO_SPACE), now = ten + 1))
        assertFalse(RecordingSchedule.canRetry(unsent.copy(bytes = 0), now = ten + 1))
        assertFalse(RecordingSchedule.canRetry(unsent.copy(failure = RecordingFailure.NETWORK), now = ten + 1))
        assertFalse(RecordingSchedule.canRetry(unsent.copy(filePath = "/storage/News.ts"), now = ten + 1))
    }
}
