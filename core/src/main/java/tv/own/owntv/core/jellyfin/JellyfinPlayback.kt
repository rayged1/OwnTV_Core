package tv.own.owntv.core.jellyfin

import java.io.IOException
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject

class JellyfinPlayback internal constructor(
    val directUrl: String?,
    val transcodeUrl: String?,
    val playSessionId: String?,
    val mediaSourceId: String,
    val subtitles: List<JellyfinSubtitle>,
)

data class JellyfinSubtitle(val url: String, val index: Int, val title: String, val language: String?, val format: String)

internal fun readJellyfinPlayback(base: HttpUrl, itemId: String, info: JSONObject, audio: Boolean): JellyfinPlayback {
    val sources = info.objects("MediaSources").filter { it.text("Id") != null && !it.optBoolean("RequiresOpening") }
    val media = sources.firstOrNull { it.optBoolean("SupportsDirectPlay") }
        ?: sources.firstOrNull { it.optBoolean("SupportsDirectStream") || it.optBoolean("SupportsTranscoding") }
        ?: throw IOException("Jellyfin returned no playable media source")
    val sourceId = requireNotNull(media.text("Id"))
    val segment = if (audio) "Audio" else "Videos"
    val direct = if (media.optBoolean("SupportsDirectPlay")) {
        base.newBuilder().encodedPath(base.encodedPath.trimEnd('/').ifEmpty { "/" })
            .addPathSegment(segment).addPathSegment(itemId).addPathSegment("stream")
            .addQueryParameter("Static", "true").addQueryParameter("MediaSourceId", sourceId).build().toString()
    } else null
    val transcode = media.text("TranscodingUrl")?.let { jellyfinMediaUrl(base, it) }
    if (direct == null && transcode == null) throw IOException("Jellyfin returned no playable URL")
    val subtitles = media.objects("MediaStreams").mapNotNull { track ->
        if (track.optString("Type") != "Subtitle" || !track.optBoolean("IsExternal") ||
            !track.optBoolean("IsTextSubtitleStream")) return@mapNotNull null
        val index = track.optInt("Index", -1).takeIf { it >= 0 } ?: return@mapNotNull null
        val language = track.text("Language")
        val url = track.text("DeliveryUrl") ?: return@mapNotNull null
        val format = track.text("Codec")?.takeIf { it in setOf("srt", "subrip", "ass", "ssa", "vtt", "webvtt") }
            ?: return@mapNotNull null
        JellyfinSubtitle(jellyfinMediaUrl(base, url), index, track.text("DisplayTitle") ?: language.orEmpty(), language, format)
    }
    return JellyfinPlayback(direct, transcode, info.text("PlaySessionId"), sourceId, subtitles)
}

private fun jellyfinMediaUrl(base: HttpUrl, raw: String): String {
    val prefix = base.encodedPath.trimEnd('/')
    val serverRoot = base.newBuilder().encodedPath("$prefix/").build()
    val relative = if (raw.startsWith('/') && !raw.startsWith("//") &&
        (prefix.isEmpty() || !raw.startsWith("$prefix/"))) raw.drop(1) else raw
    val url = serverRoot.resolve(relative) ?: throw IOException("Invalid Jellyfin media URL")
    if (url.scheme != base.scheme || url.host != base.host || url.port != base.port ||
        url.username.isNotEmpty() || url.password.isNotEmpty() || !url.encodedPath.startsWith("$prefix/")) {
        throw IOException("Invalid Jellyfin media URL")
    }
    return url.newBuilder().fragment(null).apply {
        url.queryParameterNames.filter { it.lowercase() in credentialParameters }.forEach(::removeAllQueryParameters)
    }.build().toString()
}

private val credentialParameters = setOf("apikey", "api_key", "token", "access_token")

internal fun JSONObject.text(key: String): String? = optString(key).takeIf { !isNull(key) && it.isNotBlank() }

internal fun JSONObject.objects(key: String): List<JSONObject> = optJSONArray(key)?.let { values ->
    (0 until values.length()).mapNotNull(values::optJSONObject)
}.orEmpty()

/**
 * What OwnTV plays without the server's help. mpv opens almost any container and audio codec, so the
 * lists are wide; video stays limited to what the device decodes in hardware. Every subtitle format
 * is accepted inside the file: without an `Embed` rule Jellyfin burns an image subtitle (PGS, DVD,
 * DVB) into the picture, which rules out direct play for any film that defaults to one.
 */
internal fun jellyfinDeviceProfile(video: Set<String>, audio: Set<String>): JSONObject = JSONObject().apply {
    put("MaxStreamingBitrate", 140_000_000)
    put("MaxStaticBitrate", 140_000_000)
    put("DirectPlayProfiles", JSONArray().apply {
        if (video.isNotEmpty()) put(JSONObject().put("Type", "Video")
            .put("Container", "mkv,mp4,m4v,mov,ts,mpegts,m2ts,mpg,mpeg,vob,webm,avi,wmv,asf,flv,3gp,ogv")
            .put("VideoCodec", video.joinToString(",")).put("AudioCodec", audio.joinToString(",")))
        if (audio.isNotEmpty()) put(JSONObject().put("Type", "Audio")
            .put("Container", "mp3,m4a,m4b,aac,flac,ogg,oga,opus,wav,aiff,wma,mka,ape,wv").put("AudioCodec", audio.joinToString(",")))
    })
    put("TranscodingProfiles", JSONArray()
        .put(JSONObject().put("Type", "Video").put("Context", "Streaming").put("Protocol", "hls")
            .put("Container", "ts").put("VideoCodec", "h264").put("AudioCodec", "aac"))
        .put(JSONObject().put("Type", "Audio").put("Context", "Streaming").put("Protocol", "http")
            .put("Container", "mp3").put("AudioCodec", "mp3")))
    put("SubtitleProfiles", JSONArray().apply {
        for (format in listOf("srt", "ass", "ssa", "vtt")) {
            put(JSONObject().put("Format", format).put("Method", "External"))
        }
        for (format in listOf("srt", "subrip", "ass", "ssa", "vtt", "webvtt", "mov_text", "pgssub", "dvdsub", "dvbsub")) {
            put(JSONObject().put("Format", format).put("Method", "Embed"))
        }
    })
}
