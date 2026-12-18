package tv.own.owntv.player

import dev.jdtech.mpv.MPVLib.MpvEndFileReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tv.own.owntv.core.files.LocalFile
import tv.own.owntv.core.files.LocalFileKind

/**
 * The mpv engine driven end to end through [MpvCore]: what [OwnTVPlayer] does with mpv's END_FILE —
 * the stop credits that tell our own stops from failures, the live reconnect budget, and the film
 * paths (mid-stream reload, hand-over to ExoPlayer).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MpvEngineTest {
    private lateinit var h: MpvHarness

    @Before
    fun setUp() {
        h = MpvHarness()
    }

    @Test
    fun lateEndFromPreviousEntryCannotResetReplacement() {
        h.playFilm(F1)
        val old = h.core.entry
        h.playFilm(F2)
        val reset = h.player.surfaceResetToken.value
        repeat(2) { h.core.taggedEnd(old) }
        h.advance(OwnTVPlayer.CORE_RESET_SETTLE_MS + 100)
        assertEquals(reset, h.player.surfaceResetToken.value)
    }

    @Test
    fun lateLoadedCannotOpenReplacement() {
        h.playFilm(F1)
        val old = h.core.entry
        h.playFilm(F2)
        val reset = h.player.surfaceResetToken.value
        h.core.taggedLoaded(old)
        h.core.taggedEnd(h.core.entry)
        h.advance(OwnTVPlayer.CORE_RESET_SETTLE_MS + 100)
        assertTrue(h.player.surfaceResetToken.value > reset)
    }

    @Test
    fun releaseInterruptsBlockedStopBeforeDestroy() {
        h.playLive(A)
        val old = h.core
        val gate = java.util.concurrent.CountDownLatch(1)
        old.holdStop = gate
        try {
            h.player.stop()
            assertTrue(old.enteredStop.await(2, java.util.concurrent.TimeUnit.SECONDS))
            h.player.release()
            assertTrue(old.disposed.await(2, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(1, old.stops)
        } finally {
            gate.countDown()
        }
    }

    @Test
    fun rejectedReplacementLeavesNoStopCredit() {
        h.playLive(A)
        h.opened()
        h.core.rejectLoad = true
        h.playLive(B)
        val field = OwnTVPlayer::class.java.getDeclaredField("pendingStopEndFiles").apply { isAccessible = true }
        assertEquals(0, (field.get(h.player) as PendingStopCredits).peek())
    }

    // --- END_FILE classification ------------------------------------------------------------------

    @Test
    fun zapEndFileIsAbsorbedByItsStopCredit() {
        h.playLive(A)
        h.opened()
        h.playLive(B)
        assertEquals(listOf(A, B), h.core.loads)
        // The old channel's END_FILE arrives after the new loadfile, even reading as an error: the
        // credit the loadfile took absorbs it.
        h.core.endFile(MpvEndFileReason.ERROR, -13)
        h.opened()
        h.advance(QUIET_MS)
        assertEquals(listOf(A, B), h.core.loads)
        assertNull(h.player.error.value)
    }

    @Test
    fun stopReasonWithNoCreditIsNotAFailure() {
        h.playLive(A)
        h.opened()
        h.core.endFile(MpvEndFileReason.STOP)
        h.advance(QUIET_MS)
        assertEquals(listOf(A), h.core.loads)
        assertNull(h.player.error.value)
    }

    @Test
    fun fileLoadedOfThePreviousChannelReachingMainAfterAZapIsNotTheNewOnes() {
        h.playLive(A)
        // A's FILE_LOADED leaves mpv's event thread; before the main thread gets to it, the user zaps.
        h.core.props["track-list/count"] = 1
        h.core.props["track-list/0/type"] = "audio"; h.core.props["track-list/0/id"] = 1
        h.core.fileLoaded()
        h.player.play(B, isLive = true)
        h.settle()
        assertEquals("B has listed no track of its own yet", 0, h.player.audioCount.value)
        assertEquals(listOf(A, B), h.core.loads)
    }

    // --- live reconnect budget ----------------------------------------------------------------------

    @Test
    fun liveDroppingMidPlayReconnectsSixTimesThenShowsLostConnection() {
        h.playLive(A)
        h.opened()
        repeat(OwnTVPlayer.MAX_LIVE_RECONNECTS) { attempt ->
            h.core.endFile(MpvEndFileReason.EOF)
            h.settle() // handled on the main thread
            assertTrue(h.player.buffering.value)
            h.advance(OwnTVPlayer.LIVE_RECONNECT_DELAY_MS)
            assertEquals("reconnect ${attempt + 1}", attempt + 2, h.core.loads.size)
            h.opened(positionSecs = 2L + attempt)
        }
        h.core.endFile(MpvEndFileReason.EOF)
        h.advance(OwnTVPlayer.LIVE_RECONNECT_DELAY_MS * 2)
        assertEquals(1 + OwnTVPlayer.MAX_LIVE_RECONNECTS, h.core.loads.size)
        assertEquals(PlaybackFailure.LostConnection, h.player.error.value)
        assertFalse(h.player.buffering.value)
    }

    // --- films ----------------------------------------------------------------------------------------

    /** The next-episode card and the end-credits card read this title; without it neither appears. */
    @Test
    fun episodeQueueNamesTheNextEpisode() {
        val episodes = listOf("S1 E1", "S1 E2").map { PlaylistItem("http://example.test/$it.mkv", MediaMeta(title = it)) }
        h.player.playEpisodes(episodes, startIndex = 0)
        h.settle()
        assertEquals("S1 E2", h.player.nextUpTitle.value)

        h.player.next()
        h.settle()
        assertEquals(null, h.player.nextUpTitle.value)
    }

    /** A video after a track leaves the audio-only mode the track switched on, with no help from the app. */
    @Test
    fun videoAfterAnAudioTrackLeavesAudioOnly() {
        val file = LocalFile("/music/track.mp3", "track.mp3", LocalFileKind.AUDIO)
        h.player.playEpisodes(listOf(PlaylistItem(file.location, MediaMeta(title = "track", kind = MediaKind.AUDIO, localFile = file))), 0)
        h.settle()
        assertTrue(h.player.audioOnly.value)

        h.player.playEpisodes(listOf(PlaylistItem("http://example.test/film.mkv", MediaMeta(title = "film"))), 0)
        h.settle()
        assertFalse(h.player.audioOnly.value)
    }

    @Test
    fun localAudioQueueContinuesWithoutAVideoSurface() {
        val tracks = listOf("first.mp3", "second.flac").map { name ->
            val file = LocalFile("/music/$name", name, LocalFileKind.AUDIO)
            PlaylistItem(file.location, MediaMeta(title = file.title, kind = MediaKind.AUDIO, localFile = file))
        }
        h.player.detachSurface()
        h.player.playEpisodes(tracks, startIndex = 0)
        h.settle()
        assertEquals(listOf(tracks[0].url), h.core.loads)
        assertTrue(h.player.audioOnly.value)
        assertTrue(h.player.audioOnlyMedia.value)
        assertTrue(h.player.nav.value.hasNext)

        h.player.next()
        h.settle()
        assertEquals(tracks.map { it.url }, h.core.loads)
        assertEquals(tracks[1].meta, h.player.currentMeta.value)
        assertTrue(h.player.nav.value.hasPrev)
        assertFalse(h.player.nav.value.hasNext)
    }

    @Test
    fun localAudioAppliesShuffleAndRepeatAtNaturalEnd() {
        val tracks = listOf("first.mp3", "second.flac", "third.m4a").map { name ->
            val file = LocalFile("/music/$name", name, LocalFileKind.AUDIO)
            PlaylistItem(file.location, MediaMeta(title = file.title, kind = MediaKind.AUDIO, localFile = file))
        }
        h.player.detachSurface()
        h.player.playEpisodes(tracks, startIndex = 2)
        h.player.toggleAudioShuffle()
        h.player.cycleAudioRepeat()
        h.settle()

        val order = h.player.audioQueue.value.items
        assertEquals(tracks[2].meta, order.first())
        assertEquals(tracks.map { it.meta }.toSet(), order.toSet())

        h.opened(positionSecs = 24, durationSecs = 25)
        h.core.endFile(MpvEndFileReason.EOF)
        h.advance(OwnTVPlayer.DECODER_RELEASE_MS + 100)
        assertEquals(order[1], h.player.currentMeta.value)

        h.player.cycleAudioRepeat()
        h.opened(positionSecs = 24, durationSecs = 25)
        h.core.endFile(MpvEndFileReason.EOF)
        h.advance(OwnTVPlayer.DECODER_RELEASE_MS + 100)
        assertEquals(order[1], h.player.currentMeta.value)
        assertEquals(order[1].localFile?.location, h.core.loads.last())
        assertEquals(3, h.core.loads.size)
    }

    @Test
    fun localFileSuppressesMpvSubtitleDiscoveryForThatLoadOnly() {
        val file = LocalFile("/movies/Film.mkv", "Film.mkv", LocalFileKind.VIDEO)
        h.player.playEpisodes(listOf(PlaylistItem(file.location, MediaMeta(localFile = file))), startIndex = 0)
        h.settle()
        val localLoad = h.core.commands.last { it.first() == "loadfile" }
        assertEquals(listOf("loadfile", file.location, "replace", "-1", "sub-auto=no"), localLoad)

        h.playFilm(F1)
        assertEquals(listOf("loadfile", F1), h.core.commands.last { it.first() == "loadfile" })
    }

    @Test
    fun coldAudioSessionUsesNoVideoOutputUntilASurfaceIsAttached() {
        h = MpvHarness(attachInitially = false)
        val file = LocalFile("/music/Track.flac", "Track.flac", LocalFileKind.AUDIO)
        h.player.playEpisodes(
            listOf(PlaylistItem(file.location, MediaMeta(kind = MediaKind.AUDIO, localFile = file))),
            startIndex = 0,
        )
        h.settle()
        assertEquals("null", h.core.props["vo"])
        assertEquals("no", h.core.props["vid"])

        h.player.exitAudioOnly()
        h.player.stop()
        h.settle()
        assertEquals("null", h.core.props["vo"])
        assertEquals("auto", h.core.props["vid"])

        h.recreateSurface()
        h.playFilm(F1)
        assertEquals("mediacodec_embed", h.core.props["vo"])
        assertEquals(F1, h.core.loads.last())
    }

    @Test
    fun lastLocalAudioItemPublishesItsCompletedPositionAndStopsPlaying() {
        val file = LocalFile("/music/Track.flac", "Track.flac", LocalFileKind.AUDIO)
        h.player.detachSurface()
        h.player.playEpisodes(
            listOf(PlaylistItem(file.location, MediaMeta(kind = MediaKind.AUDIO, localFile = file))),
            startIndex = 0,
        )
        h.settle()
        h.opened(positionSecs = 24, durationSecs = 25)
        assertTrue(h.player.isPlaying.value)
        h.core.endFile(MpvEndFileReason.EOF)
        h.advance(OwnTVPlayer.DECODER_RELEASE_MS + 100)
        assertFalse(h.player.isPlaying.value)
        assertEquals(25_000L, h.player.position.value)
        assertEquals(listOf(file.location), h.core.loads)
        h.player.togglePlayPause()
        h.settle()
        assertTrue(h.player.isPlaying.value)
        assertEquals(listOf(file.location, file.location), h.core.loads)
    }

    @Test
    fun filmCutMidStreamReloadsOnceThenShowsLostConnection() {
        h.playFilm(F1)
        h.opened(positionSecs = 600, durationSecs = 6_000)
        h.core.endFile(MpvEndFileReason.EOF)
        h.advance(OwnTVPlayer.DECODER_RELEASE_MS + 100)
        assertEquals(listOf(F1, F1), h.core.loads)
        h.opened(positionSecs = 601, durationSecs = 6_000)
        h.core.endFile(MpvEndFileReason.EOF)
        h.advance(OwnTVPlayer.DECODER_RELEASE_MS + 100)
        assertEquals(listOf(F1, F1), h.core.loads)
        assertEquals(PlaybackFailure.LostConnection, h.player.error.value)
    }

    @Test
    fun filmMpvCannotOpenGoesToExoPlayer() {
        h.playFilm(F1)
        val first = h.core
        val resets = h.player.surfaceResetToken.value
        // The demuxer refused the file: END_FILE before FILE_LOADED.
        first.endFile(MpvEndFileReason.ERROR, -13)
        h.advance(OwnTVPlayer.CORE_RESET_SETTLE_MS + 100)
        assertTrue("the stuck core is destroyed", first.destroyed)
        // One surface recreate from the reset, one that arms the ExoPlayer start on the fresh surface.
        assertEquals(resets + 2, h.player.surfaceResetToken.value)
        assertNull(h.player.error.value)
    }

    @Test
    fun anotherFilmPickedDuringTheHandOverPlaysAlone() {
        h.playFilm(F1)
        val resets = h.player.surfaceResetToken.value
        h.core.endFile(MpvEndFileReason.ERROR, -13)
        h.settle()
        // Inside the reset's settle wait, the user picks another film.
        h.playFilm(F2)
        h.advance(OwnTVPlayer.CORE_RESET_SETTLE_MS + 100)
        h.recreateSurface()
        assertEquals("a fresh core opens the new film", listOf(F2), h.core.loads)
        // Only the reset's own recreate: the ExoPlayer start for the first film was dropped.
        assertEquals(resets + 1, h.player.surfaceResetToken.value)
    }

    @Test
    fun aCatchUpAfterAHardResetStillDecodesInHardware() {
        h.player.play(C1, isArchive = true)
        h.settle()
        assertEquals("an archive opens on the direct hardware path", "mediacodec", h.core.props["hwdec"])
        assertEquals("mediacodec_embed", h.core.props["vo"])
        // A dead programme (HTTP 404): END_FILE before FILE_LOADED, and mpv is rebuilt.
        h.core.endFile(MpvEndFileReason.ERROR, -13)
        h.settle()
        // The next programme picked inside the reset, as from the catch-up list.
        h.player.play(C2, isArchive = true)
        h.advance(OwnTVPlayer.CORE_RESET_SETTLE_MS + 100)
        h.recreateSurface()
        assertEquals(listOf(C2), h.core.loads)
        assertEquals("the rebuilt core keeps the hardware decoder", "mediacodec", h.core.props["hwdec"])
    }

    @Test
    fun aCatchUpAskedForAsHlsThatWillNotOpenGoesBackToTs() {
        h.player.play(H1, isArchive = true)
        h.settle()
        assertEquals(listOf(H1), h.core.loads)
        // The timeshift server has no HLS for this programme: END_FILE before FILE_LOADED.
        val first = h.core
        h.core.endFile(MpvEndFileReason.ERROR, -13)
        h.advance(OwnTVPlayer.FALLBACK_RETRY_DELAY_MS + 100)
        assertFalse("mpv answered, so it is not rebuilt", first.destroyed)
        assertEquals("the same programme as .ts", listOf(H1, H1.removeSuffix(".m3u8") + ".ts"), h.core.loads)
    }

    @Test
    fun aCatchUpAsHlsIsGivenTimeToOpenThenAskedForAsTs() {
        h.player.play(H1, isArchive = true)
        h.settle()
        // The timeshift server is still building a long programme's playlist: no FILE_LOADED, no END_FILE.
        h.advance(22_000)
        val cores = h.cores.size
        assertEquals("past the usual ten seconds, still waiting on the playlist", listOf(H1), h.core.loads)
        assertEquals("and mpv was not rebuilt meanwhile", cores, h.cores.size)
        h.advance(FilmWatchdog.ARCHIVE_HLS_OPEN_TIMEOUT_MS - 22_000 + 2_000)
        h.advance(OwnTVPlayer.CORE_RESET_SETTLE_MS + 100)
        h.recreateSurface()
        assertEquals("a fresh core asks for the programme as .ts", listOf(H1.removeSuffix(".m3u8") + ".ts"), h.core.loads)
    }

    @Test
    fun theReportSaysWhichDecoderACatchUpUsed() {
        h.player.play(C1, isArchive = true)
        h.settle()
        h.core.props["video-codec"] = "h264"
        h.core.props["vo"] = "gpu"
        h.opened(positionSecs = 0)
        h.core.property("hwdec-current", "mediacodec-copy")
        h.advance(OwnTVPlayer.DECODE_CHECK_MS + 500)
        val report = LiveDiagnosticsLog.snapshot()
        assertTrue(report, report.contains("mpv decoder: hwdec-current='mediacodec-copy'"))
        assertTrue(report, report.contains("mpv decode check: hwdec-current="))
        assertTrue(report, report.contains("vo=gpu direct=false archive=true"))
    }

    @Test
    fun aCatchUpIsAsLongAsItsProgrammeNotAsMpvGuesses() {
        // A raw TS archive has no length of its own: FFmpeg guesses one from the bitrate, and a 285 min
        // programme showed 1045 min with 17 hours left on the scrub bar.
        h.player.play(C1, isArchive = true, programmeLengthMs = 30 * 60_000L)
        h.settle()
        assertEquals(30 * 60_000L, h.player.duration.value)
        h.opened(positionSecs = 0)
        h.core.property("duration", 1045L * 60)
        h.settle()
        assertEquals("the programme's own length stays", 30 * 60_000L, h.player.duration.value)
        // A film keeps the engine's length.
        h.playFilm(F1)
        h.opened(positionSecs = 0, durationSecs = 5400)
        assertEquals(5_400_000L, h.player.duration.value)
    }

    @Test
    fun aCatchUpLosingFramesOnTheDirectPathStaysThere() {
        h.player.play(C1, isArchive = true)
        h.settle()
        h.opened(positionSecs = 0)
        h.core.props["hwdec-current"] = "mediacodec"
        h.core.props["container-fps"] = 25.0
        // The direct hardware path has nowhere better to go.
        playFor(seconds = 60, dropsPerSecond = 5)
        assertEquals(listOf(C1), h.core.loads)
        assertEquals(0, h.core.stops)
        assertEquals("mediacodec", h.core.props["hwdec"])
    }

    @Test
    fun aCatchUpLosingAFewFramesStaysWhereItIs() {
        h.player.play(C1, isArchive = true)
        h.settle()
        h.opened(positionSecs = 0)
        h.core.props["hwdec-current"] = "mediacodec"
        h.core.props["container-fps"] = 50.0
        playFor(seconds = 60, dropsPerSecond = 1)
        assertEquals(listOf(C1), h.core.loads)
        assertEquals("mediacodec", h.core.props["hwdec"])
    }

    @Test
    fun aCatchUpLosingFramesInSoftwareGoesToExoPlayer() {
        h.player.play(C1, isArchive = true)
        h.settle()
        h.opened(positionSecs = 0)
        // The direct decoder never engaged, so the programme reopens in software...
        h.core.props["hwdec-current"] = "no"
        h.advance(OwnTVPlayer.DECODE_CHECK_MS + 500)
        assertEquals("reopened in software, from the start", listOf(C1, C1), h.core.loads)
        assertEquals("no", h.core.props["hwdec"])
        // ...where it loses too many frames.
        h.opened(positionSecs = 0)
        h.core.props["hwdec-current"] = "no"
        h.core.props["frame-drop-count"] = 0
        h.core.props["container-fps"] = 25.0
        playFor(seconds = 30, dropsPerSecond = 5) { h.core.stops > 0 }
        assertEquals("mpv let go of the programme", 1, h.core.stops)
        assertTrue("and of the surface, for ExoPlayer", h.core.surfaceDetached)
    }

    /** The programme plays on for [seconds], mpv dropping [dropsPerSecond] frames a second, until [done]. */
    private fun playFor(seconds: Int, dropsPerSecond: Int, done: () -> Boolean = { false }) {
        val pos = (h.core.props["time-pos"] as? Number)?.toLong() ?: 0L
        val drops = (h.core.props["frame-drop-count"] as? Number)?.toInt() ?: 0
        for (s in 1..seconds) {
            h.core.props["frame-drop-count"] = drops + s * dropsPerSecond
            h.core.property("time-pos", pos + s)
            h.advance(1000)
            if (done()) return
        }
    }

    @Test
    fun filmMpvCanOnlySoftwareDecodeIn4kIsStoppedAndHandedToExoPlayer() {
        h.playFilm(F1)
        h.opened(positionSecs = 0)
        h.core.property("height", 2160L)
        // The decoder mpv ended up on is software: a TV cannot keep up with 4K that way.
        h.core.property("hwdec-current", "no")
        h.settle()
        assertEquals("mpv let go of the film", 1, h.core.stops)
        assertTrue("and of the surface, for ExoPlayer", h.core.surfaceDetached)
        assertNull(h.player.error.value)
        assertFalse("the core is kept — it was not stuck", h.core.destroyed)
    }

    @Test
    fun aRefusedSurfaceRebuildsTheCoreAndReopensTheChannel() {
        h.playLive(A)
        val first = h.core
        first.refuseSurface = true
        val resets = h.player.surfaceResetToken.value
        h.recreateSurface()
        assertTrue("the core that refused is destroyed", first.disposed.await(2, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(resets + 1, h.player.surfaceResetToken.value)
        h.recreateSurface()
        h.advance(OwnTVPlayer.CORE_RESET_SETTLE_MS + 100)
        assertEquals(2, h.cores.size)
        assertEquals("the fresh core opens the same channel", listOf(A), h.core.loads)
    }

    @Test
    fun aSecondRefusalAfterTheRebuildDoesNotRebuildAgain() {
        h.playLive(A)
        h.core.refuseSurface = true
        h.player.mpvFactory = { FakeMpvCore().also { it.refuseSurface = true; h.cores += it } }
        h.recreateSurface()
        h.recreateSurface()
        h.advance(OwnTVPlayer.CORE_RESET_SETTLE_MS + 100)
        val resets = h.player.surfaceResetToken.value
        h.advance(OwnTVPlayer.CORE_RESET_SETTLE_MS + 100)
        assertEquals("one rebuild only", 2, h.cores.size)
        assertEquals(resets, h.player.surfaceResetToken.value)
        assertFalse(h.core.destroyed)
    }

    @Test
    fun aFilmRefusedAgainAfterTheRebuildGoesToExoPlayer() {
        h.playFilm(F1)
        h.core.refuseSurface = true
        h.player.mpvFactory = { FakeMpvCore().also { it.refuseSurface = true; h.cores += it } }
        h.recreateSurface() // refused: the core is rebuilt
        val resets = h.player.surfaceResetToken.value
        h.recreateSurface() // the fresh core refuses too
        val second = h.core
        h.advance(OwnTVPlayer.CORE_RESET_SETTLE_MS + 100)
        assertEquals(2, h.cores.size)
        assertTrue("the second core is retired for ExoPlayer", second.destroyed)
        // The reset's recreate plus the one that arms the ExoPlayer start.
        assertEquals(resets + 2, h.player.surfaceResetToken.value)
        assertNull(h.player.error.value)
    }

    private companion object {
        /** Past the EOF grace and the live reconnect delay, short of the frozen-picture watchdog. */
        const val QUIET_MS = 6_000L
        const val A = "http://panel.test/live/u/p/1.ts"
        const val B = "http://panel.test/live/u/p/2.ts"
        const val F1 = "http://panel.test/movie/u/p/10.mkv"
        const val F2 = "http://panel.test/movie/u/p/11.mkv"
        const val C1 = "http://panel.test/timeshift/u/p/30/2026-11-19:09-30/1.ts"
        const val C2 = "http://panel.test/timeshift/u/p/75/2026-11-19:10-30/2.ts"
        const val H1 = "http://panel.test/timeshift/u/p/30/2026-11-19:09-30/1.m3u8"
    }
}
