package tv.own.owntv.core.recording

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import tv.own.owntv.core.storage.MediaTarget
import java.io.File

/**
 * Picture and sound that arrived separately, from the temp files they are recorded into to the one file
 * that plays. DASH and fragmented MP4 HLS both use it; neither shows here.
 *
 * **The temp files.** `owntv-dash-<recording id>-<n>.part`: 0 and 1 are the first picture and its sound, 2
 * and 3 the second, and so on ([HlsPair] writes them). They lie beside the recording, or in the app's cache
 * when it is a document of a picked folder, which has no such place. The name is all that is needed to find
 * and join them again, so they outlive a crash, a full drive and a failed join.
 *
 * **The join.** Each pair becomes one file. It needs the pair's size once more in free space, is written
 * under a temp name of its own and only then given the recording's: what carries that name is always whole.
 * A pair's temp files are deleted after that and never before.
 */
internal class RecordingJoin(
    private val context: Context,
    private val mux: (inputs: List<File>, output: File, goOn: () -> Boolean) -> Boolean = DashRemux::mux,
    private val tracksOf: (File) -> List<String> = ::mimeTypes,
    private val freeSpace: (File) -> Long = { it.usableSpace },
) {
    enum class Outcome { DONE, NO_SPACE, FAILED, STOPPED }

    /**
     * [first] is the recording's first file if there is one now, and [made] how many files came out this time;
     * [firstMade] when the first is one of them.
     */
    class Result(val outcome: Outcome, val first: MediaTarget?, val made: Int, val firstMade: Boolean = false)

    private fun folderFor(target: MediaTarget): File = (target as? MediaTarget.Path)?.file?.parentFile ?: context.cacheDir

    fun temp(id: Long, target: MediaTarget, index: Int) = File(folderFor(target), "$PREFIX$id-$index$TEMP_SUFFIX")

    /** The recordings that left something in [folder], oldest first: the folder itself lists them in any order. */
    fun idsIn(folder: File): Set<Long> =
        folder.listFiles().orEmpty().mapNotNull { NAME.matchEntire(it.name)?.groupValues?.get(1)?.toLongOrNull() }.toSortedSet()

    private fun filesIn(folder: File, id: Long): List<File> =
        folder.listFiles().orEmpty().filter { NAME.matchEntire(it.name)?.groupValues?.get(1) == id.toString() }

    /** Whether [folder] is where the temp files of the recording at [target] lie. */
    fun liesIn(folder: File, target: MediaTarget): Boolean =
        runCatching { folder.canonicalFile == folderFor(target).canonicalFile }.getOrDefault(true)

    /** When any of [id]'s files in [folder] was last written, 0 when the drive does not say. */
    fun lastTouched(folder: File, id: Long): Long = filesIn(folder, id).maxOfOrNull { it.lastModified() } ?: 0L

    /** Everything [id] left in [folder], a join that was cut off included. */
    fun deleteIn(folder: File, id: Long) = filesIn(folder, id).forEach { it.delete() }

    fun delete(id: Long, target: MediaTarget?) =
        listOfNotNull(target?.let(::folderFor), context.cacheDir, context.noBackupFilesDir).distinct().forEach { deleteIn(it, id) }

    /** What [id] recorded and nobody joined: every pair that has both its halves, oldest first. */
    fun pairs(id: Long, target: MediaTarget): List<List<File>> {
        val parts = filesIn(folderFor(target), id).filter { it.name.endsWith(TEMP_SUFFIX) && it.length() > 0 }
            .associateBy { it.name.removeSuffix(TEMP_SUFFIX).substringAfterLast('-').toInt() }
        return parts.keys.map { it / 2 }.distinct().sorted().mapNotNull { pair ->
            listOf(parts[pair * 2] ?: return@mapNotNull null, parts[pair * 2 + 1] ?: return@mapNotNull null)
        }
    }

    fun hasFiles(id: Long, target: MediaTarget): Boolean = filesIn(folderFor(target), id).any { it.name.endsWith(TEMP_SUFFIX) }

    /**
     * Joins every pair of [id]. The first becomes [target], the others further files beside it; when the
     * recording already has a first file, all of them do. [goOn] is asked all the time, so a long join can be
     * given up; it is then simply done again later.
     */
    fun join(id: Long, target: MediaTarget, goOn: () -> Boolean = { true }): Result {
        var first = existing(target)
        var made = 0
        var firstMade = false
        var outcome = Outcome.DONE
        for (temps in pairs(id, target)) {
            val into = if (first == null) RecordingParts(context, target).thereAgain()
                else RecordingParts(context, target).let { it.create(it.others().size + 2, "mp4") } ?: return Result(Outcome.FAILED, first, made, firstMade)
            val (result, file) = join(id, temps, into, goOn)
            if (file != null) {
                temps.forEach { it.delete() }
                made++
                if (first == null) {
                    first = file
                    firstMade = true
                }
                continue
            }
            if (first != null) into.delete() // a document is there from the moment it is named
            if (result == Outcome.STOPPED) return Result(result, first, made, firstMade)
            if (outcome != Outcome.NO_SPACE) outcome = result
        }
        return Result(outcome, first, made, firstMade)
    }

    /** The recording's own file, when something is in it already. */
    private fun existing(target: MediaTarget): MediaTarget? {
        if (target.length() > 0) return target
        val joined = (target as? MediaTarget.Path)?.let { File(it.file.parentFile, RecordingRules.muxedNameOf(it.file.name)) }
        return joined?.takeIf { it.length() > 0 }?.let(MediaTarget::Path)
    }

    private fun join(id: Long, temps: List<File>, into: MediaTarget, goOn: () -> Boolean): Pair<Outcome, MediaTarget?> {
        val folder = folderFor(into)
        val size = temps.sumOf { it.length() }
        // A document is written from a copy in the cache. Two volumes with exactly the same room are one.
        val here = freeSpace(folder)
        val there = if (into is MediaTarget.Path) null else into.usableSpace()
        val enough = RecordingRules.hasSpace(here - if (there == here) 2 * size else size) &&
            (there == null || RecordingRules.hasSpace(there - size))
        if (!enough) {
            android.util.Log.w(TAG, "no room to join picture and sound id=$id needed=$size free=${there ?: here}")
            return Outcome.NO_SPACE to null
        }
        val scratch = File(folder, "$PREFIX$id$MUXED_SUFFIX")
        try {
            if (!mux(temps, scratch, goOn)) {
                if (!goOn()) return Outcome.STOPPED to null
                android.util.Log.w(TAG, "join produced nothing id=$id")
                return Outcome.FAILED to null
            }
            // The muxer leaves out a track it cannot read. The halves are then all there is of the other one.
            val tracks = tracksOf(scratch)
            if (tracks.none { it.startsWith("video/") } || tracks.none { it.startsWith("audio/") }) {
                android.util.Log.w(TAG, "join left something out id=$id kept=$tracks")
                return Outcome.FAILED to null
            }
            val bytes = scratch.length()
            val file = if (into is MediaTarget.Path) {
                val named = File(folder, RecordingRules.muxedNameOf(into.file.name))
                if (!scratch.renameTo(named)) return Outcome.FAILED to null
                if (into.file != named) into.delete()
                MediaTarget.Path(named)
            } else {
                try {
                    scratch.inputStream().use { input -> into.openOutput(append = false).use { input.copyTo(it, COPY_BYTES) } }
                } catch (e: Exception) {
                    into.truncate() // half a file would be shown as a finished one
                    throw e
                }
                into
            }
            android.util.Log.i(TAG, "picture and sound joined id=$id bytes=$bytes")
            return Outcome.DONE to file
        } catch (e: Exception) {
            android.util.Log.w(TAG, "join could not be stored id=$id: ${e.message}")
            return Outcome.FAILED to null
        } finally {
            scratch.delete()
        }
    }

    private companion object {
        const val TAG = "RecordingJoin"
        const val PREFIX = "owntv-dash-"
        const val TEMP_SUFFIX = ".part"
        const val MUXED_SUFFIX = ".mp4"
        const val COPY_BYTES = 128 * 1024
        val NAME = Regex("""owntv-dash-(\d+)(?:-\d+\.part|\.mp4)""")

        fun mimeTypes(file: File): List<String> {
            val extractor = MediaExtractor()
            return try {
                extractor.setDataSource(file.absolutePath)
                (0 until extractor.trackCount).map { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty() }
            } catch (_: Exception) {
                emptyList()
            } finally {
                extractor.release()
            }
        }
    }
}
