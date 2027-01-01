package tv.own.owntv.core.recording

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import org.junit.After
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.RecordingDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.RecordingEntity
import tv.own.owntv.core.download.DownloadServer
import tv.own.owntv.core.download.DownloadServerProfileStore
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.live.OpenStreamRegistry
import tv.own.owntv.core.model.RecordingFailure
import tv.own.owntv.core.model.RecordingStatus
import tv.own.owntv.core.network.ConnectivityObserver
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.stalker.StalkerAuthManager
import tv.own.owntv.core.stalker.StalkerClient
import tv.own.owntv.core.stalker.StreamUrlResolver
import tv.own.owntv.core.storage.MediaTarget
import java.io.File
import java.io.FileNotFoundException
import java.lang.reflect.Proxy
import java.nio.file.Files

/**
 * Recordings in a folder of the system picker: the name follows what is inside, and with it the file's
 * address changes. Runs the system's own document classes against a provider that behaves like the one for
 * internal storage and drives, where the address holds the path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RecordingDocumentNameTest {

    /** The test framework asks the way Android 7 did, which the system's document class refuses. */
    class Door : ContentProvider() {
        private val folder = Folder()
        override fun attachInfo(context: Context, info: ProviderInfo) {
            super.attachInfo(context, info)
            folder.attachInfo(context, info)
        }
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? =
            folder.query(uri, projection, null, null)
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle? = folder.call(method, arg, extras)
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? = folder.openFile(uri, mode)
        override fun getType(uri: Uri): String? = folder.getType(uri)
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    }

    class Folder : DocumentsProvider() {
        override fun onCreate() = true
        private fun file(id: String) = File(dir, id.substringAfter(':'))
        override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(emptyArray())
        override fun queryChildDocuments(parent: String?, projection: Array<out String>?, order: String?): Cursor = MatrixCursor(emptyArray())
        override fun isChildDocument(parent: String, id: String) = true
        override fun queryDocument(id: String, projection: Array<out String>?): Cursor {
            val file = file(id).takeIf(File::exists) ?: throw FileNotFoundException(id)
            val columns = projection ?: arrayOf(Document.COLUMN_DOCUMENT_ID)
            return MatrixCursor(columns).apply {
                addRow(columns.map {
                    when (it) {
                        Document.COLUMN_DOCUMENT_ID -> id
                        Document.COLUMN_DISPLAY_NAME -> file.name
                        Document.COLUMN_SIZE -> file.length()
                        else -> null
                    }
                })
            }
        }
        override fun openDocument(id: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
            ParcelFileDescriptor.open(file(id), ParcelFileDescriptor.parseMode(mode))
        override fun createDocument(parent: String, mime: String, name: String): String {
            // Like the system's: a name in use gets a number, nothing is overwritten.
            val free = sequenceOf(name).plus(generateSequence(1) { it + 1 }.map { "${name.substringBeforeLast('.')} ($it).${name.substringAfterLast('.')}" })
                .first { File(file(parent), it).createNewFile() }
            return "$parent/$free"
        }
        override fun renameDocument(id: String, name: String): String? {
            if (refuses) throw UnsupportedOperationException("Rename not supported")
            val from = file(id)
            check(from.renameTo(File(from.parentFile, name)))
            return answer(id.substringBeforeLast('/') + "/" + name)
        }
        override fun deleteDocument(id: String) { file(id).delete() }

        companion object {
            lateinit var dir: File
            var refuses = false
            /** What it says the new address is. */
            var answer: (String) -> String? = { it }
        }
    }

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val root = Files.createTempDirectory("picked").toFile()
    private val folder = File(root, "TV").apply { mkdirs() }

    @Before
    fun setUp() {
        Folder.dir = root
        Folder.refuses = false
        Folder.answer = { it }
        // The room on the volume is asked for before a join.
        android.os.Environment.getExternalStorageDirectory().mkdirs()
        Robolectric.buildContentProvider(Door::class.java).create(
            ProviderInfo().apply {
                authority = AUTHORITY
                exported = true
                grantUriPermissions = true
                readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
                writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
            },
        )
    }

    @After
    fun cleanUp() { root.deleteRecursively() }

    private fun at(id: String) = MediaTarget.Document(
        context, DocumentsContract.buildDocumentUriUsingTree(DocumentsContract.buildTreeDocumentUri(AUTHORITY, "primary:"), id),
    )

    private fun picked() = at("primary:TV/News.ts")
    private fun named() = at("primary:TV/News.mp4")
    private fun files() = folder.list().orEmpty().sorted()
    private fun content(name: String) = File(folder, name).readBytes().firstOrNull()?.toInt()?.toChar()
    private fun leave(name: String, content: Char, bytes: Int = SIZE) = File(folder, name).writeBytes(ByteArray(bytes) { content.code.toByte() })

    private val rows = java.util.concurrent.ConcurrentSkipListMap<Long, RecordingEntity>()

    /** The app dies when it is about to write down an `.mp4` name. */
    @Volatile private var dies = false

    @Suppress("UNCHECKED_CAST")
    private inline fun <reified T> fake(crossinline answer: (String, Array<Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            answer(method.name, args ?: emptyArray())
        } as T

    private val recordings = fake<RecordingDao> { name, args ->
        when (name) {
            "getById" -> rows[args[0]]
            "forFile" -> rows.values.firstOrNull { it.filePath == args[0] }
            "filePaths" -> rows.values.mapNotNull { it.filePath }
            "running" -> rows.values.filter { it.status == RecordingStatus.RECORDING }
            "dueAt" -> emptyList<RecordingEntity>()
            "upsert" -> (args[0] as RecordingEntity).copy(id = 100L + rows.size).also { rows[it.id] = it }.id
            "updateProgress" -> {
                check(!(dies && (args[4] as String).endsWith("mp4"))) { "dead" }
                rows.computeIfPresent(args[0] as Long) { _, row ->
                    row.copy(status = args[1] as RecordingStatus, failure = args[2] as RecordingFailure, bytes = args[3] as Long, filePath = args[4] as String?)
                }
                Unit
            }
            else -> error("not expected: $name")
        }
    }

    /** A new one each time, as after a start of the app. */
    private fun engine(): RecordingEngine {
        val client = OkHttpClient()
        val stalker = StalkerClient(client)
        return RecordingEngine(
            context = context,
            recordingDao = recordings,
            channelDao = fake<ChannelDao> { _, _ -> null },
            client = client,
            sourceDao = fake<SourceDao> { _, _ -> null },
            streamUrlResolver = StreamUrlResolver(StalkerAuthManager(stalker), stalker),
            streams = OpenStreamRegistry(),
            settings = settings,
            connectivity = ConnectivityObserver(context),
            activityTracker = RecordingActivityTracker(),
            server = DownloadServer(client, DownloadServerProfileStore(context)),
        ).also { it.join = joiner }
    }
    private val settings by lazy { SettingsRepository(context, LocaleStore(context.getSharedPreferences("locale", 0), null)) }

    /** Puts the picture's half into the file and leaves the sound out: enough to tell whose file it is. */
    private val joiner by lazy {
        RecordingJoin(
            context,
            mux = { inputs, output, _ -> inputs[0].copyTo(output, overwrite = true); true },
            tracksOf = { listOf("video/avc", "audio/mp4a-latm") },
            freeSpace = { Long.MAX_VALUE / 4 },
        )
    }

    /** A recording whose programme is over, with one pair of halves for each of [pairs]; its file is empty until they are joined. */
    private fun recorded(id: Long, pairs: String, status: RecordingStatus = RecordingStatus.RECORDING, bytes: Long = 0) {
        rows[id] = RecordingEntity(
            id = id, profileId = 1, channelId = id, sourceId = 3, channelName = "Channel", title = "News", streamUrl = "http://localhost/",
            programmeStartMs = 0, programmeStopMs = 1, startMs = 0, stopMs = 1, filePath = picked().stored, status = status, bytes = bytes,
        )
        if (pairs.isEmpty()) return
        File(folder, "News.ts").createNewFile()
        pairs.forEachIndexed { pair, content ->
            for (half in 0..1) joiner.temp(id, picked(), pair * 2 + half).writeBytes(ByteArray(SIZE) { content.code.toByte() })
        }
    }

    private fun run() = runBlocking { engine().drainQueue {} }

    /** What the list opens for the recording. */
    private fun plays(id: Long): Char? = MediaTarget.of(context, rows[id]?.filePath)?.openInput()?.use { it.read().toChar() }

    private fun finishedAs(id: Long, target: MediaTarget) {
        assertEquals(RecordingStatus.COMPLETED, rows[id]?.status)
        assertEquals(target.stored, rows[id]?.filePath)
        assertEquals(SIZE.toLong(), rows[id]?.bytes)
    }

    @Test
    fun `picture and sound joined are named as MP4, and further files become entries beside it`() {
        recorded(7, "ab")
        run()
        assertEquals(listOf("News (2).mp4", "News.mp4"), files())
        finishedAs(7, named())
        assertEquals('a', plays(7))
        assertEquals("News (2)", rows[101]?.title)
        assertEquals('b', plays(101))
    }

    @Test
    fun `a folder that does not rename keeps the name, and everything else works`() {
        Folder.refuses = true
        recorded(7, "ab")
        run()
        assertEquals(listOf("News (2).mp4", "News.ts"), files())
        finishedAs(7, picked())
        assertEquals('a', plays(7))
        assertEquals('b', plays(101))
    }

    @Test
    fun `whatever address the folder answers, the file is found and no other is taken`() {
        val answers = listOf<(String) -> String?>({ null }, { "primary:TV/Nowhere.mp4" }, { "primary:TV/Other.mp4" }, { error("lost") })
        for (answer in answers) {
            leave("Other.mp4", 'x', SIZE + 1)
            Folder.answer = answer
            recorded(7, "a")
            run()
            finishedAs(7, named())
            assertEquals('a', plays(7))
            assertEquals('x', content("Other.mp4"))
            File(folder, "News.mp4").delete()
        }
    }

    @Test
    fun `a file renamed just before the app died is found again and finished`() {
        recorded(7, "ab")
        dies = true
        run()
        assertEquals(listOf("News (2).mp4", "News.mp4"), files())
        assertEquals(picked().stored, rows[7]?.filePath)
        dies = false
        run()
        finishedAs(7, named())
        assertEquals('b', plays(101))
        assertEquals(listOf("News (2).mp4", "News.mp4"), files())
    }

    @Test
    fun `deleting a recording that was renamed just before the app died takes its file along`() = runBlocking {
        recorded(7, "a")
        dies = true
        run()
        engine().deleteLeftovers(requireNotNull(rows[7]))
        assertEquals(emptyList<String>(), files())
    }

    @Test
    fun `a file of the same name that is not the recording's is neither taken nor deleted`() = runBlocking {
        leave("News.mp4", 'x')
        // The recording's own file is gone. Not the size that was noted; the right size, but ended or never begun.
        recorded(7, "", RecordingStatus.RECORDING, bytes = SIZE - 1L)
        recorded(8, "", RecordingStatus.RECORDING, bytes = 0)
        recorded(9, "", RecordingStatus.COMPLETED, bytes = SIZE.toLong())
        recorded(10, "", RecordingStatus.SCHEDULED, bytes = SIZE.toLong())
        for (id in 7L..10L) engine().deleteLeftovers(requireNotNull(rows[id]))
        run()
        // All of it fits, but it is another entry's.
        recorded(11, "", RecordingStatus.RECORDING, bytes = SIZE.toLong())
        rows[12] = requireNotNull(rows[9]).copy(id = 12, filePath = named().stored)
        engine().deleteLeftovers(requireNotNull(rows[11]))
        run()
        assertEquals('x', content("News.mp4"))
        assertTrue((7L..11L).all { rows[it]?.filePath == picked().stored })
    }

    @Test
    fun `two recordings of the same name each keep their own file`() {
        recorded(7, "a")
        recorded(8, "b") // both were given the same empty file
        run()
        assertEquals(listOf("News.mp4", "News.ts"), files())
        finishedAs(7, named())
        finishedAs(8, picked())
        assertEquals('a', plays(7))
        assertEquals('b', plays(8))
        runBlocking { engine().deleteLeftovers(requireNotNull(rows[8])) }
        assertEquals('a', plays(7))
    }

    private fun fragments(): RecordingOutput {
        File(folder, "News.ts").createNewFile()
        val output = RecordingOutput(picked(), RecordingParts(context, picked()), limitBytes = 6)
        output.beginFragments("init".toByteArray())
        for (text in listOf("aaa", "bbb")) {
            output.beginSegment(resumed = false)
            output.write(text.toByteArray(), 0, 3)
            output.endSegment()
        }
        return output
    }

    @Test
    fun `fragments go into an MP4, and so do the further files`() {
        val output = fragments()
        assertEquals(named().stored, output.first.stored)
        assertEquals(listOf("News (2).mp4", "News.mp4"), files())
        assertArrayEquals("initaaa".toByteArray(), File(folder, "News.mp4").readBytes())
        assertArrayEquals("initbbb".toByteArray(), File(folder, "News (2).mp4").readBytes())
        // The next run finds the last file by name.
        assertEquals(14L, RecordingOutput(output.first, RecordingParts(context, output.first)).totalBytes)
    }

    @Test
    fun `fragments whose name is refused or taken keep it, and the further files are named after what is inside`() {
        Folder.refuses = true
        assertEquals(picked().stored, fragments().first.stored)
        assertEquals(listOf("News (2).mp4", "News.ts"), files())
        files().forEach { File(folder, it).delete() }
        Folder.refuses = false
        leave("News.mp4", 'x')
        assertEquals(picked().stored, fragments().first.stored)
        assertEquals(listOf("News (2).mp4", "News.mp4", "News.ts"), files())
        assertEquals('x', content("News.mp4"))
    }

    private companion object {
        const val AUTHORITY = "tv.own.owntv.test.documents"
        const val SIZE = 40_000
    }
}
