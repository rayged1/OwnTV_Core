package tv.own.owntv.core.recording

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.RecordingDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.RecordingEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.download.DownloadServer
import tv.own.owntv.core.download.DownloadServerProfileStore
import tv.own.owntv.core.download.ServerDownloadTarget
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.live.OpenStreamRegistry
import tv.own.owntv.core.model.RecordingFailure
import tv.own.owntv.core.model.RecordingStatus
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.network.ConnectivityObserver
import tv.own.owntv.core.network.LearnedUserAgent
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.stalker.StalkerAuthManager
import tv.own.owntv.core.stalker.StalkerClient
import tv.own.owntv.core.stalker.StreamUrlResolver
import tv.own.owntv.core.storage.MediaTarget
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.PMT_PID
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.VIDEO_PID
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.packet
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.patPayload
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.pmtPayload
import java.io.File
import java.lang.reflect.Proxy
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Whole recordings against a provider on this machine: who may end one, and what it asks the provider for. */
class RecordingEngineRunTest {

    private val dir = Files.createTempDirectory("engine").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val provider = ServerSocket(0)
    private val requests = CopyOnWriteArrayList<String>()
    /** Holds after its first bytes, as a channel does whose sender has gone quiet. */
    private val holding = CountDownLatch(1)
    @Volatile private var status = "200 OK"
    /** What the channel sends before it goes quiet. */
    @Volatile private var video = ByteArray(300_000)
    /** Whole answers, given in this order before the channel itself is served. */
    private val answers = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()

    @Volatile private var row = RecordingEntity(
        id = 1, profileId = 1, channelId = 5, sourceId = 3, channelName = "Channel", title = "News",
        streamUrl = "http://127.0.0.1:${provider.localPort}/old", programmeStartMs = 0,
        programmeStopMs = System.currentTimeMillis() + 600_000,
        startMs = System.currentTimeMillis() - 1_000, stopMs = System.currentTimeMillis() + 600_000,
        filePath = File(dir, "News.ts").absolutePath,
    )
    @Volatile private var channel: ChannelEntity? = ChannelEntity(
        id = 5, sourceId = 3, name = "Channel", streamUrl = "http://127.0.0.1:${provider.localPort}/new",
    )

    init {
        thread(isDaemon = true) {
            while (!provider.isClosed) {
                val socket = runCatching { provider.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    runCatching {
                        val reader = socket.getInputStream().bufferedReader()
                        requests += generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }.joinToString("\n")
                        answers.poll()?.let { whole ->
                            socket.getOutputStream().apply {
                                write("HTTP/1.1 200 OK\r\nContent-Length: ${whole.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                write(whole)
                                flush()
                            }
                            socket.close()
                            return@thread
                        }
                        val body = video
                        socket.getOutputStream().apply {
                            write("HTTP/1.1 $status\r\nContent-Type: video/mp2t\r\n\r\n".toByteArray())
                            if (status.startsWith("200")) write(body)
                            flush()
                        }
                        if (status.startsWith("200")) {
                            holding.countDown()
                            while (reader.read() >= 0) { /* until the recorder hangs up */ }
                        }
                    }
                    socket.close()
                }
            }
        }
    }

    @After
    fun cleanUp() {
        scope.cancel()
        provider.close()
        LearnedUserAgent.forUrl = { null }
        dir.deleteRecursively()
    }

    @Suppress("UNCHECKED_CAST")
    private inline fun <reified T> fake(crossinline answer: (String, Array<Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            answer(method.name, args ?: emptyArray())
        } as T

    private val context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = dir
        override fun getNoBackupFilesDir() = dir
        override fun getCacheDir() = dir
        override fun getSystemService(name: String): Any? = null
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = preferences
    }
    private val stored = mutableMapOf<String, String>()
    private val preferences = fake<SharedPreferences> { name, args -> if (name == "getString") stored[args[0]] ?: args[1] else null }

    /** The further files of the recording, as entries of their own. */
    private val entries = CopyOnWriteArrayList<RecordingEntity>()

    private val recordings = fake<RecordingDao> { name, args ->
        when (name) {
            "getById" -> (listOf(row) + entries).firstOrNull { args[0] == it.id }
            "forFile" -> (listOf(row) + entries).firstOrNull { args[0] == it.filePath }
            "filePaths" -> (listOf(row) + entries).mapNotNull { it.filePath }
            "upsert" -> (args[0] as RecordingEntity).copy(id = 100L + entries.size).also { entries += it }.id
            "running" -> listOf(row).filter { it.status == RecordingStatus.RECORDING }
            "dueAt" -> listOf(row).filter {
                it.status in setOf(RecordingStatus.SCHEDULED, RecordingStatus.RECORDING) && it.stopMs > args[0] as Long
            }
            "update" -> { row = args[0] as RecordingEntity; Unit }
            "updateProgress" -> {
                if (args[0] == row.id) row = row.copy(
                    status = args[1] as RecordingStatus, failure = args[2] as RecordingFailure, bytes = args[3] as Long,
                    filePath = args[4] as String?, startedAt = args[5] as Long?, endedAt = args[6] as Long?,
                )
                Unit
            }
            else -> error("not expected: $name")
        }
    }

    private val streams = OpenStreamRegistry()
    /** The playlist's own Referer. */
    private var referer: String? = null

    private val remote = ServerDownloadTarget("nas", listOf("TV"), "News.ts", "TV")

    /** The recording goes onto a share. Its partial file is one of this machine's; nothing else of it answers. */
    private fun recordOntoShare(): File {
        stored["servers"] = """[{"id":"nas","root":"smb://nowhere.invalid/share","username":"u"}]"""
        row = row.copy(filePath = remote.store())
        val partial = File(dir, "on the share")
        engine.share = { _, _, _, write -> write(MediaTarget.Path(partial)) }
        return partial
    }

    private fun eventually(what: String, seconds: Int = 15, check: () -> Boolean) {
        val until = System.currentTimeMillis() + seconds * 1_000
        while (!check()) {
            assertTrue(what, System.currentTimeMillis() < until)
            Thread.sleep(20)
        }
    }

    private val settings by lazy { SettingsRepository(context, LocaleStore(preferences, null)) }

    private val engine by lazy { newEngine() }

    private fun newEngine(): RecordingEngine {
        val client = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
        val stalker = StalkerClient(client)
        return RecordingEngine(
            context = context,
            recordingDao = recordings,
            channelDao = fake<ChannelDao> { _, _ -> channel },
            client = client,
            sourceDao = fake<SourceDao> { _, _ -> SourceEntity(id = 3, name = "p", type = SourceType.M3U, url = "http://127.0.0.1/", httpReferer = referer) },
            streamUrlResolver = StreamUrlResolver(StalkerAuthManager(stalker), stalker),
            streams = streams,
            settings = settings,
            connectivity = ConnectivityObserver(context),
            activityTracker = RecordingActivityTracker(),
            server = DownloadServer(client, DownloadServerProfileStore(context)),
        )
    }

    private var room = Long.MAX_VALUE / 4

    /** Halves of [pairs] pairs as a process that died left them, and a muxer that puts one behind the other. */
    private fun leaveHalves(pairs: Int) {
        repeat(pairs * 2) { File(dir, "owntv-dash-1-$it.part").writeBytes(ByteArray(40_000)) }
        engine.join = RecordingJoin(
            context,
            mux = { inputs, output, _ -> output.writeBytes(ByteArray(inputs.sumOf { it.length() }.toInt())); true },
            tracksOf = { listOf("video/avc", "audio/mp4a-latm") },
            freeSpace = { room },
        )
    }

    private fun temps() = dir.listFiles().orEmpty().filter { it.name.startsWith("owntv-dash-") }

    @Test
    fun `a scheduled retry keeps the previous halves as another file`() = runBlocking {
        leaveHalves(pairs = 1)
        val work = scope.launch { engine.drainQueue {} }
        waitForHold()
        engine.stop(row.id)
        work.cancelAndJoin()
        assertEquals(300_000L, File(dir, "News.ts").length())
        assertEquals(80_000L, File(dir, "News (2).mp4").length())
        assertTrue(temps().isEmpty())
    }

    @Test
    fun `a retry rolling over skips a later pair that still needs joining`() {
        val kept = File(dir, "2.part").apply { writeText("old") }
        val pair = HlsPair({ File(dir, "$it.part") }, limitBytes = 1)
        pair.header(0, byteArrayOf(1))
        pair.begin(0, resumed = false)
        assertEquals("old", kept.readText())
        assertEquals(1L, File(dir, "4.part").length())
    }

    @Test
    fun `halves left by a dead process are joined pair by pair`() = runBlocking {
        leaveHalves(pairs = 2)
        row = row.copy(status = RecordingStatus.RECORDING, stopMs = System.currentTimeMillis() - 1_000)
        engine.drainQueue {}
        assertEquals(RecordingStatus.COMPLETED, row.status)
        assertEquals(File(dir, "News.mp4").absolutePath, row.filePath)
        assertEquals(80_000L, row.bytes)
        assertEquals("News (2)", entries.single().title)
        assertEquals(80_000L, File(dir, "News (2).mp4").length())
        assertTrue(temps().isEmpty())
    }

    @Test
    fun `a failed second join keeps the server target and both remaining halves`() = runBlocking {
        row = row.copy(filePath = remote.store(), status = RecordingStatus.RECORDING, stopMs = 0)
        leaveHalves(2)
        engine.join = RecordingJoin(context, mux = { inputs, output, _ ->
            if (inputs.first().name.endsWith("-2.part")) false else {
                output.writeBytes(ByteArray(80_000))
                true
            }
        }, tracksOf = { listOf("video/avc", "audio/mp4a-latm") }, freeSpace = { room })
        engine.drainQueue {}
        assertEquals(remote.store(), row.filePath)
        assertEquals(RecordingFailure.UNKNOWN, row.failure)
        assertEquals(2, temps().size)
        val staged = engine.stage(remote)
        leaveHalves(0)
        val result = engine.join.join(row.id, staged)
        assertEquals(1, result.made)
        assertEquals(80_000L, RecordingParts(context, staged).others().single().length())
    }

    @Test
    fun `a join that had no room says so and is made up for later`() = runBlocking {
        leaveHalves(pairs = 1)
        room = 0
        row = row.copy(status = RecordingStatus.RECORDING, stopMs = System.currentTimeMillis() - 1_000)
        engine.drainQueue {}
        assertEquals(RecordingStatus.FAILED, row.status)
        assertEquals(RecordingFailure.NO_SPACE, row.failure)
        assertEquals(2, temps().size)

        val ended = row.endedAt
        Thread.sleep(20)
        room = Long.MAX_VALUE / 4
        engine.drainQueue {}
        assertEquals(RecordingStatus.COMPLETED, row.status)
        assertEquals(RecordingFailure.NONE, row.failure)
        assertEquals("it ended when it ended", ended, row.endedAt)
        assertTrue(temps().isEmpty())
    }

    @Test
    fun `halves without a recording are deleted after a week, those of one still to come are not`() = runBlocking {
        leaveHalves(pairs = 1)
        val week = 7 * 24 * 60 * 60_000L
        fun halves(id: Int, age: Long) = File(dir, "owntv-dash-$id-0.part")
            .apply { writeBytes(ByteArray(10)); setLastModified(System.currentTimeMillis() - age) }
        halves(98, week - 60_000) // may belong to a recording of another device
        halves(99, week + 60_000)
        row = row.copy(status = RecordingStatus.SCHEDULED, startMs = Long.MAX_VALUE - 1, stopMs = 0)
        engine.drainQueue {}
        assertEquals(listOf("owntv-dash-1-0.part", "owntv-dash-1-1.part", "owntv-dash-98-0.part"), temps().map { it.name }.sorted())
    }

    /** A drive of another device holds halves under a number that is used here too. */
    @Test
    fun `halves in another folder than the recording's are not joined into it`() = runBlocking {
        val drive = File(dir, "drive").apply { mkdirs() }
        val foreign = File(drive, "owntv-dash-1-0.part").apply { writeBytes(ByteArray(10)) }
        entries += row.copy(id = 50, filePath = File(drive, "Film.ts").absolutePath, status = RecordingStatus.COMPLETED)
        row = row.copy(status = RecordingStatus.COMPLETED, stopMs = 0, bytes = 5)
        val before = row
        engine.drainQueue {}
        assertEquals(before, row)
        assertTrue(foreign.exists())
    }

    /** Its start-up work never gets past the first query. */
    private fun manager(): RecordingManager {
        val dao = fake<RecordingDao> { name, args ->
            when (name) {
                "scheduled" -> kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
                "forProgramme" -> null
                "delete" -> { deleted += (args[0] as RecordingEntity).id; Unit }
                "getById" -> row.takeIf { args[0] == it.id }
                "updateProgress" -> { row = row.copy(status = args[1] as RecordingStatus, failure = args[2] as RecordingFailure); Unit }
                else -> error("not expected: $name")
            }
        }
        return RecordingManager(
            context, dao, fake<SourceDao> { _, _ -> null }, settings, OpenStreamRegistry(), engine,
            RecordingScheduler(context, dao), fake<ChannelDao> { _, _ -> null }, fake { _, _ -> null },
            liveSettings = { tv.own.owntv.core.customize.SectionCustomizations() },
        )
    }
    private val deleted = CopyOnWriteArrayList<Long>()

    @Test
    fun `a stop leaves the reason the engine wrote down`() = runBlocking {
        row = row.copy(status = RecordingStatus.FAILED, failure = RecordingFailure.NO_SPACE)
        manager().stop(row).join()
        assertEquals(RecordingFailure.NO_SPACE, row.failure)
        row = row.copy(status = RecordingStatus.RECORDING, failure = RecordingFailure.NONE)
        manager().stop(row)
        eventually("one the system cut off is ended") { row.status == RecordingStatus.FAILED }
    }

    @Test
    fun `deleting a recording takes its halves with it`() {
        leaveHalves(pairs = 2)
        File(dir, "News.ts").writeBytes(ByteArray(10))
        row = row.copy(status = RecordingStatus.FAILED, failure = RecordingFailure.NO_SPACE)
        manager().delete(row)
        val until = System.currentTimeMillis() + 10_000
        while (deleted.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(20)
        assertEquals(listOf(1L), deleted.toList())
        assertTrue(temps().isEmpty())
        assertTrue(!File(dir, "News.ts").exists())
    }

    @Test
    fun `deleting takes the halves and the unlisted further files, never another entry's file`() = runBlocking {
        leaveHalves(pairs = 1)
        File(dir, "News (2).mp4").writeBytes(ByteArray(10))
        File(dir, "News (3).mp4").writeBytes(ByteArray(10))
        entries += row.copy(id = 50, filePath = File(dir, "News (3).mp4").absolutePath)
        engine.deleteLeftovers(row)
        assertTrue(temps().isEmpty())
        assertTrue(!File(dir, "News (2).mp4").exists())
        assertTrue(File(dir, "News (3).mp4").exists())
    }

    private fun waitForHold() {
        assertTrue("the provider was asked", holding.await(20, TimeUnit.SECONDS))
        Thread.sleep(500) // the recorder is inside a read that gives nothing now
    }

    @Test
    fun `stopping ends a blocked read at once and finishes the recording`() = runBlocking {
        val work = scope.launch { engine.drainQueue {} }
        waitForHold()
        val asked = System.nanoTime()
        engine.stop(1)
        val tookMs = (System.nanoTime() - asked) / 1_000_000
        assertTrue("took ${tookMs}ms", tookMs < 2_000)
        assertEquals(RecordingStatus.COMPLETED, row.status)
        assertEquals(300_000L, row.bytes)
        assertEquals(300_000L, File(dir, "News.ts").length())
        work.cancelAndJoin()
    }

    @Test
    fun `the system ending the work leaves the recording open, and the next run goes on in the same file`() = runBlocking {
        val work = scope.launch { engine.drainQueue {} }
        waitForHold()
        work.cancelAndJoin()
        assertEquals(RecordingStatus.RECORDING, row.status)
        assertEquals(300_000L, row.bytes)

        val again = scope.launch { engine.drainQueue {} }
        val until = System.currentTimeMillis() + 10_000
        while (File(dir, "News.ts").length() < 600_000 && System.currentTimeMillis() < until) Thread.sleep(50)
        engine.stop(1)
        assertEquals(RecordingStatus.COMPLETED, row.status)
        assertEquals(600_000L, row.bytes)
        again.cancelAndJoin()
    }

    @Test
    fun `the channel's present link is asked for, with the User-Agent that was learned for it`() = runBlocking {
        referer = "http://referer.test/"
        LearnedUserAgent.forUrl = { if (it.endsWith("/new")) "Learned/1" else null }
        val work = scope.launch { engine.drainQueue {} }
        waitForHold()
        engine.stop(1)
        work.cancelAndJoin()
        val request = requests.first().lines()
        assertTrue(request.first(), request.first().startsWith("GET /new "))
        assertTrue("User-Agent: Learned/1" in request)
        assertTrue("the playlist's Referer goes along", "Referer: http://referer.test/" in request)
    }

    @Test
    fun `a channel whose connection drops goes on in the same file`() = runBlocking {
        answers += ByteArray(80_000) // ends here, as a live channel never does of its own accord
        val work = scope.launch { engine.drainQueue {} }
        waitForHold()
        eventually("both connections are in the file") { File(dir, "News.ts").length() == 380_000L }
        assertEquals(RecordingStatus.RECORDING, row.status)
        engine.stop(1)
        assertEquals(RecordingStatus.COMPLETED, row.status)
        assertEquals(380_000L, row.bytes)
        assertTrue("no second entry", entries.isEmpty())
        work.cancelAndJoin()
    }

    @Test
    fun `a channel that left the playlist is tried by its old link and named as the reason`() = runBlocking {
        channel = null
        status = "404 Not Found"
        row = row.copy(stopMs = System.currentTimeMillis() + 3_000)
        val work = scope.launch { engine.drainQueue {} }
        work.join()
        assertTrue(requests.first().startsWith("GET /old "))
        assertEquals(RecordingStatus.FAILED, row.status)
        assertEquals(RecordingFailure.CHANNEL_GONE, row.failure)
    }

    // --- Onto a share ---

    @Test
    fun `an interrupted recording onto a share keeps the size it has there`() = runBlocking {
        val partial = recordOntoShare()
        val work = scope.launch { engine.drainQueue {} }
        waitForHold()
        work.cancelAndJoin()
        assertEquals(300_000L, partial.length())
        assertEquals(RecordingStatus.RECORDING, row.status)
        assertEquals(300_000L, row.bytes)
    }

    @Test
    fun `what is here is sent, only what is not here is on the share already`() = runBlocking {
        recordOntoShare()
        row = row.copy(bytes = 300_000)
        val here = File(dir, "${remote.id}.mp4")
        assertTrue(engine.keptOnShare(row, MediaTarget.Path(here)))
        here.writeBytes(ByteArray(300_000))
        assertTrue(!engine.keptOnShare(row, MediaTarget.Path(here)))
        assertTrue(!engine.keptOnShare(row.copy(filePath = File(dir, "News.ts").path), MediaTarget.Path(File(dir, "News.ts"))))
    }

    /** It is waiting for the system to let it go on, and the user does not want it to. */
    @Test
    fun `stopping an interrupted recording onto a share ends it`() {
        recordOntoShare()
        row = row.copy(status = RecordingStatus.RECORDING, bytes = 300_000)
        manager().stop(row)
        eventually("ended") { row.status != RecordingStatus.RECORDING }
        assertEquals(remote.store(), row.filePath)
    }

    @Test
    fun `an answer with nothing in it does not settle where the recording is kept`() = runBlocking {
        recordOntoShare()
        answers += ByteArray(0)
        answers += "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-MAP:URI=\"i\"\n#EXTINF:4,\na\n#EXT-X-ENDLIST\n".toByteArray()
        answers += "init".toByteArray()
        answers += ByteArray(80_000)
        kotlinx.coroutines.withTimeout(20_000) { engine.drainQueue {} }
        assertEquals(80_004L, File(dir, "${remote.id}.mp4").length())
    }

    @Test
    fun `an error page sent as a channel is not recorded`() = runBlocking {
        repeat(9) { answers += "\n<!DOCTYPE html><html><body>Too many users</body></html>".toByteArray() }
        row = row.copy(stopMs = System.currentTimeMillis() + 2_000)
        engine.drainQueue {}
        assertEquals(RecordingFailure.STREAM_UNAVAILABLE, row.failure)
        assertEquals(0L, File(dir, "News.ts").length())
    }

    @Test
    fun `a recording whose upload failed can be deleted while its server is away`() {
        recordOntoShare()
        val staged = File(dir, "${remote.id}.ts").apply { writeBytes(ByteArray(80_000)) }
        row = row.copy(status = RecordingStatus.FAILED, failure = RecordingFailure.SERVER_UNAVAILABLE, bytes = 80_000)
        manager().delete(row)
        eventually("the row is gone") { deleted.isNotEmpty() }
        assertEquals(listOf(1L), deleted.toList())
        assertTrue(!staged.exists())
    }

    /** A recording whose upload failed: 80 000 bytes of it wait here, and its server is still away. */
    private fun leaveUnsent(): File {
        stored["servers"] = """[{"id":"nas","root":"http://127.0.0.1:1/dav/","username":""}]"""
        row = row.copy(
            filePath = remote.store(), status = RecordingStatus.FAILED,
            failure = RecordingFailure.SERVER_UNAVAILABLE, bytes = 80_000,
        )
        return File(dir, "${remote.id}.ts").apply { writeBytes(ByteArray(80_000)) }
    }

    @Test
    fun `retrying an unsent recording goes on behind what is there`() = runBlocking {
        val staged = leaveUnsent()
        assertEquals(RecordingStatus.RECORDING, engine.goOn(row)?.status)
        val work = scope.launch { engine.drainQueue {} }
        waitForHold()
        engine.stop(row.id)
        work.cancelAndJoin()
        assertEquals(380_000L, staged.length())
        assertEquals(RecordingFailure.SERVER_UNAVAILABLE, row.failure)
        assertEquals(remote.store(), row.filePath)
    }

    @Test
    fun `an unsent recording whose programme is over is only sent`() = runBlocking {
        val staged = leaveUnsent()
        row = row.copy(stopMs = System.currentTimeMillis() - 1_000)
        engine.goOn(row)
        engine.drainQueue {}
        assertTrue(requests.isEmpty())
        assertEquals(80_000L, staged.length())
        assertEquals(RecordingStatus.FAILED, row.status)
        assertEquals(RecordingFailure.SERVER_UNAVAILABLE, row.failure)
        assertEquals(80_000L, row.bytes)
    }

    @Test
    fun `one from the archive is sent and not fetched again`() = runBlocking {
        val staged = leaveUnsent()
        row = row.copy(programmeStopMs = row.startMs - 60_000)
        engine.goOn(row)
        engine.drainQueue {}
        assertTrue(requests.isEmpty())
        assertEquals(80_000L, staged.length())
    }

    @Test
    fun `only old files that no recording names are cleared away`() = runBlocking {
        val week = System.currentTimeMillis() - 8 * 24 * 60 * 60_000L
        val staged = leaveUnsent().apply { setLastModified(week) }
        fun file(name: String, at: Long) = File(dir, name).apply { writeText("x"); setLastModified(at) }
        val lost = file("${java.util.UUID.randomUUID()}.ts", week)
        val fresh = file("${java.util.UUID.randomUUID()}.mp4", System.currentTimeMillis())
        val other = file("something.ts", week)
        engine.drainQueue {}
        assertTrue(!lost.exists())
        assertTrue(staged.exists() && fresh.exists() && other.exists())
    }

    @Test
    fun `a recording without a server to go to is not taken up`() = runBlocking {
        leaveUnsent()
        stored.remove("servers")
        assertEquals(null, engine.goOn(row))
        assertEquals(RecordingStatus.FAILED, row.status)
    }

    // --- Letting go of the connection ---

    @Test
    fun `a stop frees the connection before the file is put together, a delete waits for all of it`() = runBlocking {
        val work = scope.launch { engine.drainQueue {} }
        waitForHold()
        leaveHalves(pairs = 1)
        val joining = CountDownLatch(1)
        val mayJoin = CountDownLatch(1)
        engine.join = RecordingJoin(
            context,
            mux = { _, output, _ -> joining.countDown(); mayJoin.await(); output.writeBytes(ByteArray(80_000)); true },
            tracksOf = { listOf("video/avc", "audio/mp4a-latm") },
            freeSpace = { room },
        )
        assertEquals(1, streams.openOn(3).recording)
        val manager = manager()
        val free = manager.stop(row)
        assertTrue("the join began", joining.await(10, TimeUnit.SECONDS))
        kotlinx.coroutines.withTimeout(2_000) { free.join() }
        assertEquals(0, streams.openOn(3).recording)
        assertEquals("still being written down", RecordingStatus.RECORDING, row.status)

        manager.delete(row)
        Thread.sleep(500)
        assertTrue("the join still has the files", deleted.isEmpty())
        mayJoin.countDown()
        eventually("deleted") { deleted.isNotEmpty() }
        assertTrue(temps().isEmpty())
        work.cancelAndJoin()
    }

    // --- From the archive ---

    /** Half-second pictures from [from] to [until] s, a keyframe every two seconds. */
    private fun ts(from: Int, until: Int): ByteArray = java.io.ByteArrayOutputStream().apply {
        write(packet(pid = 0, pusi = true, payload = patPayload()))
        write(packet(pid = PMT_PID, pusi = true, payload = pmtPayload()))
        for (ms in from * 1_000L until until * 1_000L step 500) write(packet(pid = VIDEO_PID, pusi = true, rai = ms % 2_000 == 0L, pcrMs = ms))
    }.toByteArray()

    @Test
    fun `repeated short archive answers leave playable video with a reason`() = runBlocking {
        row = row.copy(programmeStopMs = 600_000)
        repeat(4) { answers.add(ts(0, 180)) }
        engine.drainQueue {}
        assertEquals(4, requests.size)
        assertEquals(RecordingStatus.COMPLETED, row.status)
        assertEquals(RecordingFailure.NETWORK, row.failure)
        assertEquals(ts(0, 180).size.toLong(), row.bytes)
    }

    @Test
    fun `an archive continues after the engine loses all memory`() = resumeArchive(true)

    @Test
    fun `the archive may end a little early but not halfway through`() {
        assertTrue(archiveShort(3_600_000, 1_800_000))
        assertTrue(!archiveShort(3_600_000, 3_510_000))
        assertTrue(!archiveShort(120_000, 117_000))
    }

    @Test
    fun `a programme from the archive is asked for from where it broke off`() = resumeArchive(false)

    private fun resumeArchive(restart: Boolean) = runBlocking {
        video = ts(0, 600)
        row = row.copy(
            programmeStopMs = 0, streamUrl = "http://127.0.0.1:${provider.localPort}/timeshift/u/p/60/2026-01-01:20-55/7.ts",
        )
        val work = scope.launch { engine.drainQueue {} }
        waitForHold()
        // A killed process gets no chance to write a final checkpoint.
        val checkpoint = File(dir, "archive-${row.id}.resume")
        val beforeStop = if (restart) checkpoint.readBytes() else null
        work.cancelAndJoin()
        if (beforeStop != null) checkpoint.writeBytes(beforeStop)
        val next = if (restart) newEngine() else engine
        val again = scope.launch { next.drainQueue {} }
        eventually("asked again") { requests.size > 1 }
        again.cancelAndJoin()
        assertTrue(requests[0], requests[0].startsWith("GET /timeshift/u/p/60/2026-01-01:20-55/7.ts "))
        assertTrue(requests[1], requests[1].startsWith("GET /timeshift/u/p/51/2026-01-01:21-04/7.ts "))
    }
}
