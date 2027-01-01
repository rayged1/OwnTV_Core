package tv.own.owntv.core.subtitles

import java.io.File
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.OwnTVDatabase
import tv.own.owntv.core.database.entity.DownloadEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.entity.SubtitleCacheEntity
import tv.own.owntv.core.database.entity.SubtitleLinkEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.metadata.OwnTVClientId
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.settings.SettingsRepository

/** Which kept subtitles the clean-up after a sync takes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UnusedSubtitlesTest {

    private lateinit var db: OwnTVDatabase
    private lateinit var folder: File
    private lateinit var subtitles: SubtitleRepository

    private val old = System.currentTimeMillis() - 181L * 24 * 60 * 60 * 1000
    private val recent = System.currentTimeMillis() - 179L * 24 * 60 * 60 * 1000

    @Before
    fun open() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        db = jvmTestDatabase()
        folder = File(context.filesDir, "subtitles").apply { mkdirs() }
        val settings = SettingsRepository(context, LocaleStore(context.getSharedPreferences("locale", 0), null))
        val client = OpenSubtitlesClient(OkHttpClient(), OwnTVClientId(context), settings)
        subtitles = SubtitleRepository(
            context, client, OpenSubtitlesAccountManager(client, OpenSubtitlesAuthStore(context)), OkHttpClient(), db.subtitleDao(),
        )
        db.profileDao().insert(ProfileEntity(id = 1, name = "Me", avatarColor = 0))
        Unit
    }

    @After
    fun close() {
        db.close()
        folder.deleteRecursively()
    }

    private suspend fun keep(id: Long, usedAt: Long, key: String, title: String, type: String = "MOVIE"): File {
        val file = File(folder, "$id.srt").apply { writeText("x") }
        db.subtitleDao().insertCache(SubtitleCacheEntity(id = id, source = "OPENSUB", openSubFileId = id, fileName = file.name, cachedPath = file.absolutePath, lastUsedAt = usedAt))
        db.subtitleDao().insertLink(SubtitleLinkEntity(1, key, id, type, title, usedAt))
        return file
    }

    private suspend fun left() = db.subtitleDao().allCacheOnce().map { it.id }.sorted()

    @Test
    fun `only those unused for half a year go, with their files`() = runBlocking {
        val gone = keep(1, old, "movie:1:a", "A")
        val stays = keep(2, recent, "movie:1:b", "B")
        val stray = File(folder, "stray.srt").apply { writeText("x"); setLastModified(old) }
        val fresh = File(folder, "being-written.srt").apply { writeText("x") }
        assertEquals(1, subtitles.deleteUnused())
        assertEquals(listOf(2L), left())
        assertEquals("the title no longer lists it", 0, db.subtitleDao().linksForContent(1, "movie:1:a").size)
        assertFalse(gone.exists())
        assertFalse(stray.exists())
        assertTrue(stays.exists() && fresh.exists())
    }

    @Test
    fun `those of a downloaded film or episode stay, even without its playlist`() = runBlocking {
        db.sourceDao().insert(SourceEntity(id = 1, name = "P", type = SourceType.M3U, url = "u"))
        db.movieDao().insertAll(listOf(MovieEntity(id = 5, sourceId = 1, name = "Renamed since", remoteId = "a", streamUrl = "u")))
        fun download(id: Long, type: MediaType, title: String, path: String? = null) =
            DownloadEntity(id = id, profileId = 1, mediaType = type, itemId = id, title = title, filePath = path, streamUrl = "u")
        db.downloadDao().upsert(download(5, MediaType.MOVIE, "Old name"))
        db.downloadDao().upsert(download(6, MediaType.MOVIE, "Orphan"))
        db.downloadDao().upsert(download(7, MediaType.EPISODE, "Pilot", "content://x/document/primary%3AOwnTV%2FSeries%2FThe%20Show%2FSeason%201%2FPilot.mkv"))
        keep(1, old, "movie:1:a", "Renamed since")
        keep(2, old, "movie:9:z", "Orphan")
        keep(3, old, "episode:9:s:S1E1", "The Show", "SERIES")
        keep(4, old, "movie:1:c", "Not downloaded")
        subtitles.deleteUnused()
        assertEquals(listOf(1L, 2L, 3L), left())
    }

    @Test
    fun `being offered with its film again counts as a use`() = runBlocking {
        keep(1, old, "movie:1:a", "A")
        assertEquals(1, subtitles.restoreForContent(1, "movie:1:a").size)
        assertEquals(0, subtitles.deleteUnused())
        assertEquals(listOf(1L), left())
    }
}
