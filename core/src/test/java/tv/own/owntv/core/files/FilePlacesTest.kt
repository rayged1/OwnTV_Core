package tv.own.owntv.core.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.jellyfin.JellyfinItem
import tv.own.owntv.core.jellyfin.JellyfinUserData

class FilePlacesTest {
    private val device = FilePlace(FilePlaceKind.DEVICE, "/storage/emulated/0/Movies", "Movies")
    private val jellyfin = FilePlace(FilePlaceKind.JELLYFIN, "abc123", "Films", "http://192.168.1.2:8096", "user-1")
    private val webdav = FilePlace(FilePlaceKind.WEBDAV, "Media/Films", "Films", "server-1")

    @Test
    fun `places survive a round trip in order`() {
        val places = FilePlaces().plus(device).plus(jellyfin).plus(webdav)
        assertEquals(places, FilePlaces.fromJson(places.toJson().toString()))
        assertEquals(listOf(jellyfin), places.of(FilePlaceKind.JELLYFIN))
    }

    @Test
    fun `the same folder is added once, whatever it is called`() {
        val places = FilePlaces().plus(webdav).plus(webdav.copy(name = "Renamed"))
        assertEquals(listOf(webdav), places.places)
        assertEquals(emptyList<FilePlace>(), places.minus(webdav.copy(name = "Other")).places)
    }

    @Test
    fun `an entry this build cannot use is left out on import`() {
        val raw = """{"places":[
            {"k":"cloud","l":"x","n":"Unknown kind"},
            {"k":"device","l":"","n":"No folder"},
            {"k":"jellyfin","l":"abc","n":"No server"},
            {"k":"webdav","l":"Media/../etc","n":"Escapes","s":"server-1"},
            {"k":"webdav","l":"","n":"","s":"server-1"}
        ]}"""
        val places = FilePlaces.fromJson(raw).places
        assertEquals(listOf(FilePlace(FilePlaceKind.WEBDAV, "", "", "server-1")), places)
        assertEquals(emptyList<String>(), places.single().segments)
        assertEquals(FilePlaces(), FilePlaces.fromJson("not json"))
        assertEquals(FilePlaces(), FilePlaces.fromJson(null))
    }

    @Test
    fun `a copied file is named after the server's file, else given a likely extension`() {
        assertEquals("Holiday 2024.mkv", FilesDownload.fileNameOf("attachment; filename=\"Holiday 2024.mkv\"", "Holiday", audio = false))
        assertEquals("Lied é.flac", FilesDownload.fileNameOf("attachment; filename*=UTF-8''Lied%20%C3%A9.flac", "Lied", audio = true))
        assertEquals("Holiday.mp4", FilesDownload.fileNameOf(null, "Holiday", audio = false))
        assertEquals("Song.mp3", FilesDownload.fileNameOf(null, "Song", audio = true))
        assertEquals("Clip.webm", FilesDownload.fileNameOf("inline", "Clip.webm", audio = false))
    }

    @Test
    fun `webdav segments skip empty parts`() {
        assertEquals(listOf("Media", "Films"), webdav.segments)
    }

    @Test
    fun `jellyfin items map to folders and media, with numbers kept in order`() {
        fun item(id: String, type: String, folder: Boolean = false, media: String? = null, index: Int? = null) = JellyfinItem(
            id = id, name = "Name $id", type = type, collectionType = null, overview = null, year = null, rating = null,
            durationSecs = 90, addedAt = 5L, airDateMs = null, index = index, parentIndex = null, seriesId = null,
            primaryTag = "tag", backdropTag = null, tmdbId = null, isFolder = folder, mediaType = media,
            userData = JellyfinUserData(30_000, played = false, lastPlayedAt = 1L),
        )
        val image = { id: String, tag: String? -> tag?.let { "art/$id" } }
        val season = RemoteFiles.jellyfinEntry(item("s1", "Season", folder = true, index = 1), image)!!
        assertEquals(LocalFileKind.FOLDER, season.kind)
        assertEquals("Name s1", season.name)
        val episode = RemoteFiles.jellyfinEntry(item("e3", "Episode", media = "Video", index = 3), image)!!
        assertEquals("03. Name e3", episode.name)
        assertEquals(LocalFileKind.VIDEO, episode.kind)
        assertEquals("art/e3", episode.artworkUrl)
        assertEquals(90_000L, episode.durationMs)
        assertEquals(30_000L, episode.resumeMs)
        assertEquals("e3", RemoteFiles.jellyfinId(episode))
        assertTrue(episode.remote && episode.isJellyfin)
        assertEquals("03. Name e3", episode.title)
        assertEquals(LocalFileKind.AUDIO, RemoteFiles.jellyfinEntry(item("t", "Audio", media = "Audio"), image)!!.kind)
        assertNull(RemoteFiles.jellyfinEntry(item("b", "Book", media = "Book"), image))
    }
}
