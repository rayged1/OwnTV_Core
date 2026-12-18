package tv.own.owntv.core.recording

import android.media.MediaExtractor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.RecordingEntity
import tv.own.owntv.core.database.ownTVTestDatabase
import tv.own.owntv.core.download.*
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.live.OpenStreamRegistry
import tv.own.owntv.core.model.RecordingStatus
import tv.own.owntv.core.network.ConnectivityObserver
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.stalker.*

/** Real Android recorder, database, Keystore and muxer. All network responses are local fixtures. */
@RunWith(AndroidJUnit4::class)
class RecordingPipelineTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val key = ByteArray(16) { it.toByte() }
    private val clear = ByteArray(188 * 400) { (it % 177).toByte() }
    private val encrypted = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ByteArray(16)))
    }.doFinal(clear)
    private var upload = byteArrayOf()
    private var attempts = 0
    private var full = false
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val req = chain.request()
        var status = 200
        val body = when (req.method) {
            "PROPFIND" -> {
                status = 207
                val free = if (full) 1 else 999999999
                """<multistatus xmlns="DAV:"><response><href>/</href><propstat><prop><quota-available-bytes>$free</quota-available-bytes></prop></propstat></response></multistatus>""".toByteArray()
            }
            "HEAD" -> { status = 404; byteArrayOf() }
            "PUT" -> {
                if (++attempts == 1) status = 503
                upload = Buffer().also { req.body!!.writeTo(it) }.readByteArray()
                byteArrayOf()
            }
            "MOVE" -> { assertEquals("F", req.header("Overwrite")); byteArrayOf() }
            "DELETE" -> byteArrayOf() // a failed upload removes its partial file before the retry

            "GET" -> when (val name = req.url.pathSegments.last()) {
                "test.m3u8" -> """
                    #EXTM3U
                    #EXT-X-TARGETDURATION:4
                    #EXT-X-MEDIA-SEQUENCE:0
                    #EXT-X-KEY:METHOD=AES-128,URI="test.key"
                    #EXTINF:4,
                    test.ts
                    #EXT-X-ENDLIST
                """.trimIndent().toByteArray()
                "test.key" -> key
                "test.ts" -> encrypted
                else -> app.assets.open("recording/$name").use { it.readBytes() }
            }
            else -> error(req.method)
        }
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
            .body(body.toResponseBody()).build()
    }.build()

    @Test(timeout = 35000) fun encryptedHlsRetriesUpload() {
        record("m3u8")
        assertArrayEquals(clear, upload)
        assertEquals(2, attempts)
    }

    @Test(timeout = 35000) fun dashMuxesBothTracksBeforeUpload() {
        record("mpd")
        val file = File.createTempFile("mux", ".mp4", app.cacheDir)
        val extractor = MediaExtractor()
        try {
            file.writeBytes(upload)
            extractor.setDataSource(file.path)
            assertEquals(2, extractor.trackCount)
        } finally {
            extractor.release()
            file.delete()
        }
    }

    @Test(timeout = 35000) fun quotaRefusalNeverUploads() {
        full = true
        record("m3u8")
        assertEquals(0, attempts)
    }

    @Test(timeout = 35000) fun interruptedRemoteRecordingPublishesWhatItCaptured() {
        record("m3u8", interrupted = true)
        assertArrayEquals(clear, upload)
    }

    private fun record(ext: String, interrupted: Boolean = false) = runBlocking(Dispatchers.IO) {
        val db = ownTVTestDatabase()
        try {
            val pid = db.profileDao().insert(ProfileEntity(name = "test", avatarColor = 0))
            val profiles = DownloadServerProfileStore(app)
            val profile = profiles.save(DownloadServerProfile("test", "Fixture", "https://example.test", "user"), "test")
            val server = DownloadServer(client, profiles)
            val stalker = StalkerClient(client)
            val settings = SettingsRepository(app, LocaleStore(app.getSharedPreferences("test", 0), app))
            val engine = RecordingEngine(app, db.recordingDao(), db.channelDao(), client, db.sourceDao(),
                StreamUrlResolver(StalkerAuthManager(stalker), stalker), OpenStreamRegistry(), settings,
                ConnectivityObserver(app), RecordingActivityTracker(), server)
            val now = System.currentTimeMillis() - if (interrupted) 60000L else 0L
            val target = server.store(ServerDownloadTarget(profile.id, emptyList(), "recording.ts", ""))
            val staged = engine.stage(requireNotNull(server.target(target))).file
            if (interrupted) staged.writeBytes(clear)
            val id = db.recordingDao().upsert(RecordingEntity(profileId = pid, sourceId = 1, channelId = 1,
                channelName = "Test", title = "Test", streamUrl = "https://example.test/test.$ext",
                programmeStartMs = now, programmeStopMs = now + 15000, startMs = now, stopMs = now + 15000,
                status = if (interrupted) RecordingStatus.RECORDING else RecordingStatus.SCHEDULED,
                filePath = target))
            withTimeout(30000) { engine.drainQueue {} }
            val row = requireNotNull(db.recordingDao().getById(id))
            if (interrupted) {
                // Finished like a dropped connection: a playable capture is kept and sent to its server.
                assertEquals(row.failure.name, RecordingStatus.COMPLETED, row.status)
                assertEquals(clear.size.toLong(), row.bytes)
            } else if (full) {
                assertEquals(RecordingStatus.FAILED, row.status)
                assertEquals(tv.own.owntv.core.model.RecordingFailure.NO_SPACE, row.failure)
                assertEquals(target, row.filePath)
            } else {
                assertEquals(row.failure.name, RecordingStatus.COMPLETED, row.status)
                assertEquals(upload.size.toLong(), row.bytes)
                assertEquals(if (ext == "mpd") "recording.mp4" else "recording.ts",
                    profiles.exportFileName(requireNotNull(row.filePath)))
            }
            staged.delete()
        } finally { db.close() }
    }
}
