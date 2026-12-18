package tv.own.owntv.core.files

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import java.io.File
import java.io.IOException
import java.text.Collator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class LocalFileKind { FOLDER, VIDEO, AUDIO, SUBTITLE, AUDIO_SIDECAR }

enum class FileSort { NAME, DATE, SIZE, TYPE }

enum class FileViewMode { LIST, GRID }

data class LocalFile(
    val location: String,
    val name: String,
    val kind: LocalFileKind,
    val sizeBytes: Long? = null,
    val modifiedAt: Long? = null,
    /** A server's picture for it (Jellyfin); device and WebDAV files have none. */
    val artworkUrl: String? = null,
    /** The length a server reports (Jellyfin); a device file's own is read from the file. */
    val durationMs: Long? = null,
    /** Where a server says the user stopped (Jellyfin). */
    val resumeMs: Long? = null,
) {
    val title: String get() = if (isJellyfin) name else name.substringBeforeLast('.')
    val extension: String get() = if (isJellyfin) "" else name.substringAfterLast('.', "").lowercase()

    /** On a server, not on this device: no thumbnails, tags or deleting here. */
    val remote: Boolean get() = isJellyfin || location.startsWith("remote-file:") || location.startsWith("http://") || location.startsWith("https://")

    val isJellyfin: Boolean get() = tv.own.owntv.core.jellyfin.jellyfinItemId(location) != null
}

class FileListing internal constructor(private val entries: List<LocalFile>) {
    fun visible(sort: FileSort, descending: Boolean): List<LocalFile> {
        val collator = Collator.getInstance().apply { strength = Collator.PRIMARY }
        val byName = Comparator<LocalFile> { a, b -> collator.compare(a.name, b.name) }
            .thenBy { it.name }.thenBy { it.location }
        val order = when (sort) {
            FileSort.NAME -> byName
            FileSort.DATE -> compareBy<LocalFile> { it.modifiedAt }.then(byName)
            FileSort.SIZE -> compareBy<LocalFile> { it.sizeBytes }.then(byName)
            FileSort.TYPE -> compareBy<LocalFile> { it.extension }.then(byName)
        }
        return entries.asSequence().filter { it.kind != LocalFileKind.SUBTITLE && it.kind != LocalFileKind.AUDIO_SIDECAR }
            .sortedWith(compareBy<LocalFile> { it.kind != LocalFileKind.FOLDER }
                .then(if (descending) order.reversed() else order))
            .toList()
    }

    fun itemCount(): Int = entries.count { it.kind != LocalFileKind.SUBTITLE && it.kind != LocalFileKind.AUDIO_SIDECAR }

    fun audioLyricsFor(media: LocalFile): LocalFile? =
        entries.firstOrNull { it.kind == LocalFileKind.AUDIO_SIDECAR && it.extension == "lrc" && it.title.equals(media.title, true) }

    fun audioCover(): LocalFile? =
        listOf("cover.jpg", "folder.jpg").firstNotNullOfOrNull { name ->
            entries.firstOrNull { it.kind == LocalFileKind.AUDIO_SIDECAR && it.name.equals(name, true) }
        }

    fun subtitlesFor(media: LocalFile): List<LocalFile> =
        if (media.kind != LocalFileKind.VIDEO) emptyList()
        else entries.filter { it.kind == LocalFileKind.SUBTITLE && it.title.equals(media.title, ignoreCase = true) }
            .sortedBy { it.name }
}

/** Lists either a filesystem folder or a document folder inside a previously granted tree. */
object LocalFiles {
    private val video = setOf("3gp", "avi", "flv", "m2ts", "m4v", "mkv", "mov", "mp4", "mpeg", "mpg", "mts", "ogv", "ts", "vob", "webm", "wmv")
    private val audio = setOf("aac", "ac3", "aiff", "alac", "amr", "ape", "dts", "eac3", "flac", "m4a", "mka", "mp2", "mp3", "oga", "ogg", "opus", "wav", "wma", "wv")
    private val subtitles = setOf("srt", "ass", "ssa", "sub", "vtt")

    suspend fun list(folder: File): FileListing = withContext(Dispatchers.IO) {
        val children = folder.listFiles() ?: throw IOException()
        FileListing(children.mapNotNull { child ->
            val directory = child.isDirectory
            if (!directory && !child.isFile) return@mapNotNull null
            classify(child.name, directory)?.let { kind ->
                LocalFile(child.absolutePath, child.name, kind, child.length().takeUnless { directory },
                    child.lastModified().takeIf { it > 0 })
            }
        })
    }

    suspend fun delete(resolver: ContentResolver, file: LocalFile): Boolean = withContext(Dispatchers.IO) {
        if (file.kind != LocalFileKind.AUDIO && file.kind != LocalFileKind.VIDEO) return@withContext false
        runCatching {
            if (file.location.startsWith('/')) {
                val path = File(file.location)
                path.isFile && path.length() == file.sizeBytes && path.delete()
            } else {
                DocumentsContract.deleteDocument(resolver, file.location.toUri())
            }
        }.getOrDefault(false)
    }

    fun rootDocument(tree: Uri): Uri =
        DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    suspend fun list(resolver: ContentResolver, folder: Uri): FileListing = withContext(Dispatchers.IO) {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, DocumentsContract.getDocumentId(folder))
        val entries = mutableListOf<LocalFile>()
        resolver.query(children, documentColumns, null, null, null)?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val dateColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            while (cursor.moveToNext()) {
                val id = cursor.getString(idColumn) ?: continue
                val name = cursor.getString(nameColumn) ?: continue
                val directory = cursor.getString(mimeColumn) == DocumentsContract.Document.MIME_TYPE_DIR
                val kind = classify(name, directory) ?: continue
                entries += LocalFile(
                    DocumentsContract.buildDocumentUriUsingTree(folder, id).toString(), name, kind,
                    if (directory || sizeColumn < 0 || cursor.isNull(sizeColumn)) null else cursor.getLong(sizeColumn),
                    if (dateColumn < 0 || cursor.isNull(dateColumn)) null else cursor.getLong(dateColumn),
                )
            }
        } ?: throw IOException()
        FileListing(entries)
    }

    internal fun classify(name: String, directory: Boolean): LocalFileKind? {
        if (name.startsWith('.') || name.isBlank()) return null
        if (directory) return LocalFileKind.FOLDER
        return when (name.substringAfterLast('.', "").lowercase()) {
            in video -> LocalFileKind.VIDEO
            in audio -> LocalFileKind.AUDIO
            in subtitles -> LocalFileKind.SUBTITLE
            "lrc" -> LocalFileKind.AUDIO_SIDECAR
            "jpg" -> if (name.equals("cover.jpg", true) || name.equals("folder.jpg", true)) LocalFileKind.AUDIO_SIDECAR else null
            else -> null
        }
    }

    private val documentColumns = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED,
    )
}
