package tv.own.owntv.player

import android.graphics.SurfaceTexture
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.test.utils.robolectric.ShadowMediaCodecConfig
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaCodecList
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.network.ConnectivityObserver
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.network.StreamingHttpClient
import tv.own.owntv.core.player.PlaybackPrefsStore
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.stalker.ReconnectUrlProvider
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * What a live channel keeps and what it forgets when its player is rebuilt, its link renewed or another
 * channel tuned — on a real ExoPlayer over Robolectric's codecs.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LiveEngineReloadTest {
    @get:Rule val codecs: ShadowMediaCodecConfig = ShadowMediaCodecConfig.withAllDefaultSupportedCodecs()

    private val media = requireNotNull(javaClass.getResourceAsStream("/media/sample_h264.ts")).readBytes()
    private val requests = CopyOnWriteArrayList<Pair<String, String>>() // path, User-Agent
    private val players = mutableListOf<ExoPlayer>()
    private val threads = Executors.newCachedThreadPool()
    /** How often the channel started playing. The sample is over in a second, often between two looks. */
    private var starts = 0
    /** "/held/" answers once this is counted down. */
    private val held = CountDownLatch(1)
    /** "/guard/" refuses the default User-Agent while set. */
    @Volatile private var refuseDefaultAgent = false
    private val states = CoroutineScope(Dispatchers.Unconfined)
    private lateinit var server: HttpServer
    private lateinit var settings: SettingsRepository
    private lateinit var engine: LivePreviewEngine

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = threads
            createContext("/") { ex ->
                requests += ex.requestURI.path to ex.requestHeaders.getFirst("User-Agent").orEmpty()
                ex.responseHeaders.add("Content-Type", "video/mp2t")
                ex.sendResponseHeaders(200, media.size.toLong())
                ex.responseBody.use { it.write(media) }
            }
            createContext("/endless/") { ex ->
                ex.responseHeaders.add("Content-Type", "video/mp2t")
                ex.sendResponseHeaders(200, 0) // no length, as live streams answer: the player knows no duration
                ex.responseBody.use { it.write(media) }
            }
            // A channel with a minute to go back to: a new one-second segment for every second of the clock.
            createContext("/window/") { ex ->
                val body = if (!ex.requestURI.path.endsWith(".m3u8")) media else {
                    val newest = SystemClock.elapsedRealtime() / 1000
                    ("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:${newest - 60}\n" +
                        "#EXT-X-DISCONTINUITY-SEQUENCE:${newest - 60}\n" +
                        (newest - 60 until newest).joinToString("") { "#EXT-X-DISCONTINUITY\n#EXTINF:1.0,\n$it.ts\n" }).toByteArray()
                }
                requests += ex.requestURI.path to ""
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            createContext("/held/") { ex ->
                held.await()
                ex.responseHeaders.add("Content-Type", "video/mp2t")
                ex.sendResponseHeaders(200, media.size.toLong())
                ex.responseBody.use { it.write(media) }
            }
            createContext("/guard/") { ex ->
                val agent = ex.requestHeaders.getFirst("User-Agent").orEmpty()
                requests += ex.requestURI.path to agent
                if (refuseDefaultAgent && agent == HttpClient.DEFAULT_USER_AGENT) {
                    ex.sendResponseHeaders(403, -1)
                    ex.close()
                } else {
                    ex.responseHeaders.add("Content-Type", "video/mp2t")
                    ex.sendResponseHeaders(200, media.size.toLong())
                    ex.responseBody.use { it.write(media) }
                }
            }
            // An HLS channel with one English subtitle rendition.
            createContext("/subs/") { ex ->
                fun vod(segment: String) =
                    "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:0\n#EXTINF:1.0,\n$segment\n#EXT-X-ENDLIST\n"
                val body = when (ex.requestURI.path.substringAfterLast('/')) {
                    "master.m3u8" -> "#EXTM3U\n#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"s\",NAME=\"English\",LANGUAGE=\"en\"," +
                        "DEFAULT=NO,AUTOSELECT=YES,URI=\"en.m3u8\"\n#EXT-X-STREAM-INF:BANDWIDTH=1000000,SUBTITLES=\"s\"\nvideo.m3u8\n"
                    "video.m3u8" -> vod("seg.ts")
                    "en.m3u8" -> vod("en.vtt")
                    "en.vtt" -> "WEBVTT\n\n00:00.000 --> 00:01.000\nHello\n"
                    else -> null
                }?.toByteArray() ?: media
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            createContext("/silent/") { ex ->
                requests += ex.requestURI.path to ex.requestHeaders.getFirst("User-Agent").orEmpty()
                Thread.sleep(60_000)
            }
            start()
        }
        val app = RuntimeEnvironment.getApplication()
        settings = SettingsRepository(app, LocaleStore.from(app))
        // The stored settings outlive a test.
        runBlocking { settings.setNightMode(false); settings.setDefaultVolume(100); settings.setLivePrerollSecs(0) }
        engine = LivePreviewEngine(
            app, StreamingHttpClient(OkHttpClient()), PlayerDiagnostics(), settings,
            ConnectivityObserver(app), PlaybackPrefsStore(inert(), settings, inert()),
        )
        engine.playerFactory = { builder -> builder.build().also { players += it } }
        engine.setSurface(Surface(SurfaceTexture(0)))
        idle()
        states.launch { engine.state.collect { if (it == LivePreviewEngine.State.PLAYING) starts++ } }
    }

    @After
    fun tearDown() {
        states.cancel()
        engine.release()
        server.stop(0)
        threads.shutdownNow()
    }

    private fun url(path: String) = "http://127.0.0.1:${server.address.port}$path"
    private val a get() = url("/live/u/p/1.ts")
    // Another host name: two loopback addresses of one folder are taken for one saved copy.
    private val b get() = "http://localhost:${server.address.port}/live/u/p/2.ts"

    private fun playing(url: String, userAgent: String? = null) = untilPlaying {
        engine.play(url, muted = false, userAgent = userAgent)
    }

    private fun untilPlaying(act: () -> Unit) {
        val before = starts
        act()
        runUntil { starts > before }
    }

    // --- a link renewed for a channel since left -------------------------------------------------

    @Test
    fun aLinkMintedForARetryNeverReplacesTheNextChannel() {
        val link = CompletableDeferred<String?>()
        engine.reconnectUrlProvider = ReconnectUrlProvider { link.await() }
        playing(a)
        engine.retry()
        engine.play(b, muted = false)
        link.complete(url("/live/u/p/1-new.ts"))
        settle()
        assertEquals(b, engine.currentUrl)
        assertFalse(requests.any { it.first.endsWith("1-new.ts") })
    }

    @Test
    fun aLinkMintedForARetryDoesNotStartAStoppedOrReleasedEngine() {
        val link = CompletableDeferred<String?>()
        engine.reconnectUrlProvider = ReconnectUrlProvider { link.await() }
        playing(a)
        engine.retry()
        engine.stop()
        link.complete(url("/live/u/p/1-new.ts"))
        settle()
        assertEquals(null, engine.currentUrl)

        val second = CompletableDeferred<String?>()
        engine.reconnectUrlProvider = ReconnectUrlProvider { second.await() }
        playing(a)
        engine.retry()
        engine.release()
        second.complete(url("/live/u/p/1-new.ts"))
        settle()
        assertEquals(null, engine.currentUrl)
        assertFalse(requests.any { it.first.endsWith("1-new.ts") })
    }

    @Test
    fun retryPressedTwiceMintsOneLinkAndPlaysIt() {
        var minted = 0
        val link = CompletableDeferred<String?>()
        engine.reconnectUrlProvider = ReconnectUrlProvider { minted++; link.await() }
        engine.play(url("/silent/u/p/1.ts"), muted = false) // the short sample would end and mint one of its own
        engine.retry()
        engine.retry()
        settle()
        assertEquals(1, minted)
        val fresh = url("/live/u/p/1-new.ts")
        untilPlaying { link.complete(fresh) }
        assertEquals(fresh, engine.currentUrl)
    }

    // --- behind live ---------------------------------------------------------------------------------

    @Test
    fun aPausedHlsChannelIsBehindLiveAndJumpsBack() {
        SystemClock.setCurrentTimeMillis(1_000_000L)
        // The clock here runs faster than pictures are decoded, which looks like a slideshow: stay on this engine.
        engine.slideshowHandOff = { false }
        playing(url("/window/live.m3u8"))
        pass(24_000)
        assertEquals("playing at its normal delay", null, engine.behindLiveMs())
        engine.togglePlayPause()
        pass(15_000)
        val behind = engine.behindLiveMs()
        assertTrue("paused for 15 s: $behind", behind != null && behind in 11_000..18_000)
        val before = players.size
        engine.goToLiveEdge()
        assertTrue(engine.playRequested)
        pass(3_000)
        assertEquals(null, engine.behindLiveMs())
        assertEquals("the same player goes on", before, players.size)
        assertEquals(LivePreviewEngine.State.PLAYING, engine.state.value)
        assertEquals(null, engine.error.value)
    }

    @Test
    fun aPlainTsChannelSaysNothing() {
        playing(url("/endless/live/1.ts"))
        engine.togglePlayPause()
        pass(25_000)
        assertEquals(null, engine.behindLiveMs())
    }

    private fun pass(ms: Long) {
        var left = ms
        while (left > 0) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            Thread.sleep(10)
            left -= 50
        }
    }

    // --- what a rebuilt player is told -------------------------------------------------------------

    @Test
    fun theVolumeIsTheOneOnScreen() {
        playing(a)
        assertEquals(1f, players.last().volume)
        engine.adjustVolume(-60)
        assertEquals(0.4f, players.last().volume)

        rebuild()
        assertEquals("a rebuilt player keeps the level", 0.4f, players.last().volume)
        assertEquals(40, engine.volume.value)

        engine.setMuted(true)
        assertEquals(0f, players.last().volume)
    }

    @Test
    fun aNewChannelStartsAtTheDefaultVolume() {
        runBlocking { settings.setDefaultVolume(60) }
        settle()
        playing(a)
        assertEquals(0.6f, players.last().volume)

        untilPlaying { fail(players.last(), PlaybackException.ERROR_CODE_DECODING_FAILED) }
        assertEquals("and keeps it over a reconnect", 0.6f, players.last().volume)
    }

    @Test
    fun aDecoderRebuildKeepsTheVideoLimitAndTheChosenTracks() {
        engine.setMaxVideoHeight(720)
        engine.play(a, muted = false)
        choose(players[0])
        fail(players[0], PlaybackException.ERROR_CODE_DECODING_FAILED)
        runUntil { players.size == 2 && engine.hasAttachedSurface.not() }
        untilPlaying { engine.setSurface(Surface(SurfaceTexture(0))) }
        assertNotSame(players[0], players[1])
        assertEquals(720, players[1].trackSelectionParameters.maxVideoHeight)
        assertEquals("the sound chosen before", setOf(audio), overrides(players[1]))
    }

    @Test
    fun trackChoicesStayOnAReloadAndEndWithTheChannel() {
        playing(a)
        choose(players.last())
        engine.disableSubtitles()

        untilPlaying { engine.retry() }
        assertEquals(setOf(audio), overrides(players.last()))
        assertTrue(textOff(players.last()))

        rebuild()
        assertEquals(setOf(audio), overrides(players.last()))
        assertTrue(textOff(players.last()))

        playing(b)
        assertEquals(emptySet<TrackGroup>(), overrides(players.last()))
        assertFalse(textOff(players.last()))
    }

    @Test
    fun aRebuildDoesNotTurnTheDefaultUserAgentIntoAChoice() {
        playing(a)
        rebuild()
        assertEquals(null, field("tunedUserAgent"))
        assertEquals(false, field("uaIsCustom"))
        assertEquals(HttpClient.DEFAULT_USER_AGENT, requests.last().second)

        playing(b, userAgent = "Mine/1.0")
        rebuild()
        assertEquals("Mine/1.0", requests.last().second)
    }

    @Test
    fun waitingForTheSavedCopyShowsLoadingUntilTheChannelIsLeft() {
        playing(a)
        engine.waitForCopy()
        settle()
        assertTrue(engine.buffering.value)
        assertEquals(LivePreviewEngine.State.LOADING, engine.state.value)
        engine.stop()
        settle()
        assertFalse(engine.buffering.value)
        assertEquals(LivePreviewEngine.State.IDLE, engine.state.value)
    }

    @Test
    fun aRebuilt4kPlayerWaitsForANewSurface() {
        playing(a)
        val generation = engine.surfaceGeneration.value
        LivePreviewEngine::class.java.getDeclaredField("sawUhd").apply { isAccessible = true }.set(engine, true)
        runBlocking { settings.setNightMode(true) }
        runUntil { players.size == 2 }
        assertEquals(generation + 1, engine.surfaceGeneration.value)
        assertFalse(engine.hasAttachedSurface)
        settle()
        // The new player itself, not the number of requests: the first one's short sample may have ended and
        // been asked for again before the setting arrived.
        assertEquals("nothing is opened on the old surface", Player.STATE_IDLE, players[1].playbackState)
        untilPlaying { engine.setSurface(Surface(SurfaceTexture(0))) }
    }

    @Test
    fun aGlobalPreBufferLeavesAPlaylistWithItsOwnAlone() {
        // A server that never answers: the short sample would end and be reopened by itself.
        engine.play(url("/silent/u/p/1.ts"), muted = false, prerollSecsOverride = 1)
        settle()
        val own = players.size
        runBlocking { settings.setLivePrerollSecs(5) }
        settle()
        assertEquals("the picture is not reopened", own, players.size)

        engine.play(url("/silent/u/p/2.ts"), muted = false) // follows the global one
        settle()
        val following = players.size
        runBlocking { settings.setLivePrerollSecs(0) }
        runUntil { players.size > following }
    }

    @Test
    fun subtitlesSwitchedOffEndWithTheChannelAndThePreferredLanguageIsShownOnTheNext() {
        runBlocking { settings.setPreferredSubLang("eng") }
        settle()
        try {
            engine.play(url("/subs/a/master.m3u8"), muted = false)
            runUntil { textSelected(players.last()) }
            engine.disableSubtitles()
            runUntil { !textSelected(players.last()) }

            engine.play("http://localhost:${server.address.port}/subs/b/master.m3u8", muted = false)
            runUntil { textSelected(players.last()) }
        } finally {
            runBlocking { settings.setPreferredSubLang("") }
        }
    }

    // --- sound output that fails ---------------------------------------------------------------------

    @Test
    fun aStereoOutputThatFailsTwiceRebuildsTheChannelOnce() {
        AudioOutputPolicy.clearLatch()
        soundFailsTwice(channels = 2)
        assertFalse("stereo was not at fault, surround stays allowed", AudioOutputPolicy.stereoLatched)
    }

    @Test
    fun aSurroundChannelAlreadyHeldToStereoIsRebuiltOnce() {
        AudioOutputPolicy.latchStereo("test")
        try {
            soundFailsTwice(channels = 6)
        } finally {
            AudioOutputPolicy.clearLatch()
        }
    }

    @Test
    fun fourUnderrunsWhilePlayingSwitchToStereo() {
        AudioOutputPolicy.clearLatch()
        try {
            playingContinuously()
            val watchdog = watchdog()
            watchdog.onAudioInputFormatChanged(eventTime, aac(channels = 6), null)
            watchdog.onIsPlayingChanged(eventTime, true)
            val settled = AnalyticsListener.EventTime(2000, Timeline.EMPTY, 0, null, 0, Timeline.EMPTY, 0, null, 0, 0)
            repeat(AudioOutputPolicy.UNDERRUN_LIMIT) { watchdog.onAudioUnderrun(settled, 4_096, 100L, 10L) }
            runUntil { players.size == 2 }
            assertTrue(AudioOutputPolicy.stereoLatched)
        } finally {
            AudioOutputPolicy.clearLatch()
        }
    }

    // --- failures ------------------------------------------------------------------------------------

    @Test
    fun aUserAgentRefusedAfterASettingChangeIsStillSwapped() {
        LiveStreamQuirks.clearForTest()
        try {
            playing(url("/guard/u/p/1.ts"))
            refuseDefaultAgent = true
            runBlocking { settings.setNightMode(true) }
            runUntil(60_000) {
                requests.any { it.second == HttpClient.FALLBACK_USER_AGENT } &&
                    engine.state.value == LivePreviewEngine.State.PLAYING
            }
            assertEquals(null, engine.error.value)
        } finally {
            LiveStreamQuirks.clearForTest()
        }
    }

    @Test
    fun aPauseWhileBufferingOutlivesTheDataArriving() {
        engine.play(url("/held/u/p/1.ts"), muted = false)
        settle()
        assertEquals(LivePreviewEngine.State.LOADING, engine.state.value)
        engine.togglePlayPause()
        held.countDown()
        runUntil { players.last().playbackState == Player.STATE_READY }
        settle()
        assertFalse(players.last().playWhenReady)
        assertFalse(engine.playRequested)
    }

    @Test
    fun aDecoderFailureWhilePlayingReconnectsOnTheSamePlayer() {
        playing(a)
        val asked = requests.size
        val generation = engine.surfaceGeneration.value
        untilPlaying { fail(players.last(), PlaybackException.ERROR_CODE_DECODING_FAILED) }
        assertTrue(requests.size > asked)
        assertEquals("the surface stays", generation, engine.surfaceGeneration.value)
        assertEquals("the reconnect gets its new decoder without a new player", 1, players.size)
        assertEquals(null, engine.error.value)
    }

    @Test
    fun aFailedOpenWithAPreBufferIsNotReopened() {
        val silent = url("/silent/u/p/1.ts")
        engine.play(silent, muted = true, prerollSecsOverride = 10)
        // Straight to the engine: the test's clock jumps, and the watchdog would come before the player's own report.
        (field("listener") as Player.Listener).onPlayerError(
            PlaybackException("gone", null, PlaybackException.ERROR_CODE_UNSPECIFIED),
        )
        assertEquals(LivePreviewEngine.State.ERROR, engine.state.value)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(20))
        settle()
        assertEquals(LivePreviewEngine.State.ERROR, engine.state.value)
        assertEquals("not opened again", 1, players.size)
        assertFalse("nothing was learned about its pre-buffer", LiveStreamQuirks.defeatsPreroll(silent))
    }

    @Test
    fun aStreamThatEndsBeforeItPlaysFailsAtOnce() {
        // Nothing here decodes its one track, so the player reaches the end without playing or an error.
        ShadowMediaCodecList.reset()
        MediaCodecUtil.clearDecoderInfoCache()
        engine.play(url("/endless/u/p/1.ts"), muted = false)
        // Small steps: the load runs in real time, and the watchdogs must not come first on a slow machine.
        runUntil(10_000, stepMs = 2) { engine.state.value == LivePreviewEngine.State.ERROR }
        assertEquals("stream ended before it started playing", engine.errorInfo.value?.raw)
    }

    @Test
    fun pauseWhileBufferingPauses() {
        engine.play(url("/silent/u/p/1.ts"), muted = false)
        settle()
        assertEquals(LivePreviewEngine.State.LOADING, engine.state.value)
        assertTrue(players.last().playWhenReady)
        engine.togglePlayPause()
        assertFalse(players.last().playWhenReady)
        engine.togglePlayPause()
        assertTrue(players.last().playWhenReady)
    }

    @Test
    fun aPauseWhileTheTuneWaitsIsTheWaitingTunes() {
        val waiting = WaitingTune()
        engine.waitingTune = waiting
        assertTrue("idle, but a tune that will play is waiting", engine.playRequested)
        engine.togglePlayPause()
        assertTrue(waiting.paused)
        assertFalse(engine.playRequested)
        engine.togglePlayPause()
        assertFalse(waiting.paused)
        assertTrue(engine.playRequested)
    }

    @Test
    fun aPauseWhileTheNextTuneWaitsSilencesTheChannelBeingLeft() {
        engine.play(url("/silent/u/p/1.ts"), muted = false)
        settle()
        engine.waitingTune = WaitingTune()
        engine.togglePlayPause()
        assertFalse(players.last().playWhenReady)
        engine.togglePlayPause()
        assertTrue(players.last().playWhenReady)
    }

    @Test
    fun playForTheNextTuneLeavesAChannelPausedBeforeAlone() {
        engine.play(url("/silent/u/p/1.ts"), muted = false)
        settle()
        engine.togglePlayPause()
        val waiting = WaitingTune()
        engine.waitingTune = waiting
        engine.togglePlayPause()
        engine.togglePlayPause()
        assertFalse(waiting.paused)
        assertFalse("the user had paused it before the zap", players.last().playWhenReady)
    }

    @Test
    fun aChannelOpenedPausedOpensAndPlaysWhenAsked() {
        engine.play(a, muted = false, startPaused = true)
        runUntil { engine.state.value == LivePreviewEngine.State.PLAYING } // ready: it counts as opened
        assertFalse(players.last().playWhenReady)
        assertFalse(engine.playRequested)
        assertTrue(engine.pausedByUser)
        // A rebuild for a changed setting is the same channel going on: it stays paused.
        val before = players.size
        runBlocking { settings.setNightMode(true) }
        runUntil { players.size > before && engine.state.value == LivePreviewEngine.State.PLAYING }
        assertFalse(players.last().playWhenReady)
        engine.togglePlayPause()
        assertTrue(players.last().playWhenReady)
        // The next channel does not inherit the pause.
        engine.togglePlayPause()
        engine.play(b, muted = false)
        settle()
        assertTrue(players.last().playWhenReady)
    }

    // --- helpers ----------------------------------------------------------------------------------

    private val audio = TrackGroup("chosen", Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).build())

    private fun choose(p: ExoPlayer) {
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(audio, 0)).build()
    }

    private fun overrides(p: ExoPlayer) = p.trackSelectionParameters.overrides.keys.toSet()
    private fun textOff(p: ExoPlayer) = C.TRACK_TYPE_TEXT in p.trackSelectionParameters.disabledTrackTypes

    private fun textSelected(p: ExoPlayer) = p.currentTracks.groups.any { it.type == C.TRACK_TYPE_TEXT && it.isSelected }

    private val eventTime = AnalyticsListener.EventTime(0, Timeline.EMPTY, 0, null, 0, Timeline.EMPTY, 0, null, 0, 0)

    private fun aac(channels: Int) = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC)
        .setChannelCount(channels).setSampleRate(48_000).build()

    private fun watchdog() = field("audioWatchdog") as AudioWatchdog

    /** A channel that goes on playing, so the health check keeps running. */
    private fun playingContinuously() {
        SystemClock.setCurrentTimeMillis(1_000_000L)
        playing(url("/window/live.m3u8"))
    }

    /** The output of one channel dies, and dies again on the rebuilt player. */
    private fun soundFailsTwice(channels: Int) {
        val pending = AudioWatchdog::class.java.getDeclaredField("pendingReason").apply { isAccessible = true }
        fun fails() {
            val watchdog = watchdog()
            watchdog.onAudioInputFormatChanged(eventTime, aac(channels), null)
            watchdog.onAudioSinkError(eventTime, IllegalStateException("dead output"))
            runUntil { pending.get(watchdog) == null } // the health check has taken it
        }
        playingContinuously()
        val first = starts
        fails()
        runUntil { players.size == 2 && starts > first }
        fails()
        pass(3_000)
        assertEquals("one rebuild only", 2, players.size)
    }

    private fun field(name: String): Any? =
        LivePreviewEngine::class.java.getDeclaredField(name).apply { isAccessible = true }.get(engine)

    /** A renderer's failure, raised on the playback thread. */
    private fun fail(p: ExoPlayer, code: Int) {
        p.createMessage { _, _ ->
            throw ExoPlaybackException.createForRenderer(
                IllegalStateException("decoder gone"), "video", 0, null, C.FORMAT_HANDLED, null, false,
                code,
            )
        }.send()
    }

    private var night = false

    /** Night mode changes the audio sink, which only a new player gets. */
    private fun rebuild() {
        val before = players.size
        night = !night
        runBlocking { settings.setNightMode(night) }
        runUntil { players.size > before }
        val first = starts
        runUntil { starts > first }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** A little of both clocks, for something that must not happen. */
    private fun settle() = repeat(25) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
        Thread.sleep(20)
    }

    private fun runUntil(limitMs: Long = 20_000, stepMs: Long = 20, done: () -> Boolean) {
        var spent = 0L
        while (!done()) {
            check(spent < limitMs) { "not reached after ${spent}ms: state=${engine.state.value} error=${engine.errorInfo.value} " +
                players.lastOrNull()?.let { "player=${it.playbackState} loading=${it.isLoading} buffered=${it.totalBufferedDuration}ms starts=$starts" } }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(stepMs))
            Thread.sleep(10)
            spent += stepMs
        }
    }
}
