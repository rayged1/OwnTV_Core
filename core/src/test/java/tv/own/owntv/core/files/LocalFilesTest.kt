package tv.own.owntv.core.files

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class LocalFilesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun `list filters hidden and unrelated files and matches sidecars by basename`() = runBlocking {
        folder.newFolder("Shows")
        folder.newFolder(".private")
        listOf("Film.MKV", "film.SRT", "Film.ass", "Film Two.vtt", "Song.FLAC", "notes.txt", ".hidden.mp4")
            .forEach { folder.newFile(it) }
        val listing = LocalFiles.list(folder.root)
        val visible = listing.visible(FileSort.NAME, descending = false)
        assertEquals(listOf("Shows", "Film.MKV", "Song.FLAC"), visible.map { it.name })
        assertEquals(listOf("Film.ass", "film.SRT"), listing.subtitlesFor(visible[1]).map { it.name })
        assertEquals(emptyList<LocalFile>(), listing.subtitlesFor(visible[2]))
    }

    @Test
    fun `every sort keeps folders first and reverses the requested order`() {
        val dir = LocalFile("/folder", "folder", LocalFileKind.FOLDER)
        val first = LocalFile("/a", "Alpha.mkv", LocalFileKind.VIDEO, 20, 200)
        val second = LocalFile("/b", "Beta.flac", LocalFileKind.AUDIO, 10, 100)
        val listing = FileListing(listOf(first, dir, second))
        for (sort in FileSort.entries) {
            val files = if (sort == FileSort.NAME) listOf(first, second) else listOf(second, first)
            assertEquals(listOf(dir) + files, listing.visible(sort, descending = false))
            assertEquals(listOf(dir) + files.reversed(), listing.visible(sort, descending = true))
        }
    }

    @Test
    fun `missing folder is distinguishable from an empty folder`() {
        assertEquals(emptyList<LocalFile>(), runBlocking { LocalFiles.list(folder.root) }.visible(FileSort.NAME, false))
        assertThrows(IOException::class.java) {
            runBlocking { LocalFiles.list(folder.root.resolve("missing")) }
        }
    }
}
