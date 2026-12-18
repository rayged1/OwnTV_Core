package tv.own.owntv.player

import tv.own.owntv.core.files.AudioTags
import tv.own.owntv.core.files.LocalFile
import tv.own.owntv.core.files.LocalFileKind
import tv.own.owntv.core.files.RemoteFiles
import tv.own.owntv.core.jellyfin.JellyfinMusicItem
import tv.own.owntv.core.player.enginePinKey

fun OwnTVPlayer.playJellyfinMusic(sourceId: Long, tracks: List<JellyfinMusicItem>, selected: JellyfinMusicItem, positionMs: Long) {
    if (tracks.isEmpty()) return
    val items = tracks.map { track ->
        PlaylistItem(track.uri, MediaMeta(title = track.title, subtitle = track.artist,
            logoUrl = track.artwork, contentKey = enginePinKey(sourceId, "AUDIO", track.id),
            kind = MediaKind.AUDIO, jellyfinTrack = track), jellyfinSourceId = sourceId)
    }
    playEpisodes(items, tracks.indexOfFirst { it.id == selected.id }.coerceAtLeast(0), positionMs)
    enterAudioOnly()
}

/**
 * A Jellyfin folder opened in Files: its videos (or its tracks) queued in browse order from
 * [selected]. Each item is resolved, played and reported to the server exactly like a film from
 * Movies, so the server's resume point and watched mark are the same wherever it was opened; tracks
 * go through [playJellyfinMusic], whose activity Recently played shows.
 */
fun OwnTVPlayer.playJellyfinFiles(sourceId: Long, visible: List<LocalFile>, selected: LocalFile, positionMs: Long) {
    val media = visible.filter { it.kind == selected.kind && RemoteFiles.jellyfinId(it) != null }
    if (selected.kind == LocalFileKind.AUDIO) {
        val tracks = media.map { file ->
            JellyfinMusicItem(RemoteFiles.jellyfinId(file)!!, file.title, "Audio", null, null, null, file.artworkUrl, file.durationMs, null)
        }
        tracks.firstOrNull { it.uri == selected.location }?.let { playJellyfinMusic(sourceId, tracks, it, positionMs) }
        return
    }
    val start = media.indexOfFirst { it.location == selected.location }
    if (start < 0) return
    playEpisodes(media.map { file ->
        PlaylistItem(file.location, MediaMeta(title = file.title, logoUrl = file.artworkUrl,
            contentKey = enginePinKey(sourceId, "MOVIE", RemoteFiles.jellyfinId(file))), jellyfinSourceId = sourceId)
    }, start, positionMs)
}

internal fun JellyfinMusicItem.audioTags() = AudioTags(title, artist, album, durationMs, null)
