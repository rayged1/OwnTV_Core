package tv.own.owntv.core.recording

import android.content.Context
import android.content.ContextWrapper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.recording.RecordingJoin.Outcome
import tv.own.owntv.core.storage.MediaTarget
import java.io.File
import java.nio.file.Files

/** Halves become whole files, and are never lost on the way. The muxer here writes one half behind the other. */
class RecordingJoinTest {

    private val dir: File = Files.createTempDirectory("join").toFile()
    private val cache = File(dir, "cache").apply { mkdirs() }
    private val target = MediaTarget.Path(File(dir, "News.ts"))
    private val context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getCacheDir() = cache
        override fun getNoBackupFilesDir() = cache
    }
    private var tracks = listOf("video/avc", "audio/mp4a-latm")
    private var free = Long.MAX_VALUE / 4
    private var broken: String? = null

    private val join = RecordingJoin(
        context,
        mux = { inputs, output, goOn ->
            output.writeText(inputs.joinToString("+") { it.readText() })
            goOn() && inputs.none { it.readText() == broken }
        },
        tracksOf = { tracks },
        freeSpace = { free },
    )

    @After
    fun cleanUp() { dir.deleteRecursively() }

    private fun halves(id: Long, vararg texts: String) = texts.forEachIndexed { i, text -> join.temp(id, target, i).writeText(text) }
    private fun files() = dir.listFiles().orEmpty().filter { it.isFile }.map { it.name }.sorted()
    private fun text(name: String) = File(dir, name).readText()

    @Test
    fun `every pair becomes a file of its own`() {
        halves(7, "v1", "a1", "v2", "a2")
        val result = join.join(7, target)
        assertEquals(Outcome.DONE, result.outcome)
        assertEquals("News.mp4", result.first?.displayName)
        assertEquals(listOf("News (2).mp4", "News.mp4"), files())
        assertEquals("v1+a1", text("News.mp4"))
        assertEquals("v2+a2", text("News (2).mp4"))
    }

    @Test
    fun `without room the halves stay, and are joined when there is room again`() {
        halves(7, "v1", "a1")
        free = RecordingRules.RESERVE_BYTES
        assertEquals(Outcome.NO_SPACE, join.join(7, target).outcome)
        assertEquals(listOf("owntv-dash-7-0.part", "owntv-dash-7-1.part"), files())
        free = Long.MAX_VALUE / 4
        assertEquals(1, join.join(7, target).made)
        assertEquals(listOf("News.mp4"), files())
    }

    @Test
    fun `a failed join keeps the halves and leaves no broken file`() {
        halves(7, "v1", "a1", "v2", "a2")
        broken = "v1"
        val result = join.join(7, target)
        assertEquals(Outcome.FAILED, result.outcome)
        assertEquals("v2+a2", text("News.mp4"))
        assertEquals(listOf("News.mp4", "owntv-dash-7-0.part", "owntv-dash-7-1.part"), files())
        // Joined after all, it stands beside what is there and does not replace it.
        broken = null
        join.join(7, target)
        assertEquals("v2+a2", text("News.mp4"))
        assertEquals("v1+a1", text("News (2).mp4"))
    }

    @Test
    fun `a file that lost its sound or its picture is no recording`() {
        halves(7, "v1", "a1")
        listOf(listOf("video/avc"), listOf("audio/mp4a-latm"), emptyList()).forEach {
            tracks = it
            assertEquals(Outcome.FAILED, join.join(7, target).outcome)
            assertEquals(listOf("owntv-dash-7-0.part", "owntv-dash-7-1.part"), files())
        }
    }

    @Test
    fun `a join that is told to stop leaves everything as it was`() {
        halves(7, "v1", "a1")
        assertEquals(Outcome.STOPPED, join.join(7, target) { false }.outcome)
        assertEquals(listOf("owntv-dash-7-0.part", "owntv-dash-7-1.part"), files())
    }

    @Test
    fun `half a pair is not joined`() {
        halves(7, "v1")
        assertTrue(join.hasFiles(7, target))
        val result = join.join(7, target)
        assertEquals(null, result.first)
        assertEquals(listOf("owntv-dash-7-0.part"), files())
    }

    @Test
    fun `only the files of the one recording are deleted`() {
        halves(7, "v1", "a1")
        halves(70, "v1", "a1")
        File(dir, "owntv-dash-7.mp4").writeText("cut off")
        File(cache, "owntv-dash-7-0.part").writeText("v")
        assertEquals(setOf(7L, 70L), join.idsIn(dir))
        join.delete(7, target)
        assertEquals(listOf("owntv-dash-70-0.part", "owntv-dash-70-1.part"), files())
        assertFalse(File(cache, "owntv-dash-7-0.part").exists())
    }
}
