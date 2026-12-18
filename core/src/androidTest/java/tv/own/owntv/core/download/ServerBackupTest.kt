package tv.own.owntv.core.download

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import tv.own.owntv.core.backup.BackupContainer
import tv.own.owntv.core.backup.BackupCrypto
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ServerBackupTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private fun store() = DownloadServerProfileStore(object : ContextWrapper(app) {
        val tag = UUID.randomUUID().toString()
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences(tag + name, mode)
    })

    @Test fun encryptedBackupRestoresAllAccountsAndFolder() = runBlocking {
        val source = store()
        val dav = source.save(DownloadServerProfile("", "DAV", "https://nas/dav", "reader", true), "first-secret")
        val smb = source.save(DownloadServerProfile("", "Media", "smb3://nas/media", "writer"), "second-secret")
        source.rememberFolder(dav.id, listOf("Videos"))
        source.setDestination(smb, listOf("Shows"))
        val pass = UUID.randomUUID().toString()
        val crypto = BackupCrypto.cryptoBlock(BackupCrypto.newSalt())
        val key = requireNotNull(BackupCrypto.deriveKey(pass, crypto))
        val data = requireNotNull(source.export { BackupCrypto.encrypt(key, it) })
        assertFalse(data.toString().contains("second-secret"))
        assertFalse(requireNotNull(source.export(null)).toString().contains("password"))
        val file = File.createTempFile("servers", ".own", app.cacheDir)
        try {
            file.writeBytes(BackupContainer.pack(BackupContainer.Payload(data.toString(), null), pass))
            assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains("writer"))
            assertTrue(runCatching { BackupContainer.open(file, "wrong") }.isFailure)
            val restored = store()
            restored.restore(JSONObject(BackupContainer.open(file, pass).json)) { BackupCrypto.decrypt(key, it as JSONObject) }
            assertEquals(dav, restored.byId(dav.id))
            assertEquals(smb, restored.byId(smb.id))
            assertEquals("first-secret", restored.password(dav))
            assertEquals("second-secret", restored.password(smb))
            assertEquals(listOf("Videos"), restored.lastFolder(dav.id))
            assertEquals(listOf("Shows"), restored.destination()?.folders)
            assertEquals(smb.id, restored.destination()?.serverId)
        } finally { file.delete() }
        Unit
    }

    @Test fun explicitDeviceChoiceOverridesPreviousServerOnRestore() = runBlocking {
        val store = store()
        val server = store.save(DownloadServerProfile("", "Media", "smb://nas/share", "writer"), null)
        store.setDestination(null, emptyList())
        val device = requireNotNull(store.export(null))
        store.setDestination(server, listOf("old"))
        store.restore(device) { null }
        assertNull(store.destination())
    }

    @Test fun destinationFollowsServerEdits() = runBlocking {
        val store = store()
        val server = store.save(DownloadServerProfile("", "Media", "smb://nas/share", "writer"), "secret")
        store.setDestination(server, listOf("Shows"))
        // Another account on the same address keeps the folder, and still matches.
        val other = store.save(server.copy(username = "other"), null)
        assertEquals(listOf("Shows"), store.destination()?.folders)
        assertTrue(store.matches(requireNotNull(store.destination())))
        // Read only: it stops being where new files go.
        store.save(other.copy(readOnly = true), null)
        assertNull(store.destination())
        // So does a server moved to another address, and one removed.
        val writable = store.save(other.copy(readOnly = false), null)
        store.setDestination(writable, emptyList())
        store.save(writable.copy(root = "smb://nas2/share"), null)
        assertNull(store.destination())
        val moved = requireNotNull(store.byId(writable.id))
        store.setDestination(moved, emptyList())
        store.remove(moved.id)
        assertNull(store.destination())
    }
}
