package tv.own.owntv.core.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The download folder falls back only while the chosen one is really not there. */
class StorageFallbackTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `a chosen folder that exists is used`() {
        assertTrue(StorageAccess.isUsableDir(temp.newFolder("usb")))
    }

    @Test
    fun `a chosen folder that is missing but can be made is used`() {
        assertTrue(StorageAccess.isUsableDir(File(temp.root, "OwnTV/Downloads")))
    }

    @Test
    fun `a folder whose volume is gone is not used`() {
        // A removed stick: the path's parent is not a directory any more, so nothing can be made there.
        val notADirectory = temp.newFile("unmounted")
        assertFalse(StorageAccess.isUsableDir(File(notADirectory, "OwnTV")))
    }

    @Test
    fun `a folder is accepted only when a file can really be written, and no trace is left`() {
        val folder = temp.newFolder("drive")
        assertTrue(MediaRoot.Path(folder).acceptsFiles())
        assertTrue(folder.list().orEmpty().isEmpty())

        val notADirectory = temp.newFile("not-a-folder")
        assertFalse(MediaRoot.Path(notADirectory).acceptsFiles())
        assertFalse(MediaRoot.Path(File(notADirectory, "OwnTV")).acceptsFiles())
    }

    private val internal = StorageAccess.StorageRoot(
        StorageAccess.RootKind.INTERNAL, File("/storage/emulated/0/Android/data/app/files/OwnTV"),
    )
    private val usb = StorageAccess.StorageRoot(
        StorageAccess.RootKind.REMOVABLE, File("/storage/1234-ABCD/Android/data/app/files/OwnTV"), "1234-ABCD",
    )

    @Test
    fun `any folder on a removable drive becomes the app's folder on that drive`() {
        val roots = listOf(internal, usb)
        assertEquals(usb.file, StorageAccess.appFolderOn(File("/storage/1234-ABCD"), roots))
        assertEquals(usb.file, StorageAccess.appFolderOn(File("/storage/1234-ABCD/Films/New"), roots))
    }

    @Test
    fun `a folder already inside the app's own is kept as picked`() {
        val inside = File("/storage/1234-ABCD/Android/data/app/files/Mine")
        assertEquals(inside, StorageAccess.appFolderOn(inside, listOf(internal, usb)))
    }

    @Test
    fun `internal storage and an unknown drive are left as picked`() {
        val roots = listOf(internal, usb)
        assertNull(StorageAccess.appFolderOn(File("/storage/emulated/0/Movies"), roots))
        // The name only begins like the known drive's.
        assertNull(StorageAccess.appFolderOn(File("/storage/1234-ABCDE/Films"), roots))
    }
}
