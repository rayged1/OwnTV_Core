package tv.own.owntv.core.jellyfin

sealed interface JellyfinMusicFolder {
    data object Artists : JellyfinMusicFolder
    data object Recent : JellyfinMusicFolder
    data class Played(val restoredIds: List<String>) : JellyfinMusicFolder
    data class Artist(val id: String) : JellyfinMusicFolder
    data class Album(val id: String) : JellyfinMusicFolder
    data class Search(val query: String) : JellyfinMusicFolder
}

data class JellyfinMusicItem(
    val id: String,
    val title: String,
    val type: String,
    val artist: String?,
    val album: String?,
    val albumId: String?,
    val artwork: String?,
    val durationMs: Long?,
    val userData: JellyfinUserData?,
) {
    val uri: String get() = jellyfinItemUri(id)

    fun openFolder(): JellyfinMusicFolder? = when (type) {
        "MusicArtist" -> JellyfinMusicFolder.Artist(id)
        "MusicAlbum" -> JellyfinMusicFolder.Album(id)
        else -> null
    }
}

data class JellyfinMusicPage(val items: List<JellyfinMusicItem>, val hasMore: Boolean)
