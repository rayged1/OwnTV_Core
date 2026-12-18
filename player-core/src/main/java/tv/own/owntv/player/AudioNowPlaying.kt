package tv.own.owntv.player

import android.graphics.Bitmap
import okhttp3.OkHttpClient
import tv.own.owntv.core.files.AudioDetails
import tv.own.owntv.core.files.AudioLyrics
import tv.own.owntv.core.files.AudioTags

/*
 * What every audio screen (the TV's HUD and top-bar bar, the phone's player) shows for the track now
 * playing, in one lookup order: what the Jellyfin server says first, then the file itself and the
 * files beside it, then the free online services when their setting is on. [http] is the app's shared
 * client, so the online lookups follow the user's proxy and DNS.
 */

suspend fun OwnTVPlayer.audioTags(meta: MediaMeta): AudioTags? =
    meta.jellyfinTrack?.audioTags() ?: meta.localFile?.let { AudioDetails.tags(appContext, it) }

suspend fun OwnTVPlayer.audioArtwork(meta: MediaMeta, tags: AudioTags?, online: Boolean, http: OkHttpClient): Bitmap? =
    meta.jellyfinTrack?.artwork?.let { jellyfinAlbumArt(it) }
        ?: tags?.let { AudioDetails.artwork(appContext, it, meta.sidecar(meta.audioCoverFile), online, http) }

suspend fun OwnTVPlayer.audioLyrics(meta: MediaMeta, tags: AudioTags?, online: Boolean, http: OkHttpClient): AudioLyrics? {
    val track = meta.jellyfinTrack
    if (track != null) {
        return jellyfinLyrics(track) ?: tags?.takeIf { online }?.let { AudioDetails.onlineLyrics(track.title, it, http) }
    }
    val file = meta.localFile ?: return null
    return tags?.let { AudioDetails.lyrics(appContext, file, it, meta.sidecar(meta.audioLyricsFile), online, http) }
}

/** [location] readable on this device: itself, or a server file's local copy. */
private suspend fun MediaMeta.sidecar(location: String?): String? =
    location?.let { fetchSidecar?.invoke(it) ?: it.takeUnless { fetchSidecar != null } }
