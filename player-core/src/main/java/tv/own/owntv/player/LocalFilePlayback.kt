package tv.own.owntv.player

import android.content.Context
import androidx.core.net.toUri
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tv.own.owntv.core.files.FileListing
import tv.own.owntv.core.files.LocalFile
import tv.own.owntv.core.files.LocalFileKind
import tv.own.owntv.core.player.EnginePreference
import tv.own.owntv.core.storage.MediaTarget

/**
 * Queue the visible media in browse order and preserve that queue on engine switches. A server
 * folder (WebDAV) passes its sign-in as [httpHeaders], sent with every file, and [fetchRemote], which
 * copies a same-name subtitle to this device just before its film is opened, and a track's lyrics and
 * cover when the audio screen shows them.
 */
fun OwnTVPlayer.playLocalFiles(
    context: Context,
    listing: FileListing,
    visible: List<LocalFile>,
    selected: LocalFile,
    startPositionMs: Long = 0,
    profileId: Long? = null,
    httpHeaders: String? = null,
    fetchRemote: (suspend (LocalFile) -> File?)? = null,
) {
    val media = visible.filter {
        it.kind == LocalFileKind.AUDIO || (selected.kind != LocalFileKind.AUDIO && it.kind == LocalFileKind.VIDEO)
    }
    val start = media.indexOfFirst { it.location == selected.location }
    if (start < 0) return
    val items = media.map { file ->
        val subs = listing.subtitlesFor(file)
        val lyrics = listing.audioLyricsFor(file)
        val cover = listing.audioCover()?.takeIf { file.kind == LocalFileKind.AUDIO }
        val meta = MediaMeta(
            title = file.title,
            kind = if (file.kind == LocalFileKind.AUDIO) MediaKind.AUDIO else MediaKind.VIDEO,
            localFile = file,
            localProfileId = profileId,
            audioLyricsFile = lyrics?.location,
            audioCoverFile = cover?.location,
            // A server's lyrics and cover are copied over only when the audio screen asks for them.
            fetchSidecar = fetchRemote?.takeIf { file.remote }?.let { fetch ->
                { location -> listOfNotNull(lyrics, cover).firstOrNull { it.location == location }?.let { fetch(it) }?.absolutePath }
            },
            localSubtitles = subs.filterNot { MediaTarget.isDocument(it.location) || it.remote }.map { it.externalSub(it.location) },
        )
        val documents = subs.filter { MediaTarget.isDocument(it.location) }
        val remote = subs.filter { it.remote }
        PlaylistItem(
            file.location,
            meta,
            httpHeaders = httpHeaders.takeIf { file.remote },
            resolveLocalSubtitles = (documents + remote).takeIf { it.isNotEmpty() }?.let {
                suspend {
                    it.mapNotNull { sub ->
                        if (sub.remote) fetchRemote?.invoke(sub)?.let { copy -> sub.externalSub(copy.absolutePath) }
                        else copySubtitle(context, sub)
                    }
                }
            },
        )
    }
    playEpisodes(items, start, startPositionMs, vodEngineOverride = EnginePreference.MPV_FIRST)
}

private fun LocalFile.externalSub(path: String) =
    OwnTVPlayer.ExternalSub(path, name, null, ExternalSubtitleSource.LOCAL)

/** Both engines use a path for external subtitle tracks. Copy only the item being opened. */
private suspend fun copySubtitle(context: Context, sub: LocalFile): OwnTVPlayer.ExternalSub? =
    withContext(Dispatchers.IO) {
        val directory = File(context.cacheDir, "local_subtitles")
        val key = "${sub.location.hashCode()}_${sub.modifiedAt}_${sub.sizeBytes}.${sub.extension}"
        val target = File(directory, key)
        if (target.isFile) return@withContext sub.externalSub(target.absolutePath)
        if ((sub.sizeBytes ?: 0) > MAX_SUBTITLE_BYTES) return@withContext null
        directory.mkdirs()
        val copied = runCatching {
            val tmp = File.createTempFile("subtitle_", null, directory)
            try {
                val input = context.contentResolver.openInputStream(sub.location.toUri()) ?: throw IOException()
                val complete = input.use { from ->
                    tmp.outputStream().use write@{ to ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var total = 0L
                        while (true) {
                            val count = from.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > MAX_SUBTITLE_BYTES) return@write false
                            to.write(buffer, 0, count)
                        }
                        true
                    }
                }
                complete && (tmp.renameTo(target) || target.isFile)
            } finally {
                tmp.delete()
            }
        }.getOrDefault(false)
        if (copied) sub.externalSub(target.absolutePath) else null
    }

private const val MAX_SUBTITLE_BYTES = 16L * 1024 * 1024
