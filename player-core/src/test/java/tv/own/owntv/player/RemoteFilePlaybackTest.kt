package tv.own.owntv.player

import android.content.Context
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.download.DownloadServer
import tv.own.owntv.core.download.DownloadServerProfile
import tv.own.owntv.core.download.DownloadServerProfileStore
import tv.own.owntv.core.download.RemoteFileRelay

/** Exercise the saved file identities used by both engines and the Android server preference store. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36])
class RemoteFilePlaybackTest {
    private val app: Context = RuntimeEnvironment.getApplication()
    private val requests = java.util.concurrent.CopyOnWriteArrayList<Request>()
    private var rejectMove = false
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests.add(request)
        val code = when {
            request.method == "PROPFIND" -> 207
            request.method == "MOVE" && rejectMove -> 412
            else -> 201
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("test")
            .body("""<multistatus xmlns="DAV:"><response><href>/dav/movie.mp4</href>
                <propstat><prop><getcontentlength>22</getcontentlength></prop></propstat>
                </response></multistatus>""".toResponseBody()).build()
    }.build()

    @Test fun oldWebDavFolderSurvivesAddingReadOnlyShare() = runBlocking {
        val prefs = app.getSharedPreferences("download_server", Context.MODE_PRIVATE)
        prefs.edit().putString("root", "https://example.test/dav").putString("username", "reader")
            .putString("folder", """["Saved"]""").commit()
        val store = DownloadServerProfileStore(app)
        val previous = store.profiles.value.single()
        assertFalse(previous.readOnly)
        val remote = store.save(DownloadServerProfile("", "Videos", "smb3://nas/share", "reader", true), null)
        val reopened = DownloadServerProfileStore(app)
        assertEquals(previous, reopened.byId(previous.id))
        assertEquals(previous.id, reopened.selected.value)
        assertEquals(listOf("Saved"), reopened.lastFolder(previous.id))
        assertEquals(remote, reopened.byId(remote.id))
        val ref = DownloadServer(client, store).fileUrl(remote, listOf("private"), "movie.mp4")
        assertTrue(RemoteFileRelay.isRemote(ref))
        assertFalse(ref.contains("private"))
        assertEquals(ref, DownloadServer(client, reopened).fileUrl(remote, listOf("private"), "movie.mp4"))
    }

    @Test fun listedShareFileIsSavedOnlyOnceUsed() = runBlocking {
        val prefs = app.getSharedPreferences("download_server", Context.MODE_PRIVATE)
        val store = DownloadServerProfileStore(app)
        val share = store.save(DownloadServerProfile("", "Videos", "smb://nas/share", "reader", true), null)
        val server = DownloadServer(client, store)
        val listed = (1..50).map { server.fileUrl(share, listOf("films"), "film$it.mkv") }
        assertTrue(listed.none(prefs::contains))
        assertEquals("film7.mkv", store.exportFileName(listed[6]))
        assertTrue(prefs.contains(listed[6]))
        assertEquals(1, listed.count(prefs::contains))
        // Once saved, a fresh store (a later app start) still finds it; an unused one is gone.
        assertEquals("film7.mkv", DownloadServerProfileStore(app).exportFileName(listed[6]))
        assertEquals(null, DownloadServerProfileStore(app).exportFileName(listed[7]))
    }

    @Test fun onlyWritableProfilesProbeAndCleanup() = runBlocking {
        val server = DownloadServer(client, DownloadServerProfileStore(app))
        val profile = DownloadServerProfile("one", "Home", "https://example.test/dav", "")
        server.test(profile.copy(readOnly = true), null)
        assertEquals(listOf("PROPFIND"), requests.map { it.method })
        assertEquals("movie.mp4", server.entries(profile, emptyList()).single().name)
        requests.clear()
        server.test(profile, null)
        assertEquals(listOf("PROPFIND", "PUT", "MOVE", "DELETE"), requests.map { it.method })
        assertEquals("*", requests[1].header("If-None-Match"))
        assertEquals("F", requests[2].header("Overwrite"))
        assertEquals(requests[2].header("Destination"), requests.last().url.toString())
        requests.clear()
        rejectMove = true
        val error = runCatching { server.test(profile, null) }.exceptionOrNull()
        assertEquals(412, (error as DownloadServer.Failure).status)
        assertEquals("DELETE", requests.last().method)
        assertEquals(requests[1].url, requests.last().url)
    }
}
