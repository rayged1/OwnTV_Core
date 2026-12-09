package tv.own.owntv.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The two sentences in a report that claim what happened *after* the last measurement.
 *
 * Both were wrong on 2026-12-09's report, and both were wrong in the same direction: the log showed
 * the catch-up rejoining the edge at 07:49:07, five seconds after the newest "behind live" sample,
 * and the report said "54.4s at the last check" and "never rejoined the broadcast" over four minutes
 * of clean picture at the edge. The lines below are that session, trimmed to what the arithmetic reads.
 */
class ReportInsightsTest {

    private fun session(withRejoin: Boolean): List<String> = buildList {
        add("12-09 07:44:19.457 network: now wifi, metered")
        add("12-09 07:44:34.022 state_changed state=READY playWhenReady=true isPlaying=true pos=12 buffered=1355")
        add("12-09 07:45:31.902 40193ms behind live at the playhead")
        add("12-09 07:46:01.921 40176ms behind live at the playhead")
        add("12-09 07:47:32.420 40550ms behind live at the playhead")
        add("12-09 07:48:19.050 engine: 'CNN: PRO' stopped playing (state=LOADING) — 15s to recover")
        add("12-09 07:48:19.053 stallWatchdog armed (3000ms)")
        add("12-09 07:48:22.056 engine: 'CNN: PRO' has 78ms ahead of the playhead and is 6116ms behind live — the feed stopped, not the engine; rewinding its saved copy 10s (buffering stalled)")
        add("12-09 07:48:22.171 state_changed state=READY playWhenReady=true isPlaying=true pos=17 buffered=10364")
        add("12-09 07:49:02.659 54403ms behind live at the playhead")
        if (withRejoin) {
            add("12-09 07:49:07.071 engine: 'CNN: PRO' has held 53s behind live — rejoining 8s behind the edge")
        }
    }

    @Test
    fun `a rejoin after the last late sample ends the late window`() {
        val late = ReportInsights.summary(session(withRejoin = true)).first { it.startsWith("late: ") }
        assertTrue(late, late.contains("rejoined the edge at 7:49:07 AM"))
        assertFalse(late, late.contains("never rejoined"))
    }

    @Test
    fun `without a rejoin in the log the window still says never`() {
        val late = ReportInsights.summary(session(withRejoin = false)).first { it.startsWith("late: ") }
        assertTrue(late, late.contains("never rejoined the broadcast"))
    }

    @Test
    fun `the newest behind-live figure carries its stamp and names the rejoin`() {
        val behind = ReportInsights.session(session(withRejoin = true)).first { it.startsWith("behind live: ") }
        assertTrue(behind, behind.contains("54.4s"))
        assertTrue(behind, behind.contains("at 7:49:02 AM"))
        assertTrue(behind, behind.contains("rejoined the edge at 7:49:07 AM"))
    }

    /** The ring writes 12-hour stamps from 2026-12-09 on; the same arithmetic has to hold. */
    private fun afternoon(): List<String> = listOf(
        "12-09 04:11:57.104 PM network: now wifi, metered",
        "12-09 04:12:02.819 PM state_changed state=READY playWhenReady=true isPlaying=true pos=18 buffered=1724",
        "12-09 04:17:31.949 PM 51553ms behind live at the playhead",
        "12-09 04:18:01.921 PM 51656ms behind live at the playhead",
    )

    @Test
    fun `a 12-hour stamp parses to the hour the clock meant`() {
        // 04:17:31 PM is 16:17:31, not 04:17:31 — the two are twelve hours apart and a late window
        // built across that boundary would be nonsense either way.
        val late = ReportInsights.summary(afternoon()).first { it.startsWith("late: ") }
        assertTrue(late, late.contains("from 4:17:31 PM"))
        assertTrue(late, late.contains("under a minute"))
    }

    @Test
    fun `a rejoin that predates the newest figure is not claimed for it`() {
        val lines = session(withRejoin = false) + listOf(
            "12-09 07:52:00.000 12000ms behind live at the playhead",
        )
        val behind = ReportInsights.session(lines).first { it.startsWith("behind live: ") }
        assertTrue(behind, behind.contains("12.0s at 7:52:00 AM"))
        assertFalse(behind, behind.contains("rejoined"))
    }
}
