package tv.own.owntv.core.jellyfin

import android.content.Context
import androidx.core.content.edit
import android.media.MediaCodecList
import android.util.JsonReader
import android.util.JsonToken
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.time.Instant
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import tv.own.owntv.core.CoreBuildInfo
import tv.own.owntv.core.backup.DeviceIdentity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.files.AudioLyrics
import tv.own.owntv.core.network.StreamHeaders

class JellyfinClient(context: Context, http: OkHttpClient) {
    // Calls carrying the token never follow a redirect: OkHttp would resend the header to wherever it points.
    private val network = http.newBuilder().followRedirects(false).followSslRedirects(false).build()
    // The anonymous server-info call does, so an address typed as http:// reaches a server behind HTTPS.
    private val discovery = http.newBuilder().followRedirects(true).followSslRedirects(true).build()
    private val cacheDir = context.cacheDir
    private val deviceProfile by lazy {
        val types = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.asSequence()
            .filterNot { it.isEncoder }.flatMap { it.supportedTypes.asSequence() }.toSet()
        val video = mapOf("video/avc" to "h264", "video/hevc" to "hevc", "video/av01" to "av1",
            "video/x-vnd.on2.vp9" to "vp9", "video/x-vnd.on2.vp8" to "vp8", "video/mpeg2" to "mpeg2video",
            "video/mp4v-es" to "mpeg4")
        jellyfinDeviceProfile(video.filterKeys { it in types }.values.toSet(),
            setOf("aac", "mp3", "mp2", "flac", "alac", "opus", "vorbis", "pcm_s16le", "pcm_s24le", "pcm_s16be",
                "ac3", "eac3", "dts", "truehd", "wmav2", "wmapro", "ape", "wavpack"))
    }
    private val device = DeviceIdentity.of(context).name
    /** The id of sessions signed in before each sign-in got its own (see [Session.deviceId]). */
    private val installDeviceId by lazy {
        val settings = context.getSharedPreferences("jellyfin_device", Context.MODE_PRIVATE)
        settings.getString("id", null) ?: UUID.randomUUID().toString().also {
            settings.edit { putString("id", it) }
        }
    }

    data class Server(val name: String, val url: String)

    /**
     * [deviceId] is new for every sign-in. Jellyfin signs out the earlier tokens of a user on the same
     * device id, so one shared id would let a second playlist for the same account, or a sign-in
     * that is then abandoned, revoke the token another playlist still uses. Null = the install's id.
     */
    class Session(val userId: String, internal val token: String, internal val deviceId: String? = null)

    class QuickConnect(val code: String, internal val secret: String)

    class Connection(val server: Server, val session: Session, val libraries: List<JellyfinItem>)

    class Failure(val status: Int) : IOException("Jellyfin HTTP $status")

    class UnsupportedVersion : IOException("Jellyfin 10.10 or later is required")

    class QuickConnectExpired : IOException()

    class QuickConnectDisabled : IOException()

    suspend fun server(address: String): Server {
        val typed = serverUrl(address)
        val (url, info) = requestUrl(endpoint(typed, "System/Info/Public", emptyMap()), null, null, discovery) { body, response ->
            response.request.url to JSONObject(body.string())
        }
        if (!supportedVersion(info.optString("Version"))) throw UnsupportedVersion()
        // Keep the address the redirects ended on, minus the endpoint itself.
        val base = url.newBuilder().query(null)
            .encodedPath(url.encodedPath.removeSuffix("System/Info/Public").ifEmpty { "/" }).build()
        return Server(info.optString("ServerName").ifBlank { base.host }, base.toString().trimEnd('/'))
    }

    private suspend fun signIn(server: Server, username: String, password: String, deviceId: String): Session =
        authenticate(server, "Users/AuthenticateByName", JSONObject().put("Username", username).put("Pw", password), deviceId)

    private suspend fun startQuickConnect(server: Server, deviceId: String): QuickConnect {
        val data = request(serverUrl(server.url), "QuickConnect/Initiate", body = JSONObject(), deviceId = deviceId) {
            JSONObject(it.string())
        }
        return QuickConnect(data.getString("Code"), data.getString("Secret"))
    }

    private suspend fun finishQuickConnect(server: Server, pending: QuickConnect, deviceId: String): Session? {
        val ready = request(serverUrl(server.url), "QuickConnect/Connect", query = mapOf("secret" to pending.secret),
            deviceId = deviceId) { JSONObject(it.string()).optBoolean("Authenticated") }
        if (!ready) return null
        return authenticate(server, "Users/AuthenticateWithQuickConnect", JSONObject().put("Secret", pending.secret), deviceId)
    }

    suspend fun connect(address: String, username: String, password: String): Connection {
        val server = server(address)
        val session = signIn(server, username.trim(), password, UUID.randomUUID().toString())
        return Connection(server, session, libraries(server.url, session))
    }

    suspend fun connectWithCode(address: String, onCode: (String) -> Unit): Connection {
        val server = server(address)
        val deviceId = UUID.randomUUID().toString()
        val pending = try {
            startQuickConnect(server, deviceId)
        } catch (e: Failure) {
            // 401 here means Quick Connect is switched off on the server.
            if (e.status == 401) throw QuickConnectDisabled() else throw e
        }
        onCode(pending.code)
        val session = withTimeoutOrNull(5 * 60 * 1000L) {
            var answer = finishQuickConnect(server, pending, deviceId)
            while (answer == null) {
                delay(2_000)
                answer = finishQuickConnect(server, pending, deviceId)
            }
            answer
        } ?: throw QuickConnectExpired()
        return Connection(server, session, libraries(server.url, session))
    }

    suspend fun signOut(address: String, session: Session) {
        request(serverUrl(address), "Sessions/Logout", session, body = JSONObject()) { Unit }
    }

    /**
     * The server's own clock, from the `Date` header of its public info, or null when it sends none.
     * "Changed since" queries compare against times the server wrote, so they are asked in its time.
     */
    internal suspend fun serverTime(address: String): Long? =
        requestUrl(endpoint(serverUrl(address), "System/Info/Public", emptyMap()), null, null) { _, response ->
            response.headers.getDate("Date")?.time
        }

    suspend fun libraries(address: String, session: Session): List<JellyfinItem> =
        page(serverUrl(address), "UserViews", session, emptyMap()).items

    fun playbackHeaders(source: SourceEntity): String? = source.password?.takeIf { it.isNotBlank() }?.let {
        StreamHeaders.encode(mapOf("Authorization" to authHeader(it, source.stalkerDeviceId)))
    }

    /**
     * Where a direct-play URL really leads. An item whose file lives elsewhere (a `.strm`, a remote
     * path) is answered with a redirect to another host; the engines would follow it with the
     * token header attached, so such a stream is played from its target without the header.
     * Returns the URL to open and whether it is still the server's own (and needs the header).
     */
    suspend fun directTarget(source: SourceEntity, url: String): Pair<String, Boolean> {
        val address = url.toHttpUrlOrNull() ?: return url to true
        val session = source.jellyfinSession()
        val request = Request.Builder().url(address).header("Range", "bytes=0-0")
            .header("Authorization", authHeader(session.token, session.deviceId)).build()
        val location = suspendCancellableCoroutine<String?> { continuation ->
            val call = network.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resume(null)
                override fun onResponse(call: Call, response: Response) = response.use {
                    continuation.resume(if (it.isRedirect) it.header("Location") else null)
                }
            })
        } ?: return url to true
        val target = address.resolve(location) ?: return url to true
        val sameServer = target.scheme == address.scheme && target.host == address.host && target.port == address.port
        return if (sameServer) url to true else target.toString() to false
    }

    fun downloadUrl(source: SourceEntity, storedUri: String): String {
        val item = jellyfinItemId(storedUri) ?: throw IOException("Invalid Jellyfin item")
        return endpoint(serverUrl(source.url), "Items/$item/Download", emptyMap()).toString()
    }

    suspend fun playback(
        source: SourceEntity,
        storedUrl: String,
        audio: Boolean = false,
        transcode: Boolean = false,
        mediaSourceId: String? = null,
    ): JellyfinPlayback {
        val itemId = jellyfinItemId(storedUrl) ?: throw IOException("Invalid Jellyfin item")
        val base = serverUrl(source.url)
        val session = source.jellyfinSession()
        val query = buildMap {
            put("UserId", session.userId)
            put("IsPlayback", "true")
            put("AutoOpenLiveStream", "false")
            mediaSourceId?.let { put("MediaSourceId", it) }
            if (transcode) {
                put("EnableDirectPlay", "false")
                put("EnableDirectStream", "false")
                put("AllowVideoStreamCopy", "false")
                put("AllowAudioStreamCopy", "false")
            }
        }
        val info = request(base, "Items/$itemId/PlaybackInfo", session, query = query,
            body = JSONObject().put("DeviceProfile", deviceProfile)) { JSONObject(it.string()) }
        return readJellyfinPlayback(base, itemId, info, audio)
    }

    suspend fun downloadSubtitle(source: SourceEntity, subtitle: JellyfinSubtitle): File {
        val base = serverUrl(source.url)
        val url = subtitle.url.toHttpUrlOrNull() ?: throw IOException("Invalid Jellyfin subtitle URL")
        if (url.scheme != base.scheme || url.host != base.host || url.port != base.port) {
            throw IOException("Jellyfin subtitle on another host")
        }
        val session = source.jellyfinSession()
        return request(url, session) { body ->
            val suffix = when (subtitle.format) {
                "subrip" -> "srt"
                "webvtt" -> "vtt"
                else -> subtitle.format
            }
            val buffer = body.source()
            if (buffer.request(MAX_SUBTITLE_BYTES + 1)) throw IOException("Jellyfin subtitle is too large")
            val file = File.createTempFile("jellyfin-sub-", ".$suffix", cacheDir)
            try {
                file.writeBytes(buffer.readByteArray())
                file
            } catch (e: IOException) {
                file.delete()
                throw e
            }
        }
    }

    internal suspend fun watchedItems(source: SourceEntity, kinds: String, filter: String): List<JellyfinItem> =
        pages(serverUrl(source.url), "Items", source.jellyfinSession(), mapOf(
            "Recursive" to "true", "IncludeItemTypes" to kinds, "Filters" to filter, "EnableUserData" to "true",
        ))

    suspend fun lyrics(source: SourceEntity, storedUri: String): AudioLyrics? {
        val item = jellyfinItemId(storedUri) ?: return null
        return try {
            request(serverUrl(source.url), "Audio/$item/Lyrics", source.jellyfinSession()) {
                readJellyfinLyrics(JSONObject(it.string()))
            }
        } catch (_: IOException) { null }
    }

    suspend fun segments(source: SourceEntity, storedUri: String): List<tv.own.owntv.core.skip.RawSkipSegment> {
        val item = jellyfinItemId(storedUri) ?: return emptyList()
        return try {
            request(serverUrl(source.url), "MediaSegments/$item", source.jellyfinSession()) {
                readJellyfinSegments(JSONObject(it.string()))
            }
        } catch (_: IOException) { emptyList() }
    }

    suspend fun music(source: SourceEntity, folder: JellyfinMusicFolder, page: Int = 0): JellyfinMusicPage {
        val query = buildMap {
            put("Recursive", "true")
            put("EnableUserData", "true")
            put("EnableTotalRecordCount", "true")
            put("StartIndex", (page.coerceAtLeast(0) * MUSIC_PAGE_SIZE).toString())
            put("Limit", MUSIC_PAGE_SIZE.toString())
            when (folder) {
                JellyfinMusicFolder.Artists -> put("IncludeItemTypes", "MusicArtist")
                JellyfinMusicFolder.Recent -> {
                    put("IncludeItemTypes", "MusicAlbum")
                    put("SortBy", "DateCreated")
                    put("SortOrder", "Descending")
                }
                is JellyfinMusicFolder.Played -> {
                    put("IncludeItemTypes", "Audio")
                    put("Filters", "IsPlayed")
                    put("SortBy", "DatePlayed")
                    put("SortOrder", "Descending")
                }
                is JellyfinMusicFolder.Artist -> {
                    put("IncludeItemTypes", "MusicAlbum")
                    put("ParentId", folder.id)
                }
                is JellyfinMusicFolder.Album -> {
                    put("IncludeItemTypes", "Audio")
                    put("ParentId", folder.id)
                    put("SortBy", "ParentIndexNumber,IndexNumber,SortName")
                }
                is JellyfinMusicFolder.Search -> {
                    put("IncludeItemTypes", "MusicArtist,MusicAlbum,Audio")
                    put("SearchTerm", folder.query)
                }
            }
        }
        val base = serverUrl(source.url)
        val session = source.jellyfinSession()
        val result = page(base, "Items", session, query)
        val restored = if (page == 0 && folder is JellyfinMusicFolder.Played && folder.restoredIds.isNotEmpty()) {
            page(base, "Items", session, mapOf("Ids" to folder.restoredIds.take(MUSIC_PAGE_SIZE).joinToString(","),
                "EnableUserData" to "true", "Limit" to MUSIC_PAGE_SIZE.toString())).items
                .sortedBy { folder.restoredIds.indexOf(it.id) }
        } else emptyList()
        return JellyfinMusicPage((restored + result.items).distinctBy { it.id }.map { item ->
            val albumId = item.albumId ?: (folder as? JellyfinMusicFolder.Album)?.id
            // A track's own picture tag belongs to the track; the album's tag to the album.
            val art = when {
                albumId != null && item.albumArtTag != null -> image(source.url, albumId, "Primary", item.albumArtTag)
                else -> image(source.url, item.id, "Primary", item.primaryTag)
            }
            JellyfinMusicItem(item.id, item.name, item.type.orEmpty(), item.artist, item.album, albumId, art,
                item.durationSecs?.toLong()?.times(1_000), item.userData)
        }, page * MUSIC_PAGE_SIZE + result.items.size < result.total && result.items.isNotEmpty())
    }

    suspend fun musicAlbum(source: SourceEntity, albumId: String): List<JellyfinMusicItem> = buildList {
        var index = 0
        do {
            val page = music(source, JellyfinMusicFolder.Album(albumId), index++)
            addAll(page.items)
        } while (page.hasMore)
    }

    /**
     * One folder as a file browser shows it: [parentId] null is the account's libraries, anything
     * else that folder's own children (a library, a folder, a show, a season, an album) in the
     * server's order, with the user's resume state.
     */
    suspend fun children(source: SourceEntity, parentId: String?): List<JellyfinItem> {
        val session = source.jellyfinSession()
        if (parentId == null) return libraries(source.url, session)
        return pages(serverUrl(source.url), "Items", session, mapOf(
            "ParentId" to parentId, "EnableUserData" to "true", "Fields" to "DateCreated",
        ))
    }

    suspend fun albumArt(url: String): android.graphics.Bitmap? {
        val address = url.toHttpUrlOrNull() ?: return null
        return try {
            requestUrl(address, null, null) { body, _ ->
                val data = body.source()
                if (data.request(MAX_ALBUM_ART_BYTES + 1)) return@requestUrl null
                val bytes = data.readByteArray()
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        } catch (_: IOException) { null }
    }

    internal suspend fun userData(source: SourceEntity, itemId: String): JellyfinUserData? {
        val session = source.jellyfinSession()
        return request(serverUrl(source.url), "UserItems/$itemId/UserData", session,
            query = mapOf("UserId" to session.userId)) { readJellyfinUserData(JSONObject(it.string())) }
    }

    internal suspend fun reportPlayback(source: SourceEntity, remoteId: String, event: JellyfinProgressEvent) {
        val session = source.jellyfinSession()
        val path = when (event.kind) {
            JellyfinProgressKind.START -> "Sessions/Playing"
            JellyfinProgressKind.PROGRESS -> "Sessions/Playing/Progress"
            JellyfinProgressKind.STOP -> "Sessions/Playing/Stopped"
        }
        val body = JSONObject().put("ItemId", remoteId).put("PositionTicks", event.positionMs * 10_000L)
            .put("MediaSourceId", event.mediaSourceId).put("PlaySessionId", event.playSessionId)
            .put("PlayMethod", if (event.transcode) "Transcode" else "DirectPlay").put("IsPaused", event.paused)
        request(serverUrl(source.url), path, session, body = body) { Unit }
        if (event.watched) {
            request(serverUrl(source.url), "UserPlayedItems/$remoteId", session,
                query = mapOf("UserId" to session.userId, "DatePlayed" to Instant.ofEpochMilli(event.at).toString()),
                body = JSONObject()) { Unit }
        }
    }

    internal suspend fun reportOfflinePlayback(source: SourceEntity, itemId: String, event: JellyfinProgressEvent) {
        val session = source.jellyfinSession()
        val server = userData(source, itemId)
        if (!offlinePlayWins(server?.lastPlayedAt, event.at)) return
        val body = JSONObject().put("PlaybackPositionTicks", if (event.watched) 0L else event.positionMs * 10_000L)
            .put("LastPlayedDate", Instant.ofEpochMilli(event.at).toString())
            .put("Played", event.watched || server?.played == true)
        request(serverUrl(source.url), "UserItems/$itemId/UserData", session,
            query = mapOf("UserId" to session.userId), body = body) { Unit }
    }

    internal suspend fun items(
        address: String,
        session: Session,
        parentId: String,
        kind: String,
        changedSince: Instant? = null,
        details: Boolean = true,
    ): List<JellyfinItem> = pages(
        serverUrl(address),
        "Items",
        session,
        buildMap {
            put("ParentId", parentId)
            put("Recursive", "true")
            put("IncludeItemTypes", kind)
            if (details) put("Fields", "Overview,ProviderIds,DateCreated")
            if (changedSince != null) put("MinDateLastSaved", changedSince.toString())
        },
    )

    /** These items with their details and the user's state, a hundred per request. */
    internal suspend fun itemsByIds(source: SourceEntity, ids: List<String>): List<JellyfinItem> =
        itemsByIds(source.url, source.jellyfinSession(), ids)

    internal suspend fun itemsByIds(address: String, session: Session, ids: List<String>): List<JellyfinItem> =
        ids.chunked(100).flatMap { chunk ->
            page(serverUrl(address), "Items", session, mapOf(
                "Ids" to chunk.joinToString(","), "Fields" to "Overview,ProviderIds,DateCreated", "EnableUserData" to "true",
            )).items
        }

    /** Every episode of one show with the user's state (resume point, watched, last played). */
    internal suspend fun showEpisodes(source: SourceEntity, seriesId: String): List<JellyfinItem> =
        pages(serverUrl(source.url), "Items", source.jellyfinSession(), mapOf(
            "ParentId" to seriesId, "Recursive" to "true", "IncludeItemTypes" to "Episode", "EnableUserData" to "true",
        ))

    internal suspend fun seasons(address: String, session: Session, seriesId: String): List<JellyfinItem> =
        pages(serverUrl(address), "Shows/$seriesId/Seasons", session, emptyMap(), paged = false)

    internal suspend fun episodes(address: String, session: Session, seriesId: String): List<JellyfinItem> =
        pages(serverUrl(address), "Shows/$seriesId/Episodes", session, mapOf("Fields" to "Overview,ProviderIds"))

    internal fun image(address: String, itemId: String, kind: String, tag: String?): String? =
        tag?.let {
            endpoint(serverUrl(address), "Items/$itemId/Images/$kind", mapOf("tag" to tag)).toString()
        }

    private suspend fun authenticate(server: Server, path: String, body: JSONObject, deviceId: String): Session =
        request(serverUrl(server.url), path, body = body, deviceId = deviceId) {
            val result = JSONObject(it.string())
            Session(result.getJSONObject("User").getString("Id"), result.getString("AccessToken"), deviceId)
        }

    private suspend fun pages(
        base: HttpUrl,
        path: String,
        session: Session,
        query: Map<String, String>,
        paged: Boolean = true,
    ): List<JellyfinItem> {
        if (!paged) return page(base, path, session, query).items
        // A fixed order keeps the pages from shifting under a library that changes mid-sync.
        return collectPages { offset ->
            page(base, path, session, mapOf("SortBy" to "SortName,Id") + query + mapOf(
                "StartIndex" to offset.toString(), "Limit" to PAGE_SIZE.toString(), "EnableTotalRecordCount" to "true",
            ))
        }
    }

    private suspend fun page(base: HttpUrl, path: String, session: Session, query: Map<String, String>): JellyfinPage =
        request(base, path, session, query = query + ("UserId" to session.userId)) {
            JsonReader(it.charStream()).use(::readJellyfinPage)
        }

    private suspend fun <T> request(
        base: HttpUrl,
        path: String,
        session: Session,
        query: Map<String, String> = emptyMap(),
        body: JSONObject? = null,
        parse: (okhttp3.ResponseBody) -> T,
    ): T = requestUrl(endpoint(base, path, query), AuthOf(session.token, session.deviceId), body) { it, _ -> parse(it) }

    private suspend fun <T> request(url: HttpUrl, session: Session, parse: (okhttp3.ResponseBody) -> T): T =
        requestUrl(url, AuthOf(session.token, session.deviceId), null) { it, _ -> parse(it) }

    /** Calls made before there is a session (sign-in), under the sign-in's own device id. */
    private suspend fun <T> request(
        base: HttpUrl,
        path: String,
        query: Map<String, String> = emptyMap(),
        body: JSONObject? = null,
        deviceId: String?,
        token: String? = null,
        parse: (okhttp3.ResponseBody) -> T,
    ): T = requestUrl(endpoint(base, path, query), AuthOf(token, deviceId), body) { it, _ -> parse(it) }

    private class AuthOf(val token: String?, val deviceId: String?)

    private suspend fun <T> requestUrl(
        url: HttpUrl,
        auth: AuthOf?,
        body: JSONObject?,
        client: OkHttpClient = network,
        parse: (okhttp3.ResponseBody, Response) -> T,
    ): T = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder()
            .url(url)
            .header("Authorization", authHeader(auth?.token, auth?.deviceId))
            .apply { if (body != null) post(body.toString().toRequestBody(JSON)) }
            .build()
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                // The exception's type and text tell a wrong address from a timeout or a certificate
                // problem; neither carries the token, which travels only in the header.
                continuation.resumeWithException(IOException("Jellyfin connection failed: ${e.javaClass.simpleName}: ${e.message}"))
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val value = response.use {
                        if (!it.isSuccessful) throw Failure(it.code)
                        parse(it.body, it)
                    }
                    continuation.resume(value)
                } catch (e: Failure) {
                    continuation.resumeWithException(e)
                } catch (_: Exception) {
                    continuation.resumeWithException(IOException("Invalid Jellyfin response"))
                }
            }
        })
    }

    private fun authHeader(token: String?, deviceId: String?): String = buildString {
        val version = CoreBuildInfo.versionName.ifBlank { "1.0" }
        val id = deviceId ?: installDeviceId
        append("MediaBrowser Client=\"OwnTV\", Device=\"${encode(device)}\", DeviceId=\"${encode(id)}\", Version=\"${encode(version)}\"")
        if (token != null) append(", Token=\"${encode(token)}\"")
    }

    companion object {
        private val JSON = "application/json".toMediaType()
        private const val PAGE_SIZE = 200
        private const val MAX_SUBTITLE_BYTES = 4L * 1024 * 1024
        private const val MAX_ALBUM_ART_BYTES = 4L * 1024 * 1024
        private const val MUSIC_PAGE_SIZE = 60

        private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        internal fun serverUrl(address: String): HttpUrl {
            val trimmed = address.trim()
            val candidate = if ("://" in trimmed) trimmed else "http://$trimmed"
            val url = candidate.toHttpUrlOrNull() ?: throw IllegalArgumentException("Invalid Jellyfin server address")
            require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null) {
                "Invalid Jellyfin server address"
            }
            return url
        }

        internal fun supportedVersion(version: String): Boolean {
            val parts = version.split('.')
            val major = parts.firstOrNull()?.toIntOrNull() ?: return false
            val minor = parts.getOrNull(1)?.toIntOrNull() ?: return false
            return major > 10 || major == 10 && minor >= 10
        }

        private fun endpoint(base: HttpUrl, path: String, query: Map<String, String>): HttpUrl =
            base.newBuilder().encodedPath(base.encodedPath.trimEnd('/').ifEmpty { "/" })
                .addPathSegments(path)
                .apply { query.forEach { (key, value) -> addQueryParameter(key, value) } }
                .build()
    }
}

data class JellyfinItem(
    val id: String,
    val name: String,
    val type: String?,
    val collectionType: String?,
    val overview: String?,
    val year: Int?,
    val rating: Double?,
    val durationSecs: Int?,
    val addedAt: Long?,
    val airDateMs: Long?,
    val index: Int?,
    val parentIndex: Int?,
    val seriesId: String?,
    val primaryTag: String?,
    val backdropTag: String?,
    val tmdbId: Int?,
    val userData: JellyfinUserData? = null,
    val artist: String? = null,
    val album: String? = null,
    val albumId: String? = null,
    val albumArtTag: String? = null,
    val isFolder: Boolean = false,
    /** `Video`, `Audio`, … — what a playable item is; null for folders. */
    val mediaType: String? = null,
)

/**
 * Reads page after page until the server's total is reached. A page that comes back empty early, or
 * one that repeats items already read, fails the whole read rather than passing a partial library
 * off as complete (a sync would then prune what it did not see).
 */
internal suspend fun collectPages(fetch: suspend (offset: Int) -> JellyfinPage): List<JellyfinItem> {
    val result = linkedMapOf<String, JellyfinItem>()
    var offset = 0
    while (true) {
        val page = fetch(offset)
        if (page.items.isEmpty()) {
            if (offset < page.total) throw IOException("Incomplete Jellyfin catalog")
            break
        }
        for (item in page.items) result[item.id] = item
        offset += page.items.size
        if (offset >= page.total) break
        if (result.size < offset) throw IOException("Repeated Jellyfin catalog entries")
    }
    return result.values.toList()
}

/** A play made offline is sent only when it is newer than the last play the server knows of. */
internal fun offlinePlayWins(serverLastPlayedAt: Long?, playedAt: Long): Boolean = (serverLastPlayedAt ?: 0L) < playedAt

internal data class JellyfinPage(val items: List<JellyfinItem>, val total: Int)

internal fun readJellyfinPage(reader: JsonReader): JellyfinPage {
    var items: MutableList<JellyfinItem>? = null
    var total: Int? = null
    reader.beginObject()
    while (reader.hasNext()) {
        when (reader.nextName()) {
            "Items" -> {
                val parsed = mutableListOf<JellyfinItem>()
                reader.beginArray()
                while (reader.hasNext()) parsed += readJellyfinItem(reader)
                reader.endArray()
                items = parsed
            }
            "TotalRecordCount" -> total = reader.nextInt()
            else -> reader.skipValue()
        }
    }
    reader.endObject()
    val rows = requireNotNull(items)
    return JellyfinPage(rows, total ?: rows.size)
}

private fun readJellyfinItem(reader: JsonReader): JellyfinItem {
    val scalar = mutableMapOf<String, String>()
    var poster: String? = null
    var backdrop: String? = null
    var tmdb: String? = null
    var userData: JellyfinUserData? = null
    var folder = false
    reader.beginObject()
    while (reader.hasNext()) {
        val field = reader.nextName()
        when {
            reader.peek() == JsonToken.STRING || reader.peek() == JsonToken.NUMBER -> scalar[field] = reader.nextString()
            field == "ImageTags" && reader.peek() == JsonToken.BEGIN_OBJECT -> poster = reader.readObjectValue("Primary")
            field == "ProviderIds" && reader.peek() == JsonToken.BEGIN_OBJECT -> tmdb = reader.readObjectValue("Tmdb")
            field == "UserData" && reader.peek() == JsonToken.BEGIN_OBJECT -> userData = reader.readUserData()
            field == "IsFolder" && reader.peek() == JsonToken.BOOLEAN -> folder = reader.nextBoolean()
            field == "BackdropImageTags" && reader.peek() == JsonToken.BEGIN_ARRAY -> {
                reader.beginArray()
                if (reader.hasNext() && reader.peek() == JsonToken.STRING) backdrop = reader.nextString()
                while (reader.hasNext()) reader.skipValue()
                reader.endArray()
            }
            else -> reader.skipValue()
        }
    }
    reader.endObject()
    fun date(key: String) = scalar[key]?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
    return JellyfinItem(
        id = scalar.getValue("Id"), name = scalar["Name"].orEmpty(), type = scalar["Type"],
        collectionType = scalar["CollectionType"], overview = scalar["Overview"],
        year = scalar["ProductionYear"]?.toIntOrNull(), rating = scalar["CommunityRating"]?.toDoubleOrNull(),
        durationSecs = scalar["RunTimeTicks"]?.toLongOrNull()?.div(10_000_000L)?.toInt(),
        addedAt = date("DateCreated"), airDateMs = date("PremiereDate"), index = scalar["IndexNumber"]?.toIntOrNull(),
        parentIndex = scalar["ParentIndexNumber"]?.toIntOrNull(), seriesId = scalar["SeriesId"],
        primaryTag = poster, backdropTag = backdrop,
        tmdbId = tmdb?.toIntOrNull()?.takeIf { it > 0 },
        userData = userData,
        artist = scalar["AlbumArtist"], album = scalar["Album"], albumId = scalar["AlbumId"],
        albumArtTag = scalar["AlbumPrimaryImageTag"],
        isFolder = folder, mediaType = scalar["MediaType"],
    )
}

data class JellyfinUserData(val positionMs: Long, val played: Boolean, val lastPlayedAt: Long?)

private fun playedAt(value: String?) = value?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }

private fun readJellyfinUserData(data: JSONObject): JellyfinUserData = JellyfinUserData(
    data.optLong("PlaybackPositionTicks").coerceAtLeast(0) / 10_000L,
    data.optBoolean("Played"), playedAt(data.text("LastPlayedDate")),
)

private fun JsonReader.readUserData(): JellyfinUserData {
    var ticks = 0L
    var watched = false
    var last: String? = null
    beginObject()
    while (hasNext()) {
        when (nextName()) {
            "PlaybackPositionTicks" -> if (peek() == JsonToken.NUMBER) ticks = nextLong() else skipValue()
            "Played" -> if (peek() == JsonToken.BOOLEAN) watched = nextBoolean() else skipValue()
            "LastPlayedDate" -> if (peek() == JsonToken.STRING) last = nextString() else skipValue()
            else -> skipValue()
        }
    }
    endObject()
    return JellyfinUserData(ticks.coerceAtLeast(0) / 10_000L, watched, playedAt(last))
}

private fun JsonReader.readObjectValue(key: String): String? {
    var value: String? = null
    beginObject()
    while (hasNext()) {
        val name = nextName()
        if (name.equals(key, ignoreCase = true) && peek() == JsonToken.STRING) value = nextString()
        else skipValue()
    }
    endObject()
    return value
}
