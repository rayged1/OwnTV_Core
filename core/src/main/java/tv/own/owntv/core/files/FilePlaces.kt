package tv.own.owntv.core.files

import org.json.JSONArray
import org.json.JSONObject

/** The three tabs of Files, and the kinds of folder the user can add to them. */
enum class FilePlaceKind(internal val key: String) {
    DEVICE("device"), JELLYFIN("jellyfin"), WEBDAV("webdav");

    internal companion object {
        fun of(key: String?): FilePlaceKind? = entries.firstOrNull { it.key == key }
    }
}

/**
 * A folder the user added to Files. Each kind names its folder in a form that survives a backup
 * restored on another device:
 * - [FilePlaceKind.DEVICE]: [location] is a path (TV) or a granted folder's `content://` address (phone).
 * - [FilePlaceKind.JELLYFIN]: [server] and [user] are the playlist's server address and account id,
 *   [location] the folder's item id — never the playlist's row id, which a restore renumbers.
 * - [FilePlaceKind.WEBDAV]: [server] is the saved server's id, [location] the folder's path inside it
 *   (segments joined by `/`, empty for its top folder).
 */
data class FilePlace(
    val kind: FilePlaceKind,
    val location: String,
    val name: String,
    val server: String = "",
    val user: String = "",
) {
    /** The same folder, whatever it is called. */
    fun sameAs(other: FilePlace): Boolean =
        kind == other.kind && server == other.server && user == other.user && location == other.location

    /** A WebDAV place's folders, top first. */
    val segments: List<String> get() = location.split('/').filter { it.isNotEmpty() }
}

/** One profile's added folders, as stored in settings and in a backup. */
data class FilePlaces(val places: List<FilePlace> = emptyList()) {
    fun of(kind: FilePlaceKind): List<FilePlace> = places.filter { it.kind == kind }

    /** Adds [place] at the end; a folder already there keeps its place and name. */
    fun plus(place: FilePlace): FilePlaces = if (places.any { it.sameAs(place) }) this else FilePlaces(places + place)

    fun minus(place: FilePlace): FilePlaces = FilePlaces(places.filterNot { it.sameAs(place) })

    fun toJson(): JSONObject = JSONObject().put("places", JSONArray().apply {
        places.forEach { place ->
            put(JSONObject().put("k", place.kind.key).put("l", place.location).put("n", place.name)
                .apply { if (place.server.isNotEmpty()) put("s", place.server) }
                .apply { if (place.user.isNotEmpty()) put("u", place.user) })
        }
    })

    companion object {
        /** Reads a stored or restored blob; an entry this build does not understand is left out. */
        fun fromJson(raw: String?): FilePlaces {
            val array = raw?.let { runCatching { JSONObject(it).optJSONArray("places") }.getOrNull() } ?: return FilePlaces()
            var result = FilePlaces()
            for (i in 0 until array.length()) {
                val entry = array.optJSONObject(i) ?: continue
                val kind = FilePlaceKind.of(entry.optString("k")) ?: continue
                val location = entry.optString("l")
                val server = entry.optString("s")
                val valid = when (kind) {
                    FilePlaceKind.DEVICE -> location.isNotBlank()
                    FilePlaceKind.JELLYFIN -> location.isNotBlank() && server.isNotBlank()
                    FilePlaceKind.WEBDAV -> server.isNotBlank() && location.split('/').none { it == "." || it == ".." }
                }
                if (!valid) continue
                result = result.plus(FilePlace(kind, location, entry.optString("n").ifBlank { location }, server, entry.optString("u")))
            }
            return result
        }
    }
}
