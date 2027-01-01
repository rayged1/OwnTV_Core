package tv.own.owntv.player

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.view.Surface
import androidx.media3.exoplayer.ExoPlayer
import dev.jdtech.mpv.MPVLib.MpvEndFileReason
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** What [OwnTVPlayer] carries from one mpv load to the next, and what it must not. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MpvPlaybackStateTest {
    private lateinit var h: MpvHarness

    @Before
    fun setUp() {
        h = MpvHarness()
    }

    // --- speed and volume ---------------------------------------------------------------------------

    @Test
    fun aFilmsSpeedDoesNotReachTheNextChannelOrFilm() {
        h.playFilm(F1)
        h.player.setSpeed(1.5)
        h.settle()
        assertEquals(1.5, h.core.props["speed"])
        h.playLive(A)
        assertEquals(1.0, h.core.props["speed"])
        assertEquals(1.0, h.player.speed.value, 0.0)
    }

    @Test
    fun aReloadOfTheSameFilmKeepsItsSpeed() {
        h.playFilm(F1)
        h.opened(positionSecs = 600, durationSecs = 6_000)
        h.player.setSpeed(1.5)
        h.core.endFile(MpvEndFileReason.EOF)
        h.advance(OwnTVPlayer.DECODER_RELEASE_MS + 100)
        assertEquals(listOf(F1, F1), h.core.loads)
        assertEquals(1.5, h.core.props["speed"])
        assertEquals(1.5, h.player.speed.value, 0.0)
    }

    @Test
    fun aRebuiltCoreIsGivenTheVolumeOnScreen() {
        h.playLive(A)
        h.player.setVolume(40)
        h.settle()
        rebuildCore()
        assertEquals(VolumeCurve.mpvVolume(40), h.core.props["volume"])
    }

    @Test
    fun theDefaultVolumeIsGivenToAFreshCoreAndARebuiltOne() {
        runBlocking { h.settings.setDefaultVolume(70) }
        h.settle()
        try {
            h.playLive(A)
            assertEquals(VolumeCurve.mpvVolume(70), h.core.props["volume"])
            rebuildCore()
            assertEquals(VolumeCurve.mpvVolume(70), h.core.props["volume"])
        } finally {
            runBlocking { h.settings.setDefaultVolume(100) }
        }
    }

    @Test
    fun theSpeedGoesAlongToExoPlayer() {
        h.playFilm(F1)
        h.opened(positionSecs = 600, durationSecs = 6_000)
        h.player.setSpeed(1.5)
        h.settle()
        switchToExoPlayer()
        assertEquals(1.5f, exoPlayer().playbackParameters.speed, 0f)
    }

    // --- sound without a picture --------------------------------------------------------------------

    @Test
    fun soundOnlyGivesTheSurfaceUpAndTakesItBack() {
        h.playLive(A)
        h.opened()
        h.player.enterAudioOnly()
        h.settle()
        assertEquals("no", h.core.props["vid"])
        assertEquals("null", h.core.props["vo"])
        assertTrue(h.core.surfaceDetached)
        h.player.exitAudioOnly()
        h.settle()
        assertFalse(h.core.surfaceDetached)
        assertEquals("mediacodec_embed", h.core.props["vo"])
        assertEquals("auto", h.core.props["vid"])
    }

    @Test
    fun aSoundOnlyChannelReconnectsWithoutASurface() {
        h.playLive(A)
        h.opened()
        h.player.enterAudioOnly()
        h.player.detachSurface()
        h.settle()
        h.core.endFile(MpvEndFileReason.EOF)
        h.advance(OwnTVPlayer.LIVE_RECONNECT_DELAY_MS)
        assertEquals(listOf(A, A), h.core.loads)
        assertEquals("null", h.core.props["vo"])
    }

    @Test
    fun aReplacedSurfaceIsNotGivenUpWhileMpvIsStillOpeningOnIt() {
        h.playLive(A)
        h.opened()
        val before = h.core.surfaceAttaches
        val hold = CountDownLatch(1).also { h.core.holdAttach = it }
        val passing = Surface(SurfaceTexture(0))
        h.player.attachSurface(passing)
        h.player.attachSurface(Surface(SurfaceTexture(0)))
        Thread { Thread.sleep(200); hold.countDown() }.start()
        h.player.detachSurface(passing)
        assertTrue("mpv is off the surface before its view goes", h.core.surfaceAttaches > before)
        h.settle()
        assertFalse(h.core.surfaceDetached)
        assertEquals("mediacodec_embed", h.core.props["vo"])
    }

    @Test
    fun aLoadWithNoSurfaceStartsWithSoundAndGetsItsPictureLater() {
        h.playLive(A)
        h.opened()
        h.player.detachSurface()
        h.settle()
        h.playLive(B)
        assertEquals(listOf(A), h.core.loads)
        h.advance(OwnTVPlayer.SURFACE_WAIT_MS + 200)
        assertEquals(listOf(A, B), h.core.loads)
        assertEquals("no", h.core.props["vid"])
        h.recreateSurface()
        assertEquals("mediacodec_embed", h.core.props["vo"])
        assertEquals("auto", h.core.props["vid"])
        assertEquals("the channel is not opened a second time", listOf(A, B), h.core.loads)
    }

    @Test
    fun aRadioChannelIsNotRetriedForItsMissingPicture() {
        h.playLive(A)
        h.openedSoundOnly()
        h.advance(3 * OwnTVPlayer.DECODE_CHECK_MS)
        assertEquals(listOf(A), h.core.loads)
        assertNull(h.player.error.value)
    }

    @Test
    fun anAudioItemIsNotRetriedForItsMissingDecoderOverHalfAMinute() {
        h.player.playEpisodes(listOf(PlaylistItem(F1, MediaMeta(title = "1", kind = MediaKind.AUDIO))), startIndex = 0)
        h.settle()
        h.openedSoundOnly(positionSecs = 1, durationSecs = 200)
        for (second in 2L..31L) {
            h.core.property("time-pos", second)
            h.advance(1_000)
        }
        assertEquals(listOf(F1), h.core.loads)
        assertNull(h.player.error.value)
    }

    @Test
    fun anMpeg4FileNoDecoderOpensForGoesStraightToSoftware() {
        h.playFilm(F1)
        h.core.props["track-list/count"] = 1
        h.core.props["track-list/0/type"] = "video"; h.core.props["track-list/0/id"] = 1
        h.core.props["track-list/0/codec"] = "mpeg4"
        h.core.props["hwdec-current"] = ""
        h.core.taggedStart(h.core.entry)
        h.core.log("Could not initialize video chain.", level = 10)
        h.core.fileLoaded()
        h.settle()
        h.advance(500)
        assertEquals(listOf(F1, F1), h.core.loads)
        assertEquals("no", h.core.props["hwdec"])
    }

    @Test
    fun zappingDuringTheDecodeCheckLeavesTheNewChannelAlone() {
        h.playLive(A)
        h.opened()
        h.core.props["hwdec-current"] = "no"
        h.advance(OwnTVPlayer.DECODE_CHECK_MS - 200)
        h.playLive(B)
        h.opened()
        h.advance(2 * OwnTVPlayer.DECODE_CHECK_MS)
        assertEquals(listOf(A, B), h.core.loads)
    }

    @Test
    fun aZapWhileTheDecodeCheckReadsMpvLeavesTheNewChannelAlone() {
        h.playLive(A)
        h.opened()
        h.core.props["hwdec-current"] = "no"
        h.advance(OwnTVPlayer.DECODE_CHECK_MS - 200)
        h.core.holdRead = "hwdec-current"
        h.advance(400)
        assertTrue("the check is reading", h.core.enteredRead.await(2, TimeUnit.SECONDS))
        h.playLive(B)
        h.core.releaseRead.countDown()
        h.settle()
        h.opened()
        h.advance(2 * OwnTVPlayer.DECODE_CHECK_MS)
        assertEquals(listOf(A, B), h.core.loads)
    }

    // --- picture subtitles ------------------------------------------------------------------------------

    @Test
    fun aStopDuringTheHandOverForPictureSubtitlesLeavesNoStillPicture() {
        pickPictureSubtitle()
        // The still of mpv's last frame: there is no real surface here to copy it from.
        OwnTVPlayer::class.java.getDeclaredMethod("setFreezeFrame", Bitmap::class.java)
            .apply { isAccessible = true }
            .invoke(h.player, Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888))
        assertNotNull(h.player.freezeFrame.value)
        h.player.stop()
        h.settle()
        assertNull(h.player.freezeFrame.value)
    }

    @Test
    fun switchingPictureSubtitlesOffGoesBackToMpvAtTheSamePlace() {
        pickPictureSubtitle()
        h.advance(OwnTVPlayer.DECODER_RELEASE_MS + 50)
        h.recreateSurface()
        assertTrue(h.player.exoActiveState.value)
        h.player.disableSubtitles()
        h.settle()
        h.advance(OwnTVPlayer.DECODER_RELEASE_MS + 50)
        h.recreateSurface()
        assertFalse(h.player.exoActiveState.value)
        assertEquals(listOf(F1, F1), h.core.loads)
        assertEquals(600_000L, h.player.position.value)
    }

    /** F1 at ten minutes on mpv, and a subtitle made of pictures picked. */
    private fun pickPictureSubtitle() {
        h.playFilm(F1)
        subtitles("hdmv_pgs_subtitle" to "eng")
        h.opened(positionSecs = 600, durationSecs = 6_000, subtitles = 1)
        h.player.selectSubtitle(1)
        h.settle()
    }

    private fun exoPlayer(): ExoPlayer {
        val engine = OwnTVPlayer::class.java.getDeclaredField("exoEngine").apply { isAccessible = true }.get(h.player)
        return ExoSubtitleEngine::class.java.getDeclaredField("player").apply { isAccessible = true }.get(engine) as ExoPlayer
    }

    // --- positions, ends and addresses ----------------------------------------------------------------

    @Test
    fun aLatePositionOfThePreviousFilmIsNotTheNewOnes() {
        h.playFilm(F1)
        h.opened(positionSecs = 3_000, durationSecs = 6_000)
        h.playFilm(F2)
        h.core.property("time-pos", 3_001L)
        h.settle()
        assertFalse(h.player.position.value >= 3_000_000L)
        h.opened(positionSecs = 2, durationSecs = 6_000)
        assertEquals(2_000L, h.player.position.value)
    }

    @Test
    fun aPlaylistFileIsFollowedToWhatItNames() {
        h.playLive(A)
        h.core.endFile(MpvEndFileReason.REDIRECT)
        h.core.entry++
        h.core.taggedStart(h.core.entry)
        h.opened()
        h.advance(OwnTVPlayer.DECODE_CHECK_MS + 100)
        assertEquals(listOf(A), h.core.loads)
        assertNull(h.player.error.value)
        assertTrue(h.player.playbackStarted.value)
    }

    @Test
    fun aFinishedFilmIsStoppedAndPlayStartsItAgain() {
        h.playFilm(F1)
        h.opened(positionSecs = 5_999, durationSecs = 6_000)
        h.core.endFile(MpvEndFileReason.EOF)
        h.advance(OwnTVPlayer.DECODER_RELEASE_MS + 100)
        assertFalse(h.player.isPlaying.value)
        assertEquals(listOf(F1), h.core.loads)
        h.player.togglePlayPause()
        h.settle()
        assertEquals(listOf(F1, F1), h.core.loads)
        assertEquals(0L, h.player.position.value)
    }

    @Test
    fun aPausedFilmStaysPausedOverAReload() {
        h.playFilm(F1)
        h.opened(positionSecs = 600, durationSecs = 6_000)
        h.core.property("pause", true)
        h.core.endFile(MpvEndFileReason.EOF)
        h.advance(OwnTVPlayer.DECODER_RELEASE_MS + 100)
        assertEquals(listOf(F1, F1), h.core.loads)
        h.opened(positionSecs = 600, durationSecs = 6_000)
        assertEquals(true, h.core.props["pause"])
    }

    @Test
    fun aDeadAddressInAStationsListLeavesTheNextOneToPlay() {
        h.playLive(A)
        h.core.endFile(MpvEndFileReason.REDIRECT)
        h.core.props["playlist-count"] = 2
        h.core.props["playlist-pos"] = 0
        h.core.taggedStart(++h.core.entry)
        h.core.endFile(MpvEndFileReason.ERROR, -13)
        h.core.props["playlist-pos"] = 1
        h.core.taggedStart(++h.core.entry)
        h.opened()
        h.advance(OwnTVPlayer.DECODE_CHECK_MS + 100)
        assertEquals("the list is not opened again", listOf(A), h.core.loads)
        assertNull(h.player.error.value)
        assertTrue(h.player.playbackStarted.value)
        assertTrue("its end is the app's to handle", h.core.commands.contains(listOf("playlist-clear")))
    }

    @Test
    fun aListWhoseLastAddressIsDeadIsAFailure() {
        h.playLive(A)
        h.core.endFile(MpvEndFileReason.REDIRECT)
        h.core.taggedStart(++h.core.entry)
        h.core.endFile(MpvEndFileReason.ERROR, -13)
        h.advance(OwnTVPlayer.LIVE_RECONNECT_DELAY_MS + 5_000)
        assertTrue(h.core.loads.size > 1 || h.player.error.value != null)
    }

    // --- captions ---------------------------------------------------------------------------------------

    @Test
    fun captionsFoundWhilePlayingAreListedButNotOn() {
        h.playLive(A)
        h.opened()
        captionTrackAppears()
        assertEquals(1, h.player.subCount.value)
        assertFalse(h.player.textTracks().single().selected)
        assertEquals("no", h.core.props["sid"])
        // Switched off by the app only, so the next channel may show its own subtitles.
        h.playLive(B)
        assertEquals("auto", h.core.props["sid"])
    }

    @Test
    fun subtitlesTheUserSwitchedOffStayOffOnTheNextChannel() {
        h.playLive(A)
        h.opened()
        captionTrackAppears()
        h.player.disableSubtitles()
        h.settle()
        h.playLive(B)
        assertEquals("no", h.core.props["sid"])
    }

    @Test
    fun aTeletextSubtitleIsATextTrackAndKeepsExoPlayersOrderForTheOthers() {
        h.playLive(A)
        subtitles("dvb_teletext" to "deu", "dvb_teletext" to "deu", "dvb_subtitle" to "deu", "subrip" to "eng")
        h.core.props["track-list/3/hearing-impaired"] = true
        h.opened(subtitles = 4)
        val tracks = h.player.textTracks()
        assertEquals(listOf(true, true, false, false), tracks.map { it.teletext })
        assertEquals(listOf(false, true, false, false), tracks.map { it.hearingImpaired })
        assertEquals("only the DVB pictures cannot be drawn by mpv", listOf(false, false, true, false), tracks.map { it.image })
        assertEquals("ExoPlayer lists only the last two", listOf(-1, -1, 0, 1), tracks.map { it.typeIndex })
        assertFalse("nothing is switched on by itself", tracks.any { it.selected })
    }

    @Test
    fun aTeletextSubtitleIsSwitchedOnOnLiveWithoutTouchingTheDecoder() {
        h.playLive(A)
        subtitles("dvb_teletext" to "deu")
        h.opened(subtitles = 1)
        val hwdec = h.core.props["hwdec"]
        h.player.selectSubtitle(1)
        h.settle()
        assertEquals(1, h.core.props["sid"])
        assertTrue(h.player.textTracks().single().selected)
        assertEquals(hwdec, h.core.props["hwdec"])
        assertEquals(listOf(A), h.core.loads)
        h.player.disableSubtitles()
        h.settle()
        assertEquals("no", h.core.props["sid"])
    }

    /** Subtitle tracks (codec to language) after the picture and the sound [MpvHarness.opened] lists. */
    private fun subtitles(vararg tracks: Pair<String, String>) {
        tracks.forEachIndexed { n, (codec, lang) ->
            val i = n + 2
            h.core.props["track-list/$i/type"] = "sub"; h.core.props["track-list/$i/id"] = n + 1
            h.core.props["track-list/$i/codec"] = codec; h.core.props["track-list/$i/lang"] = lang
        }
    }

    private fun captionTrackAppears() {
        h.core.props["track-list/2/type"] = "sub"; h.core.props["track-list/2/id"] = 1
        h.core.props["track-list/2/codec"] = "eia_608"; h.core.props["track-list/2/selected"] = true
        h.core.props["track-list/count"] = 3
        h.core.property("track-list/count", 3L)
        h.settle()
    }

    // --- one engine at a time ---------------------------------------------------------------------------

    @Test
    fun switchingEnginesTwiceLeavesOnlyExoPlayerPlaying() {
        toExoPlayer()
        assertTrue(h.player.exoActiveState.value)
        h.player.toggleVodEngine()
        // mpv's load now waits for a fresh surface, and the button is pressed again before it comes.
        h.advance(OwnTVPlayer.DECODER_RELEASE_MS + 50)
        h.player.toggleVodEngine()
        h.settle()
        h.recreateSurface()
        h.advance(OwnTVPlayer.DECODER_RELEASE_MS + 50)
        h.recreateSurface()
        assertTrue(h.player.exoActiveState.value)
        assertEquals("mpv never opens it beside ExoPlayer", listOf(F1), h.core.loads)
        assertTrue(h.core.surfaceDetached)
        assertEquals("the place in the film is kept", 600_000L, h.player.position.value)
    }

    @Test
    fun aSurfaceThatComesBeforeExoPlayerStartsIsNotGivenToMpv() {
        h.playFilm(F1)
        h.opened(positionSecs = 600, durationSecs = 6_000)
        h.player.toggleVodEngine()
        h.settle()
        val given = h.core.surfaceAttaches
        h.recreateSurface()
        assertEquals(given, h.core.surfaceAttaches)
    }

    @Test
    fun aPauseOnMpvIsForgottenOnceExoPlayerHasPlayedOn() {
        h.playFilm(F1)
        h.opened(positionSecs = 600, durationSecs = 6_000)
        h.core.property("pause", true)
        h.settle()
        switchToExoPlayer()
        h.player.togglePlayPause()
        h.settle()
        h.player.toggleVodEngine()
        h.settle()
        h.advance(OwnTVPlayer.DECODER_RELEASE_MS + 50)
        h.recreateSurface()
        h.opened(positionSecs = 600, durationSecs = 6_000)
        assertEquals(listOf(F1, F1), h.core.loads)
        assertEquals(false, h.core.props["pause"])
    }

    @Test
    fun anAddressOnlyMpvOpensNeverGoesToExoPlayer() {
        h.player.play(CAMERA, vodEngineOverride = tv.own.owntv.core.player.EnginePreference.EXO_ONLY)
        h.settle()
        assertEquals(listOf(CAMERA), h.core.loads)
        h.opened()
        h.player.toggleVodEngine()
        h.settle()
        assertEquals(0, h.core.stops)
        assertFalse(h.player.exoActiveState.value)
    }

    /** F1 at ten minutes on mpv, then on ExoPlayer. */
    private fun toExoPlayer() {
        h.playFilm(F1)
        h.opened(positionSecs = 600, durationSecs = 6_000)
        switchToExoPlayer()
    }

    private fun switchToExoPlayer() {
        h.player.toggleVodEngine()
        h.settle()
        h.advance(OwnTVPlayer.DECODER_RELEASE_MS + 50)
        h.recreateSurface()
    }

    @Test
    fun theLastSongOfAQueueEndsStopped() {
        val songs = listOf(PlaylistItem(F1, MediaMeta(title = "1", kind = MediaKind.AUDIO)))
        h.player.playEpisodes(songs, startIndex = 0)
        h.settle()
        h.openedSoundOnly(positionSecs = 180, durationSecs = 180)
        h.core.endFile(MpvEndFileReason.EOF)
        h.advance(OwnTVPlayer.DECODER_RELEASE_MS + 100)
        assertFalse(h.player.isPlaying.value)
        assertEquals(listOf(F1), h.core.loads)
    }

    @Test
    fun aPictureThatComesBackIsCheckedLikeANewOne() {
        h.playFilm(F1)
        h.opened(positionSecs = 600, durationSecs = 6_000)
        h.advance(OwnTVPlayer.DECODE_CHECK_MS + 100)
        h.player.enterAudioOnly()
        h.settle()
        h.core.props["hwdec-current"] = "no"
        h.player.exitAudioOnly()
        h.settle()
        h.advance(OwnTVPlayer.DECODE_CHECK_MS + 3_000)
        assertTrue("the decoder that did not come back is retried", h.core.loads.size > 1)
    }

    // --- the queue -------------------------------------------------------------------------------------

    @Test
    fun anEpisodeQueueWithoutASurfaceRunsIntoTheNextEpisode() {
        val episodes = listOf(F1, F2).map { PlaylistItem(it, MediaMeta(title = it, seasonNumber = 1)) }
        h.player.playEpisodes(episodes, startIndex = 0)
        h.settle()
        h.opened(positionSecs = 5_999, durationSecs = 6_000)
        h.player.detachSurface()
        h.settle()
        h.core.endFile(MpvEndFileReason.EOF)
        h.advance(OwnTVPlayer.DECODER_RELEASE_MS + OwnTVPlayer.SURFACE_WAIT_MS + 300)
        assertEquals(listOf(F1, F2), h.core.loads)
    }

    @Test
    fun retryAsksAgainForTheEpisodeWhoseLinkFailed() {
        var asked = 0
        val episodes = listOf(
            PlaylistItem(F1, MediaMeta(title = "1")),
            PlaylistItem("", MediaMeta(title = "2"), resolveUrl = { if (++asked == 1) error("no link") else F2 }),
        )
        h.player.playEpisodes(episodes, startIndex = 0)
        h.settle()
        h.opened(positionSecs = 600, durationSecs = 6_000)
        h.player.next()
        h.settle()
        assertEquals(PlaybackFailure.StreamLink, h.player.error.value)
        h.player.retry()
        h.settle()
        assertEquals(2, asked)
        assertEquals(listOf(F1, F2), h.core.loads)
        assertNull(h.player.error.value)
        assertEquals("2", h.player.currentMeta.value.title)
        assertEquals(0L, h.player.position.value)
    }

    /** The portal's stored address is one command for a whole season, so only the queue knows what is next. */
    @Test
    fun aSeasonRunsIntoTheNextOneAndTheLastEpisodeStops() {
        fun episode(season: Int, link: String) = PlaylistItem(
            "season-$season-command", MediaMeta(title = link, seasonNumber = season, episodeNumber = 1), resolveUrl = { link },
        )
        h.player.playEpisodes(listOf(episode(1, F1), episode(2, F2)), startIndex = 0)
        h.settle()
        fun finish() {
            h.opened(positionSecs = 5_999, durationSecs = 6_000)
            h.core.endFile(MpvEndFileReason.EOF)
            h.advance(OwnTVPlayer.DECODER_RELEASE_MS + 100)
            h.settle()
        }
        finish()
        assertEquals(listOf(F1, F2), h.core.loads)
        assertEquals(2, h.player.currentMeta.value.seasonNumber)
        finish()
        assertEquals("nothing after the last one", listOf(F1, F2), h.core.loads)
        assertFalse(h.player.isPlaying.value)
    }

    /** Whoever follows the episodes would otherwise take the second file for the second episode. */
    @Test
    fun onlyAnEpisodeQueueReportsItsNextItem() = runBlocking {
        val moves = mutableListOf<Int>()
        val watch = launch(Dispatchers.Unconfined) { h.player.queueItemChanged.collect { moves += it } }
        fun queue(season: Int?) = listOf(F1, F2).map { PlaylistItem(it, MediaMeta(title = it, seasonNumber = season)) }
        h.player.playEpisodes(queue(season = null), startIndex = 0)
        h.settle()
        h.player.next()
        h.settle()
        assertTrue(moves.isEmpty())
        h.player.playEpisodes(queue(season = 1), startIndex = 0)
        h.settle()
        h.player.next()
        h.settle()
        assertEquals(listOf(1), moves)
        watch.cancel()
    }

    // --- a core that hangs ------------------------------------------------------------------------------

    @Test
    fun aCoreThatNeverShutsDownDoesNotHoldTheNextOne() {
        h.playLive(A)
        val stuck = h.core
        val gate = CountDownLatch(1)
        stuck.holdDestroy = gate
        try {
            rebuildCore()
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (h.core.loads.isEmpty() && System.nanoTime() < until) h.settle()
            assertFalse(stuck.destroyed)
            assertEquals(listOf(A), h.core.loads)
        } finally {
            gate.countDown()
        }
    }

    @Test
    fun aRefusedSurfaceClosesTheOldPicture() {
        h.playLive(A)
        val first = h.core
        first.refuseSurface = true
        h.recreateSurface()
        assertEquals("null", first.props["vo"])
    }

    /** A refused surface is the shortest way to a new core. */
    private fun rebuildCore() {
        h.core.refuseSurface = true
        h.recreateSurface()
        h.recreateSurface()
        h.advance(OwnTVPlayer.CORE_RESET_SETTLE_MS + 100)
        assertEquals(2, h.cores.size)
    }

    private companion object {
        const val A = "http://panel.test/live/u/p/1.ts"
        const val B = "http://panel.test/live/u/p/2.ts"
        const val CAMERA = "rtsp://camera.test/1"
        const val F1 = "http://panel.test/movie/u/p/10.mkv"
        const val F2 = "http://panel.test/movie/u/p/11.mkv"
    }
}
