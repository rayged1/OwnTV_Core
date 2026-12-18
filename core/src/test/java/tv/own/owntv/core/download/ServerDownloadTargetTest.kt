package tv.own.owntv.core.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerDownloadTargetTest {
    @Test fun moviesEpisodesAndRecordingsShareOneBaseAndKeepSeparateTransfers() {
        val root = ServerDownloadTarget("id", listOf("Saved"), "recording.ts", "", endpoint = "profile")
        val movie = root.forDownload("Movies", "movie.mp4")
        val episode = root.forDownload("Series/Show/Season 1", "episode.mp4")
        assertEquals(root.folders, movie.folders)
        assertEquals(root.folders + listOf("Show", "Season 1"), episode.folders)
        assertEquals(root.endpoint, episode.endpoint)
        assertEquals(root.serverId, movie.serverId)
        assertEquals(3, setOf(root.id, movie.id, episode.id).size)
    }

    @Test
    fun roundTripRetainsDestinationAndTransferIdentity() {
        val original = ServerDownloadTarget("server-id", listOf("Library", "Shows", "Show", "Season 1"), "S01E03 - Pilot.mp4", "Series/Show/Season 1")
        val stored = original.store()
        assertTrue(isServerDownload(stored))
        assertEquals(original, ServerDownloadTarget.read(stored))
        assertFalse(isServerDownload("/storage/Films/Film.mp4"))
    }

    @Test
    fun fileIdentitySurvivesOnlyCosmeticChanges() {
        val profile = DownloadServerProfile("one", "Home", "smb://nas/share", "reader")
        val key = profile.fileKey(listOf("library", "one.ts"))
        assertTrue(key.matches(Regex("remote-file:[0-9a-f-]{36}")))
        assertEquals(key, profile.copy(name = "Renamed").fileKey(listOf("library", "one.ts")))
        assertFalse(key == profile.copy(username = "other").fileKey(listOf("library", "one.ts")))
        assertFalse(key == profile.copy(root = "smb://nas/other").fileKey(listOf("library", "one.ts")))
        assertFalse(key == profile.fileKey(listOf("one.ts")))
    }

    @Test
    fun restoredLegacyJobAndBoundJobKeepTheirOriginalMeaning() {
        val old = ServerDownloadTarget("one", listOf("library"), "movie.mp4", "Movies")
        assertNull(ServerDownloadTarget.read(old.store())!!.endpoint)
        val current = old.copy(endpoint = "snapshot")
        assertEquals(current, ServerDownloadTarget.read(current.store()))
    }

    @Test
    fun serverErrorsNameTheirCause() {
        assertEquals(tv.own.owntv.core.R.string.download_server_auth_failed,
            DownloadDestination.messageOf(DownloadServer.Failure(tv.own.owntv.core.model.DownloadReason.HTTP_ERROR, 401)))
        assertEquals(tv.own.owntv.core.R.string.download_server_no_permission,
            DownloadDestination.messageOf(DownloadServer.Failure(tv.own.owntv.core.model.DownloadReason.FOLDER_UNAVAILABLE, 403)))
        assertEquals(tv.own.owntv.core.R.string.download_server_full,
            DownloadDestination.messageOf(DownloadServer.Failure(tv.own.owntv.core.model.DownloadReason.NO_SPACE, 507)))
        assertEquals(tv.own.owntv.core.R.string.sync_error_unreachable,
            DownloadDestination.messageOf(DownloadServer.Failure(tv.own.owntv.core.model.DownloadReason.CONNECTION_LOST)))
    }

    @Test
    fun rejectsDestinationsThatEscapeTheConfiguredRoot() {
        val original = ServerDownloadTarget("server-id", listOf(".."), "Film.mp4", "Movies")
        assertNull(ServerDownloadTarget.read(original.store()))
        assertNull(ServerDownloadTarget.read(original.copy(folders = emptyList(), fileName = "sub/Film.mp4").store()))
    }
}
