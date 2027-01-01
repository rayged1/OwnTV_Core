package tv.own.owntv.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.player.EnginePreference
import tv.own.owntv.core.stalker.ReconnectUrlProvider
import tv.own.owntv.core.timeshift.TimeshiftManager
import tv.own.owntv.core.timeshift.TimeshiftServer
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.concurrent.thread

/**
 * The controller with local timeshift on: which channels play from a saved copy, that both
 * engines of the ladder are handed the copy (never the provider), and that leaving parks it. Real
 * buffers against a fake provider on loopback, so this runs on real time.
 */
class LiveTuneControllerTimeshiftTest {

    private val provider = ServerSocket(0)
    @Volatile private var open = true
    /** An outage: the provider drops every connection at once, so a copy spends its reconnect budget. */
    @Volatile private var outage = false
    private val dir = Files.createTempDirectory("ts-controller").toFile()
    private val manager = TimeshiftManager(OkHttpClient(), { dir })
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        thread(isDaemon = true) {
            while (open) {
                val s = runCatching { provider.accept() }.getOrNull() ?: break
                if (outage) { runCatching { s.close() }; continue }
                thread(isDaemon = true) {
                    runCatching {
                        s.use {
                            val r = it.getInputStream().bufferedReader()
                            r.readLine()?.let { line -> requested += line.split(" ")[1] }
                            while (r.readLine()?.isNotEmpty() == true) {}
                            val out = it.getOutputStream()
                            out.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".toByteArray())
                            while (open && !outage) {
                                // A minimal MPEG-TS the cutter can cut (PAT, PMT naming the video PID, a
                                // random-access PES header): pieces close on the wall clock with no PCR, so
                                // the ring grows pieces just like a real channel and the held playlist answers.
                                out.write(PAT); out.write(PMT); out.write(VIDEO); out.flush()
                                Thread.sleep(5)
                            }
                        }
                    }
                }
            }
        }
    }

    @After
    fun cleanUp() {
        open = false
        scope.cancel()
        manager.closeAll()
        provider.close()
        runCatching { dir.deleteRecursively() }
    }

    private class Engines : LiveEngines {
        val log = mutableListOf<String>()
        override var exoUrl: String? = null
        override val exoIsHls = false
        override var exoFailed = false
        override var mpvHasStream = false
        override var exoBufferedAheadMs = -1L
        var exoPositionMs = 0L
        var exoWatch: CompletableDeferred<String?>? = null
        override var edgeUrlProvider: (() -> String?)? = null

        override fun positionMs(onExo: Boolean): Long = if (onExo) exoPositionMs else 0L

        var exoRequest: LiveRequest? = null
        override fun exoPlay(url: String, muted: Boolean, request: LiveRequest) { exoUrl = url; exoRequest = request; log += "exo:$url" }
        override fun exoSetMuted(muted: Boolean) { log += if (muted) "exo-mute" else "exo-unmute" }
        override fun exoStop() { exoUrl = null }
        override fun exoReleaseUhdDecoder() {}
        override fun exoAbandon(reason: String) { log += "exo-abandon" }
        override suspend fun watchExo(
            channelName: String,
            stillOurs: () -> Boolean,
            handOver: suspend (HandOver) -> Unit,
            onOpened: () -> Unit,
            postponeDeadline: (Long) -> Unit,
            log: (String) -> Unit,
        ) {
            val reason = CompletableDeferred<String?>().also { exoWatch = it }.await()
            if (reason == null) onOpened() else if (stillOurs()) handOver(HandOver(reason))
        }
        override fun mpvPlay(url: String, request: LiveRequest) { mpvHasStream = true; log += "mpv:$url" }
        override fun mpvStop() { mpvHasStream = false }
        override suspend fun mpvStopAndAwaitRelease() { mpvHasStream = false }
        override fun mpvAbandon(reason: String) { log += "mpv-abandon" }
        override suspend fun awaitMpvOutcome(timeoutMs: Long): MpvOutcome? = withTimeoutOrNull(timeoutMs) {
            CompletableDeferred<MpvOutcome>().await()
        }
        override suspend fun awaitMpvFailure(): String = CompletableDeferred<String>().await()
        override fun setReconnectProvider(provider: ReconnectUrlProvider?) {}
        @Volatile var waiting: WaitingTune? = null
        @Volatile var pausedByUser = false
        override fun setWaitingTune(tune: WaitingTune?) { waiting = tune }
        override fun pausedByUser(onExo: Boolean) = pausedByUser
    }

    private inner class Host(
        val resumeMode: tv.own.owntv.core.settings.SettingsRepository.ResumeMode =
            tv.own.owntv.core.settings.SettingsRepository.ResumeMode.ASK,
    ) : LiveTuneController.Host {
        override suspend fun sourceOf(sourceId: Long): SourceEntity? = null
        override fun needsResolve(source: SourceEntity?) = false
        override suspend fun resolve(source: SourceEntity, cmd: String): String? = null
        override suspend fun enginePin(channel: ChannelEntity): Boolean? = null
        override suspend fun pin(channel: ChannelEntity, onMpv: Boolean) {}
        override suspend fun globalPreference() = EnginePreference.EXO_FIRST
        override suspend fun globalBudgetSecs() = 0
        override fun meta(channel: ChannelEntity) = MediaMeta(title = channel.name)
        override fun recordLadderEvent(onExo: Boolean, reason: PlayerFailureReason, detail: String) {}
        override val timeshift: TimeshiftManager get() = manager
        override suspend fun timeshiftWindowMinutes(): Int? = 15
        override suspend fun timeshiftResumeMode() = resumeMode
    }

    /** What the provider was asked for, in order. */
    private val requested = java.util.concurrent.CopyOnWriteArrayList<String>()

    private fun channel(id: Long, catchup: Boolean = false) = ChannelEntity(
        id = id,
        sourceId = 1,
        name = "ch$id",
        streamUrl = "http://127.0.0.1:${provider.localPort}/live/$id.ts",
        catchup = catchup,
    )

    private suspend fun awaitLog(engines: Engines, what: (List<String>) -> Boolean) {
        repeat(100) { if (what(engines.log.toList())) return; delay(50) }
    }

    @Test
    fun `a channel without catch-up plays from its saved copy, on both engines of the ladder`() = runBlocking {
        val engines = Engines()
        val c = LiveTuneController(scope, engines, Host())
        c.tune(channel(1))
        awaitLog(engines) { log -> log.any { it.startsWith("exo:") } }
        val exo = engines.log.first { it.startsWith("exo:") }.removePrefix("exo:")
        assertTrue(
            "ExoPlayer is given the playlist, at the live edge — not the byte stream: $exo",
            TimeshiftServer.isLocal(exo) && exo.endsWith("/live.m3u8"),
        )
        assertNotNull(c.localTimeshift.value)
        // A zoom or volume chosen on the copy is the channel's, never its loopback address's.
        assertEquals(channel(1).streamUrl, engines.exoRequest?.meta?.contentKey)

        // ExoPlayer fails: mpv is handed the same copy (its byte stream, not the playlist), never the provider.
        engines.exoWatch!!.complete("decoder error")
        awaitLog(engines) { log -> log.any { it.startsWith("mpv:") } }
        val mpv = engines.log.first { it.startsWith("mpv:") }.removePrefix("mpv:")
        assertEquals(exo.substringBeforeLast('.'), mpv.substringBeforeLast('.'))
        assertEquals("one open at the tune — no byte-stream load followed by a move onto the playlist",
            1, engines.log.count { it.startsWith("exo:") })
    }

    @Test
    fun `after a rebuild at the live edge the meter counts from that open, not the playlist's old piece`() = runBlocking {
        // Measured on the S22 2026-12-20: six audio-watchdog rebuilds reopened ExoPlayer on the copy's
        // live edge (/live.ts) while the controller still anchored the position at piece 253 — the
        // 10:38:51 rejoin — so "behind live" read 53 s -> 82 s -> 114.7 s over a picture at the edge.
        val engines = Engines()
        val c = LiveTuneController(scope, engines, Host())
        c.tune(channel(70))
        awaitLog(engines) { log -> log.any { it.startsWith("exo:") } }
        engines.exoWatch!!.complete(null)
        readLikeAPlayer(engines.exoUrl!!)
        val session = c.localTimeshift.value!!.session
        withTimeoutOrNull(10_000) {
            while (session.readingFromWallMs == null || session.pieceAt(System.currentTimeMillis()) == null) delay(50)
        }
        // Let the ring grow, then rewind onto the oldest piece: that is the playlist anchor now.
        delay(4_500)
        val oldest = session.pieceAt(0L)!!
        c.seekTimeshift(session.wallStartOf(oldest)!! + 100)
        awaitLog(engines) { log -> log.count { it.startsWith("exo:") } >= 2 }
        assertTrue("rewound onto a piece: ${engines.exoUrl}", engines.exoUrl!!.endsWith("/$oldest.m3u8"))
        // The edge moves on while the anchor stays on that piece, then the audio watchdog rebuilds:
        // ExoPlayer reopens the copy at its live edge as the byte stream.
        delay(4_500)
        val edge = engines.edgeUrlProvider!!.invoke()!!
        assertTrue("the rebuild opens the live edge: $edge", edge.endsWith("/live.ts"))
        val before = session.readingFromWallMs
        engines.exoPlay(edge, false, engines.exoRequest!!)
        readLikeAPlayer(edge)
        withTimeoutOrNull(10_000) { while (session.readingFromWallMs == before) delay(50) }
        engines.exoPositionMs = 1_000L
        val watching = c.timeshiftWatchingWallMs()!!
        assertEquals(
            "the meter counts from the rebuilt open's anchor",
            session.readingFromWallMs!! + 1_000L, watching,
        )
        assertTrue(
            "within a few seconds of live, not the old piece: ${session.playableEdgeWallMs()!! - watching} ms behind",
            session.playableEdgeWallMs()!! - watching < 4_000L,
        )
    }

    @Test
    fun `a catch-up channel keeps the provider's archive and is not saved`() = runBlocking {
        val engines = Engines()
        val c = LiveTuneController(scope, engines, Host())
        c.tune(channel(2, catchup = true))
        awaitLog(engines) { log -> log.any { it.startsWith("exo:") } }
        assertEquals("exo:${channel(2).streamUrl}", engines.log.first { it.startsWith("exo:") })
        assertNull(c.localTimeshift.value)
    }

    @Test
    fun `browsing to another channel in the pane leaves this one, and its copy is parked`() = runBlocking {
        val engines = Engines()
        val c = LiveTuneController(scope, engines, Host())
        c.tune(channel(3))
        awaitLog(engines) { log -> log.any { it.startsWith("exo:") } }
        val session = c.localTimeshift.value!!.session
        c.detach()
        c.preview(channel(4), muted = true)
        assertNull(c.localTimeshift.value)
        assertFalse("parked, not deleted", session.isClosed)
    }

    /** Watch [first], zap to another channel, come straight back: what the return offers under [mode]. */
    private suspend fun comeBack(mode: tv.own.owntv.core.settings.SettingsRepository.ResumeMode, first: Long): Pair<LiveTuneController, Engines> {
        val engines = Engines()
        val c = LiveTuneController(scope, engines, Host(mode))
        c.tune(channel(first))
        awaitLog(engines) { log -> log.any { it.startsWith("exo:") } }
        engines.exoWatch!!.complete(null)
        delay(300)
        c.tune(channel(first + 1))
        awaitLog(engines) { log -> log.count { it.startsWith("exo:") } >= 2 }
        engines.exoWatch!!.complete(null)
        c.tune(channel(first))
        awaitLog(engines) { log -> log.count { it.startsWith("exo:") } >= 3 }
        return c to engines
    }

    /** An Xtream playlist with "Prefer HLS" on. */
    private inner class PreferHlsHost : LiveTuneController.Host by Host() {
        override suspend fun sourceOf(sourceId: Long) = SourceEntity(
            id = sourceId, name = "panel", type = tv.own.owntv.core.model.SourceType.XTREAM,
            url = "http://panel.invalid/", preferHls = true,
        )
    }

    @Test
    fun `the copy is saved from the address Prefer HLS plays`() = runBlocking {
        LiveStreamQuirks.clearForTest()
        val engines = Engines()
        LiveTuneController(scope, engines, PreferHlsHost()).tune(channel(80))
        repeat(100) { if (requested.isEmpty()) delay(50) }
        assertEquals("/live/80.m3u8", requested.first())
    }

    @Test
    fun `the copy of a channel without a working m3u8 is saved from its ts`() = runBlocking {
        LiveStreamQuirks.clearForTest()
        LiveStreamQuirks.rememberNoHlsVariant(channel(81).streamUrl)
        val engines = Engines()
        LiveTuneController(scope, engines, PreferHlsHost()).tune(channel(81))
        repeat(100) { if (requested.isEmpty()) delay(50) }
        assertEquals("/live/81.ts", requested.first())
    }

    @Test
    fun `retry opens a copy again and asks nothing`() = runBlocking {
        val engines = Engines()
        val c = LiveTuneController(scope, engines, Host())
        c.tune(channel(82))
        awaitLog(engines) { log -> log.any { it.startsWith("exo:") } }
        // The error stays up long enough for the copy, which nobody reads now, to be parked.
        delay(5_000)
        assertTrue(c.retry())
        awaitLog(engines) { log -> log.count { it.startsWith("exo:") } >= 2 }
        assertTrue(engines.log.last { it.startsWith("exo:") }.contains("/live."))
        assertNull(c.localTimeshift.value!!.resumeAtWallMs)
    }

    @Test
    fun `coming back to a kept copy asks by default`() = runBlocking {
        val (c, _) = comeBack(tv.own.owntv.core.settings.SettingsRepository.ResumeMode.ASK, first = 10)
        assertNotNull("Continue where you left off? is offered", c.localTimeshift.value!!.resumeAtWallMs)
    }

    @Test
    fun `Never resume goes to the live edge without asking`() = runBlocking {
        val (c, engines) = comeBack(tv.own.owntv.core.settings.SettingsRepository.ResumeMode.NEVER, first = 20)
        assertNull(c.localTimeshift.value!!.resumeAtWallMs)
        assertTrue(engines.log.last { it.startsWith("exo:") }.contains("/live."))
    }

    @Test
    fun `Always resume reopens where the user was without asking`() = runBlocking {
        val (c, engines) = comeBack(tv.own.owntv.core.settings.SettingsRepository.ResumeMode.AUTO, first = 30)
        assertNull(c.localTimeshift.value!!.resumeAtWallMs)
        assertFalse("opened inside the copy, not at its live edge", engines.log.last { it.startsWith("exo:") }.contains("/live."))
    }

    @Test
    fun `a stall with nothing buffered ahead rewinds the saved copy instead of handing over`() = runBlocking {
        val engines = Engines()
        val c = LiveTuneController(scope, engines, Host())
        c.tune(channel(60))
        awaitLog(engines) { log -> log.any { it.startsWith("exo:") } }
        val copyUrl = engines.exoUrl!!
        assertTrue("playing the copy", TimeshiftServer.isLocal(copyUrl))
        readLikeAPlayer(copyUrl)
        // The ring has to hold a piece, and a reader has to be attached (the copy is served to readers
        // only; readingFromWallMs is what the rewind is measured from).
        val session = c.localTimeshift.value!!.session
        withTimeoutOrNull(10_000) {
            while (session.readingFromWallMs == null || session.pieceAt(System.currentTimeMillis()) == null) delay(50)
        }
        assertNotNull("a reader registered on the copy", session.readingFromWallMs)
        assertNotNull(
            "the copy received pieces",
            session.pieceAt(System.currentTimeMillis()),
        )

        // The feed stops: the playhead has reached the tail of the ring.
        assertNotNull("a reader registered on the copy", session.readingFromWallMs)
        assertNotNull("the ring holds a piece", session.pieceAt(System.currentTimeMillis()))
        engines.exoBufferedAheadMs = 31L
        engines.exoWatch!!.complete("played, then stalled for 15s without recovering")

        awaitLog(engines) { log -> log.count { it.startsWith("exo:") } >= 2 }
        val urls = engines.log.filter { it.startsWith("exo:") }.map { it.removePrefix("exo:") }
        assertTrue("re-opened the copy: $urls", urls.size >= 2 && urls.drop(1).all { TimeshiftServer.isLocal(it) })
        assertFalse("rewound inside the copy, not back to its live edge: $urls", urls.last().endsWith("/live.ts"))
        assertTrue("mpv was not given a drained ring: ${engines.log}", engines.log.none { it.startsWith("mpv:") })
        assertFalse("the tune was not abandoned", engines.log.contains("exo-abandon"))
    }

    @Test
    fun `a second give-up onto the piece the last rewind replayed opens the live feed`() = runBlocking {
        // 2026-11-15 (onn, NBC 4 NY): the flap give-up rewound onto one dead piece three times, each
        // replay dying at the same wall, until the user pressed Live. A rewind cannot carry new bytes —
        // it replays the ring that is already there — so the repeat give-up must jump to the live edge.
        val engines = Engines()
        val c = LiveTuneController(scope, engines, Host())
        c.tune(channel(62))
        awaitLog(engines) { log -> log.any { it.startsWith("exo:") } }
        readLikeAPlayer(engines.exoUrl!!)
        val session = c.localTimeshift.value!!.session
        withTimeoutOrNull(10_000) {
            while (session.readingFromWallMs == null || session.pieceAt(System.currentTimeMillis()) == null) delay(50)
        }
        // First dry stall: the rewind lands inside the copy, as always.
        val stallWatch = engines.exoWatch
        engines.exoBufferedAheadMs = 31L
        engines.exoWatch!!.complete("played, then stalled for 15s without recovering")
        awaitLog(engines) { log -> log.count { it.startsWith("exo:") } >= 2 }
        // The field loop only repeats on a dead feed — the ring stops growing, so every rewind targets
        // the same dead piece. Reproduce that: the provider goes silent, then the re-opened copy dies
        // the same way (the 12-re-buffer flap) and the ladder must NOT re-open that piece again.
        outage = true
        withTimeoutOrNull(10_000) {
            while (engines.exoWatch == null || engines.exoWatch === stallWatch) delay(50)
            while (session.playableEdgeWallMs() == null) delay(50)
        }
        // Like the field playhead (the onn sat 21.3 s into its re-opened piece), move the position into
        // the replayed piece, so "piece gain" looks real to the old guard — 2026-11-15's exact trap.
        engines.exoPositionMs = 8_000L
        engines.exoBufferedAheadMs = 31L
        engines.exoWatch!!.complete("ExoPlayer gave up mid-stream: playback kept re-buffering (12 re-buffers in 771ms, position advanced 0ms)")
        awaitLog(engines) { log -> log.count { it.startsWith("exo:") } >= 3 }
        val urls = engines.log.filter { it.startsWith("exo:") }.map { it.removePrefix("exo:") }
        assertTrue("the repeat give-up jumped to the live edge: $urls", urls.last().endsWith("/live.m3u8"))
        assertTrue("the engine is on the live address now", engines.exoUrl!!.endsWith("/live.m3u8"))
        assertFalse("no mpv hand-off: ${engines.log}", engines.log.any { it.startsWith("mpv:") })
    }

    @Test
    fun `a stall with media still buffered ahead is left to the ladder`() = runBlocking {
        val engines = Engines()
        val c = LiveTuneController(scope, engines, Host())
        c.tune(channel(61))
        awaitLog(engines) { log -> log.any { it.startsWith("exo:") } }
        engines.exoBufferedAheadMs = 4_000L
        engines.exoWatch!!.complete("played, then stalled for 15s without recovering")
        awaitLog(engines) { log -> log.any { it.startsWith("mpv:") } }
        assertTrue("the ladder still hands over: ${engines.log}", engines.log.any { it.startsWith("mpv:") })
        assertEquals("one ExoPlayer load only — no rewind", 1, engines.log.count { it.startsWith("exo:") })
    }

    /** Reads the copy at [url] as a player would: without a reader a copy parks itself after 4 s and stops saving. */
    /**
     * Read a copy the way a player does: a playlist is fetched, its segments are followed, and the reader sits
     * inside the first segment the way ExoPlayer sits inside one. Given a byte stream, it just drains it.
     */
    private fun readLikeAPlayer(url: String) = thread(isDaemon = true) {
        runCatching {
            val stream = if (url.endsWith(".m3u8")) {
                val text = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).inputStream
                    .bufferedReader().use { it.readText() }
                val segment = text.lineSequence().map { it.trim() }
                    .last { it.endsWith(".ts") }
                java.net.URL(java.net.URL(url), segment).toString()
            } else {
                url
            }
            (java.net.URL(stream).openConnection() as java.net.HttpURLConnection).inputStream.use { input ->
                val buffer = ByteArray(8192)
                while (input.read(buffer) >= 0) Unit
            }
        }
    }

    /** Waits out a copy's whole reconnect budget (1 + 2 + 4 + 8 + 8 s) and then some. */
    private suspend fun awaitGiveUp(engines: Engines, what: (List<String>) -> Boolean) {
        repeat(800) { if (what(engines.log.toList())) return; delay(50) }
    }

    @Test
    fun `a copy that loses the connection opens the channel again instead of giving up`() = runBlocking {
        val engines = Engines()
        val c = LiveTuneController(scope, engines, Host())
        val ch = channel(40)
        c.tune(ch)
        awaitLog(engines) { log -> log.any { it.startsWith("exo:") } }
        engines.exoWatch!!.complete(null)
        readLikeAPlayer(engines.exoUrl!!)
        // The playlist open waits for the first piece to close (~1.2 s): let the reader attach before
        // the outage, or a copy with no readers parks itself after four seconds and never reports the loss.
        val session = c.localTimeshift.value!!.session
        withTimeoutOrNull(10_000) { while (session.readingFromWallMs == null) delay(50) }
        assertNotNull("a reader registered on the copy", session.readingFromWallMs)
        outage = true
        // Re-tuned during the outage: the new copy is refused, so the channel plays directly.
        awaitGiveUp(engines) { log -> log.contains("exo:${ch.streamUrl}") }
        assertTrue("re-opened on its direct address: ${engines.log}", engines.log.contains("exo:${ch.streamUrl}"))
        assertFalse("never given up on screen", engines.log.contains("exo-abandon"))
        assertNull(c.localTimeshift.value)
    }

    @Test
    fun `a pane showing a copy that loses the connection previews the channel directly`() = runBlocking {
        val engines = Engines()
        val c = LiveTuneController(scope, engines, Host())
        val ch = channel(50)
        c.tune(ch)
        awaitLog(engines) { log -> log.any { it.startsWith("exo:") } }
        engines.exoWatch!!.complete(null)
        // Back from full screen: the pane keeps showing (and saving) the copy.
        c.detach()
        c.preview(ch, muted = true)
        assertNotNull(c.localTimeshift.value)
        readLikeAPlayer(engines.exoUrl!!)
        val session = c.localTimeshift.value!!.session
        withTimeoutOrNull(10_000) { while (session.readingFromWallMs == null) delay(50) }
        assertNotNull("a reader registered on the copy", session.readingFromWallMs)
        outage = true
        awaitGiveUp(engines) { log -> log.contains("exo:${ch.streamUrl}") }
        assertTrue("previewed on its direct address: ${engines.log}", engines.log.contains("exo:${ch.streamUrl}"))
        assertNull(c.localTimeshift.value)
    }

    @Test
    fun `a saved copy that never starts still leaves the channel a budget of its own to play directly`() = runBlocking {
        // A provider that accepts the connection and never answers: the copy waits, then is refused.
        val silent = ServerSocket(0)
        val held = java.util.concurrent.CopyOnWriteArrayList<java.net.Socket>()
        thread(isDaemon = true) { while (true) held += runCatching { silent.accept() }.getOrNull() ?: break }
        try {
            val engines = Engines()
            val host = object : LiveTuneController.Host by Host() {
                override suspend fun globalBudgetSecs() = 3
                override fun nowMs(): Long = System.nanoTime() / 1_000_000
            }
            val c = LiveTuneController(scope, engines, host)
            c.tune(ChannelEntity(id = 60, sourceId = 1, name = "ch60", streamUrl = "http://127.0.0.1:${silent.localPort}/live/60.ts"))
            // The wait alone outlasts the 3 s budget. The channel is still tried directly, with the whole
            // budget again, and given up when that runs out — not at once, and not never.
            val abandoned = { log: List<String> -> log.any { it.endsWith("-abandon") } }
            awaitGiveUp(engines) { log -> log.any { it.startsWith("exo:") } || abandoned(log) }
            assertTrue("played directly: ${engines.log}", engines.log.any { it.startsWith("exo:") })
            assertFalse("not given up at once: ${engines.log}", abandoned(engines.log.toList()))
            repeat(80) { if (!abandoned(engines.log.toList())) delay(50) }
            assertTrue("given up when its own budget ran out: ${engines.log}", abandoned(engines.log.toList()))
        } finally {
            held.forEach { runCatching { it.close() } }
            silent.close()
        }
    }

    @Test
    fun `a pause while the copy waits for its first data is kept when the channel then plays directly`() = runBlocking {
        val silent = ServerSocket(0)
        try {
            val engines = Engines()
            val c = LiveTuneController(scope, engines, Host())
            val ch = ChannelEntity(id = 61, sourceId = 1, name = "ch61", streamUrl = "http://127.0.0.1:${silent.localPort}/live/61.ts")
            c.tune(ch)
            delay(500)
            assertTrue("still waiting: ${engines.log}", c.opening)
            engines.waiting!!.paused = true
            awaitGiveUp(engines) { log -> log.any { it.startsWith("exo:") } }
            assertEquals("exo:${ch.streamUrl}", engines.log.last())
            assertTrue(engines.exoRequest!!.startPaused)
            assertFalse(c.opening)
        } finally {
            silent.close()
        }
    }

    // Fork: on a lost copy the controller reopens the channel's saved copy first (its openTimeshift retries
    // once), so the log sequence this upstream test waits for — a direct `exo:<stream url>` — does not
    // occur while the provider is out. Pause itself is preserved (launchTune(startPaused = pausedByUser())),
    // covered by `a pause while the copy waits for its first data is kept...` above.
    @Ignore("fork reopens the saved copy before falling back to the direct stream")
    @Test
    fun `a paused channel whose copy loses the connection is opened again paused`() = runBlocking {
        val engines = Engines()
        val c = LiveTuneController(scope, engines, Host())
        val ch = channel(41)
        c.tune(ch)
        awaitLog(engines) { log -> log.any { it.startsWith("exo:") } }
        engines.exoWatch!!.complete(null)
        assertFalse(engines.exoRequest!!.startPaused)
        engines.pausedByUser = true
        readLikeAPlayer(engines.exoUrl!!)
        outage = true
        awaitGiveUp(engines) { log -> log.contains("exo:${ch.streamUrl}") }
        assertTrue(engines.log.contains("exo:${ch.streamUrl}"))
        assertTrue(engines.exoRequest!!.startPaused)
    }

    private companion object {
        // A minimal MPEG-TS the cutter can cut: PAT, PMT naming video PID 0x101, and a random-access
        // PES header. No PCR — pieces close on the wall clock, so the ring grows pieces like a real channel.
        val PAT = tsPacket(pid = 0x0000, pusi = true, payload = byteArrayOf(
            0x00, // pointer_field
            0x00, 0xB0.toByte(), 0x0D.toByte(), // table 0, section_length 13
            0x00, 0x01, 0xC1.toByte(), 0x00, 0x00, // tsid, version, section 0, last 0
            0x00, 0x01, 0xE1.toByte(), 0x00, // program 1 -> PMT pid 0x100
            0, 0, 0, 0, // CRC (not read by TsCutter)
        ))
        val PMT = tsPacket(pid = 0x0100, pusi = true, payload = byteArrayOf(
            0x00,
            0x02, 0xB0.toByte(), 0x12.toByte(), // table 2, section_length 18
            0x00, 0x01, 0xC1.toByte(), 0x00, 0x00, // program 1, version, section 0, last 0
            0xE1.toByte(), 0x01, // PCR pid 0x101 (no PCR is sent)
            0xF0.toByte(), 0x00, // program info length 0
            0x1B, 0xE1.toByte(), 0x01, // H.264 on pid 0x101
            0xF0.toByte(), 0x00, // ES info length 0
            0, 0, 0, 0, // CRC
        ))
        val VIDEO = tsPacket(pid = 0x0101, pusi = true, randomAccess = true,
            payload = byteArrayOf(0x00, 0x00, 0x01, 0xE0.toByte()))

        private fun tsPacket(pid: Int, pusi: Boolean, randomAccess: Boolean = false, payload: ByteArray): ByteArray {
            val b = ByteArray(188)
            b[0] = 0x47
            b[1] = ((if (pusi) 0x40 else 0) or ((pid shr 8) and 0x1F)).toByte()
            b[2] = (pid and 0xFF).toByte()
            if (randomAccess) {
                b[3] = 0x31 // adaptation field + payload
                b[4] = 0x01 // adaptation_field_length
                b[5] = 0x40 // random_access_indicator
                System.arraycopy(payload, 0, b, 6, payload.size)
            } else {
                b[3] = 0x10 // payload only
                System.arraycopy(payload, 0, b, 4, payload.size)
            }
            return b
        }
    }
}
