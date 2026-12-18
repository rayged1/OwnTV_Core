package tv.own.owntv.core.files

import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.download.DownloadServer
import tv.own.owntv.core.download.DownloadServerProfile
import tv.own.owntv.core.jellyfin.JellyfinClient
import tv.own.owntv.core.jellyfin.JellyfinItem
import tv.own.owntv.core.jellyfin.jellyfinItemId
import tv.own.owntv.core.jellyfin.jellyfinItemUri

/**
 * Files' Jellyfin and WebDAV tabs: a server folder read into the same [FileListing] a device folder
 * gives, so both apps draw, sort and play all three tabs with one set of code.
 */
class RemoteFiles(private val jellyfin: JellyfinClient, private val webdav: DownloadServer) {
    /** [folderId] null = the account's libraries. Folders, videos and audio; anything else is left out. */
    suspend fun jellyfin(source: SourceEntity, folderId: String?): FileListing = try {
        FileListing(jellyfin.children(source, folderId).mapNotNull { item ->
            // A tile-sized picture, not the full poster.
            jellyfinEntry(item) { id, tag -> jellyfin.image(source.url, id, "Primary", tag)?.let { "$it&maxWidth=480" } }
        })
    } catch (e: java.io.IOException) {
        // The apps can only say the folder did not open; the cause is kept here. Never the address or the sign-in.
        android.util.Log.w(TAG, "Jellyfin folder failed: folder=${folderId ?: "libraries"} ${e.javaClass.simpleName}" +
            ((e as? JellyfinClient.Failure)?.let { " HTTP ${it.status}" } ?: ""))
        throw e
    }

    /** The folders and media files of [path] on [server], with same-name subtitles and lyrics beside them. */
    suspend fun webdav(server: DownloadServerProfile, path: List<String>): FileListing =
        FileListing(webdav.entries(server, path).mapNotNull { entry ->
            val kind = LocalFiles.classify(entry.name, entry.folder) ?: return@mapNotNull null
            LocalFile(webdav.fileUrl(server, path, entry.name), entry.name, kind, entry.sizeBytes, entry.modifiedAt)
        })

    /** The sign-in the player sends with each of [server]'s files. */
    suspend fun webdavHeaders(server: DownloadServerProfile): String? = webdav.readHeaders(server)

    /** A subtitle, lyrics or cover beside a WebDAV file copied into [directory] for the player; null when it cannot be read. */
    suspend fun webdavSidecar(server: DownloadServerProfile, subtitle: LocalFile, directory: java.io.File): java.io.File? = try {
        // Named after the file and its version, so a film opened again reuses the copy.
        val target = java.io.File(directory, "${subtitle.location.hashCode()}_${subtitle.modifiedAt}_${subtitle.sizeBytes}.${subtitle.extension}")
        if (target.isFile) target else webdav.read(server, subtitle.location, MAX_SUBTITLE_BYTES)?.let { bytes ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                directory.mkdirs()
                target.writeBytes(bytes)
                target
            }
        }
    } catch (_: java.io.IOException) { null }

    companion object {
        private const val TAG = "RemoteFiles"

        /** The Jellyfin item id of a Jellyfin entry; null for anything else. */
        fun jellyfinId(file: LocalFile): String? = jellyfinItemId(file.location)

        /** [item] as a Files entry, its picture from [image] (item id, picture tag → address); null when it is neither a folder nor media. */
        internal fun jellyfinEntry(item: JellyfinItem, image: (String, String?) -> String?): LocalFile? {
            val kind = when {
                item.isFolder -> LocalFileKind.FOLDER
                item.mediaType == "Video" -> LocalFileKind.VIDEO
                item.mediaType == "Audio" -> LocalFileKind.AUDIO
                else -> return null
            }
            // Episodes and tracks carry their number, so a name sort keeps a season or an album in order.
            val number = item.index?.takeIf { kind != LocalFileKind.FOLDER && item.type in NUMBERED }
                ?.let { it.toString().padStart(2, '0') + NUMBER_SEPARATOR }.orEmpty()
            val art = image(item.id, item.primaryTag) ?: item.albumId?.let { image(it, item.albumArtTag) }
            return LocalFile(
                jellyfinItemUri(item.id), number + item.name, kind,
                modifiedAt = item.addedAt, artworkUrl = art,
                durationMs = item.durationSecs?.toLong()?.times(1_000),
                resumeMs = item.userData?.positionMs?.takeIf { it > 0 && item.userData.played.not() },
            )
        }

        private val NUMBERED = setOf("Episode", "Audio")
        private const val NUMBER_SEPARATOR = ". "
        private const val MAX_SUBTITLE_BYTES = 16L * 1024 * 1024
    }
}
