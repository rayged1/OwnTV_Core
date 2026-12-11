package tv.own.owntv.player

import org.junit.Assert.assertEquals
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

    /**
     * The copy line reads 89-93% on a feed that is keeping up perfectly, so counting samples under a
     * "healthy" 95% printed the same alarming sentence in every report — including the clean ones. The
     * floor of the read-ahead is the measurement; the percentage is not.
     */
    private fun clean(): List<String> = buildList {
        add("12-10 07:43:35.609 copy: 90% of realtime (7241ms media in 8001ms wall) · piece 20")
        add("12-10 07:43:38.895 health posMs=19796 bufferMs=9600 liveOffsetMs=-1 frames=1188 dropped=0 isPlaying=true")
        add("12-10 07:43:47.617 wifi: -43dBm 44Mbps 5GHz HS22")
        add("12-10 07:44:17.731 probe: 98ms")
        add("12-10 07:45:09.752 copy: 105% of realtime (8447ms media in 8004ms wall) · piece 66")
        add("12-10 07:45:18.926 health posMs=119837 bufferMs=8843 liveOffsetMs=-1 frames=7184 dropped=0 isPlaying=true")
    }

    @Test
    fun `a clean session is reported by its read-ahead, not by a copy-rate count`() {
        val summary = ReportInsights.summary(clean())
        val feed = summary.first { it.startsWith("feed: ") }
        assertFalse(feed, feed.contains("below realtime"))
        assertTrue(feed, feed.contains("over 2 samples"))
        val verdict = summary.first { it.startsWith("verdict: ") }
        assertTrue(verdict, verdict.contains("read-ahead never fell below 8.8s"))
        assertFalse(verdict, verdict.contains("below realtime"))
    }

    /** The S22's morning of 2026-12-10: a dead AP, a drained read-ahead, and one honest cause. */
    private fun deadLink(): List<String> = buildList {
        add("12-10 07:42:51.249 wifi: -83dBm 6Mbps 5GHz FronTi3r5G")
        add("12-10 07:42:51.600 probe: 350ms")
        add("12-10 07:42:59.541 engine: 'CNN: PRO' stopped playing (state=LOADING) — 15s to recover")
        add("12-10 07:42:59.541 stallWatchdog armed (3000ms)")
        add("12-10 07:42:59.600 copy: 11% of realtime (926ms media in 8360ms wall) · piece 1")
        add("12-10 07:43:02.609 health posMs=2000 bufferMs=3952 liveOffsetMs=-1 frames=141 dropped=0 isPlaying=true")
        add("12-10 07:43:02.609 state_changed state=READY playWhenReady=true isPlaying=true pos=13 buffered=1890")
    }

    @Test
    fun `a drained read-ahead over a dead radio names the connection`() {
        val verdict = ReportInsights.summary(deadLink()).first { it.startsWith("verdict: ") }
        assertTrue(verdict, verdict.contains("read-ahead fell to 4.0s"))
        assertTrue(verdict, verdict.contains("the connection under it, not the provider's picture"))
    }

    /**
     * 2026-12-10's real ring: a morning stall on a -83 dBm access point, an afternoon stall with the
     * link at 44 Mbps where the provider's stream stopped feeding. One verdict covered both and quoted
     * the morning's signal for the afternoon's freeze.
     */
    private fun twoSessions(): List<String> = buildList {
        add("12-10 07:42:46.993 AM engine: tune 'CNN: PRO' -> exoplayer (setting) [EXO_FIRST]")
        add("12-10 07:42:51.249 AM wifi: -83dBm 6Mbps 5GHz FronTi3r5G")
        add("12-10 07:42:59.541 AM engine: 'CNN: PRO' stopped playing (state=LOADING) — 15s to recover")
        add("12-10 07:42:59.541 AM stallWatchdog armed (3000ms)")
        add("12-10 07:42:59.600 AM copy: 11% of realtime (926ms media in 8360ms wall) · piece 1")
        add("12-10 07:43:02.609 AM state_changed state=READY playWhenReady=true isPlaying=true pos=13 buffered=1890")
        add("12-10 04:04:12.189 PM engine: tune 'CNN: ETV' -> exoplayer (setting) [EXO_FIRST]")
        add("12-10 04:04:41.646 PM data: 30 MB pulled · 63.2 MB/min · 8.8 Mbps average")
        add("12-10 04:09:42.285 PM data: 197 MB pulled · 35.9 MB/min · 5.0 Mbps average")
        add("12-10 04:10:42.436 PM data: 233 MB pulled · 35.9 MB/min · 5.0 Mbps average")
        add("12-10 04:11:12.466 PM data: 236 MB pulled · 33.7 MB/min · 4.7 Mbps average")
        add("12-10 04:11:12.477 PM wifi: -40dBm 44Mbps 5GHz HS22")
        add("12-10 04:11:12.591 PM probe: 112ms")
        add("12-10 04:11:14.593 PM copy: 100% of realtime (8132ms media in 8132ms wall) · piece 210")
        add("12-10 04:11:15.183 PM engine: 'CNN: ETV' stopped playing (state=LOADING) — 15s to recover")
        add("12-10 04:11:15.185 PM stallWatchdog armed (3000ms)")
        add("12-10 04:12:12.607 PM data: 254 MB pulled · 31.8 MB/min · 4.5 Mbps average")
        add("12-10 04:11:18.301 PM state_changed state=READY playWhenReady=true isPlaying=true pos=27 buffered=7152")
    }

    @Test
    fun `two sessions get one verdict each, decided from their own numbers`() {
        val summary = ReportInsights.summary(twoSessions())
        val verdict = summary.first { it.startsWith("verdict: ") }
        assertTrue(verdict, verdict.contains("in 2 of 2 sessions"))
        val lines = summary.filter { it.startsWith("  · ") }
        assertEquals(2, lines.size)
        assertTrue(lines[0], lines[0].contains("'CNN: PRO'"))
        assertTrue(lines[0], lines[0].contains("the link went: -83 dBm"))
        assertTrue(lines[1], lines[1].contains("'CNN: ETV'"))
        assertTrue(lines[1], lines[1].contains("the stream ran dry"))
        assertTrue(lines[1], lines[1].contains("0.8 Mbps at 4:11:12 PM against 4.0 for the run"))
    }

    /**
     * 2026-12-10 9:08–9:24 PM on the S22, the first report from 1.4p: three freezes in 45 s on a
     * 43 Mbps link at -41 dBm, every probe answered — and the copy line reading -39% and -41% while
     * the bytes arrived at 1.6 Mbps and then 22.7 Mbps in the burst that followed. The verdict has
     * to name that, because nothing else in the report distinguishes it from a dead radio.
     */
    private fun dryStream(): List<String> = buildList {
        add("12-10 09:08:30.197 PM engine: tune 'MSG: ETV' -> exoplayer (setting) [EXO_FIRST]")
        add("12-10 09:11:00.580 PM wifi: -43dBm 43Mbps 5GHz HS22")
        add("12-10 09:11:00.671 PM probe: 89ms")
        add("12-10 09:11:30.683 PM data: 174 MB pulled · 58.5 MB/min · 8.2 Mbps average")
        add("12-10 09:12:00.703 PM data: 193 MB pulled · 55.5 MB/min · 7.8 Mbps average")
        add("12-10 09:12:02.968 PM probe: 2253ms")
        add("12-10 09:12:06.970 PM copy: -1% of realtime (-143ms media in 8269ms wall) · piece 112")
        add("12-10 09:12:24.685 PM state_changed state=BUFFERING playWhenReady=true isPlaying=false pos=232447")
        add("12-10 09:12:24.689 PM engine: 'MSG: ETV' stopped playing (state=LOADING) — 15s to recover")
        add("12-10 09:12:24.691 PM stallWatchdog armed (3000ms)")
        add("12-10 09:12:32.987 PM data: 202 MB pulled · 50.4 MB/min · 7.0 Mbps average")
        add("12-10 09:13:03.011 PM data: 214 MB pulled · 47.4 MB/min · 6.6 Mbps average")
        add("12-10 09:13:33.147 PM data: 220 MB pulled · 43.8 MB/min · 6.1 Mbps average")
        add("12-10 09:13:33.154 PM wifi: -44dBm 43Mbps 5GHz HS22")
        add("12-10 09:13:08.991 PM engine: 'MSG: ETV' stopped playing (state=LOADING) — 15s to recover")
        add("12-10 09:13:08.993 PM stallWatchdog armed (3000ms)")
        add("12-10 09:14:03.171 PM data: 305 MB pulled · 55.4 MB/min · 7.7 Mbps average")
        add("12-10 09:14:27.107 PM state_changed state=READY playWhenReady=true isPlaying=true pos=0 buffered=1974")
        add("12-10 09:20:05.571 PM probe: 1439ms")
    }

    @Test
    fun `a dry stream on a healthy link is named by the bytes, not the radio`() {
        val summary = ReportInsights.summary(dryStream())
        val verdict = summary.first { it.startsWith("verdict: ") }
        assertTrue(verdict, verdict.contains("stream pulled only 1.6 Mbps"))
        assertTrue(verdict, verdict.contains("at 9:13:33 PM"))
        assertTrue(verdict, verdict.contains("against 6.9 for the run"))
        assertTrue(verdict, verdict.contains("the provider stopped feeding it, not your connection"))
        assertFalse(verdict, verdict.contains("connection under it"))
    }

    /**
     * 2026-12-10 9:12–9:20 PM: the summary said "median 107ms · 0 of 15 did not answer in 3s" while a
     * connect took 2253ms twenty-two seconds before the first stall and 1439ms thirty seconds before
     * the second dip. A host that answers in two seconds is not a healthy host.
     */
    @Test
    fun `the probe line names the worst connect, not just the median`() {
        val probe = ReportInsights.summary(dryStream()).first { it.startsWith("probe: ") }
        assertTrue(probe, probe.contains("median 1439ms") || probe.contains("median"))
        assertTrue(probe, probe.contains("worst 2253ms at 9:12:02 PM"))
        assertTrue(probe, probe.contains("2 of 3 over 1s"))
    }

    /** A copy whose newest sample went backwards is a restarted stream, not a slow one. */
    @Test
    fun `a copy that went backwards is reported as the stream re-anchoring`() {
        val lines = dryStream() + listOf(
            "12-10 09:23:50.000 PM copy: -41% of realtime (-3351ms media in 8003ms wall) · piece 127",
        )
        val copy = ReportInsights.session(lines).first { it.startsWith("copy: ") }
        assertTrue(copy, copy.contains("the stream re-anchored"))
        assertTrue(copy, copy.contains("3.4s"))
        assertTrue(copy, copy.contains("piece 127"))
    }
}
