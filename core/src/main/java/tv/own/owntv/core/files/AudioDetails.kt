package tv.own.owntv.core.files

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.os.SystemClock
import android.util.LruCache
import androidx.core.graphics.get
import androidx.core.graphics.scale
import androidx.core.net.toUri
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

data class AudioTags(
    val title: String?,
    val artist: String?,
    val album: String?,
    val durationMs: Long?,
    val artwork: Bitmap?,
)

object AudioDetails {
    private const val MAX_IMAGE = 8 * 1024 * 1024
    private const val MAX_TEXT = 256 * 1024
    private val userAgent: String
        get() = "OwnTV/${tv.own.owntv.core.CoreBuildInfo.versionName.ifBlank { "1.0" }} (https://owntv.me/)"
    private val releases = LruCache<Pair<String, String>, List<String>>(32)
    private val images = LruCache<Pair<String, String>, Bitmap>(8)
    private val lyrics = LruCache<LyricsKey, AudioLyrics>(32)
    private val local = LruCache<LocalFile, AudioTags>(12)
    private val lyricGate = RequestGate(700)
    private val musicGate = RequestGate(1_000)
    private val coverGate = RequestGate(1_000)

    suspend fun tags(context: Context, file: LocalFile): AudioTags = withContext(Dispatchers.IO) {
        // A server file is not opened just to show a row: that is a network read per tile.
        if (file.remote) return@withContext AudioTags(null, null, null, file.durationMs, null)
        local.get(file)?.let { return@withContext it }
        val tags = runCatching {
            val reader = MediaMetadataRetriever()
            try {
                if (file.location.startsWith('/')) reader.setDataSource(file.location)
                else reader.setDataSource(context, file.location.toUri())
                AudioTags(
                    reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.takeIf(String::isNotBlank),
                    reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.takeIf(String::isNotBlank),
                    reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)?.takeIf(String::isNotBlank),
                    reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull(),
                    reader.embeddedPicture?.takeIf { it.size <= MAX_IMAGE }?.let(::image),
                )
            } finally {
                reader.release()
            }
        }.getOrElse { AudioTags(null, null, null, null, null) }
        local.put(file, tags)
        tags
    }

    /** [http] is the app's shared client, so online lookups follow the user's proxy and DNS. */
    suspend fun artwork(context: Context, tags: AudioTags, sidecar: String?, online: Boolean, http: OkHttpClient): Bitmap? =
        withContext(Dispatchers.IO) {
            tags.artwork ?: sidecar?.let { read(context, it, MAX_IMAGE)?.let(::image) }
                ?: if (online) onlineCover(tags, http) else null
        }

    suspend fun lyrics(
        context: Context, file: LocalFile, tags: AudioTags, sidecar: String?, online: Boolean, http: OkHttpClient,
    ): AudioLyrics? = withContext(Dispatchers.IO) {
        sidecar?.let { read(context, it, MAX_TEXT) }?.let { AudioLyrics.parse(it.toString(Charsets.UTF_8), LyricsSource.FILE) }
            ?: prefix(context, file.location)?.let(EmbeddedLyrics::read)
            ?: if (online) onlineLyrics(file.title, tags, http) else null
    }

    fun accent(bitmap: Bitmap?): Int? {
        bitmap ?: return null
        val scale = bitmap.scale(16, 16)
        val buckets = IntArray(512)
        val weights = FloatArray(512)
        val hsv = FloatArray(3)
        for (y in 0 until scale.height) for (x in 0 until scale.width) {
            val pixel = scale[x, y]
            Color.colorToHSV(pixel, hsv)
            if (Color.alpha(pixel) < 128 || hsv[1] < 0.18f || hsv[2] < 0.26f) continue
            val key = (Color.red(pixel) / 32 * 8 + Color.green(pixel) / 32) * 8 + Color.blue(pixel) / 32
            // Pick a well-lit colour from the cover. Dark shades already dominate the blurred
            // backdrop and can disappear when reused for the controls and small labels.
            val brightness = hsv[2] * hsv[2]
            val weight = hsv[1] * brightness * brightness
            weights[key] += weight
            if (buckets[key] == 0 || luminance(pixel) > luminance(buckets[key])) buckets[key] = pixel
        }
        if (scale !== bitmap) scale.recycle()
        val key = weights.indices.maxBy { weights[it] }
        if (weights[key] == 0f) return null
        Color.colorToHSV(buckets[key], hsv)
        hsv[1] = hsv[1].coerceIn(0.55f, 0.90f)
        hsv[2] = hsv[2].coerceAtLeast(0.76f)
        return Color.HSVToColor(hsv)
    }

    private fun luminance(color: Int): Float =
        0.213f * Color.red(color) + 0.715f * Color.green(color) + 0.072f * Color.blue(color)

    private data class LyricsKey(val artist: String, val title: String, val album: String?, val seconds: Long?)

    suspend fun onlineLyrics(title: String, tags: AudioTags, http: OkHttpClient): AudioLyrics? {
        val artist = tags.artist ?: return null
        val key = LyricsKey(artist, tags.title ?: title, tags.album, tags.durationMs?.let { (it + 500) / 1_000 })
        lyrics.get(key)?.let { return it }
        val url = "https://lrclib.net/api/get".toHttpUrl().newBuilder()
            .addQueryParameter("artist_name", key.artist)
            .addQueryParameter("track_name", key.title)
            .apply {
                key.album?.let { addQueryParameter("album_name", it) }
                key.seconds?.let { addQueryParameter("duration", it.toString()) }
            }.build()
        return lyricGate.call(http, url.toString(), MAX_TEXT)?.let { bytes ->
            runCatching {
                val json = JSONObject(bytes.toString(Charsets.UTF_8))
                sequenceOf("syncedLyrics", "plainLyrics").filterNot(json::isNull)
                    .firstNotNullOfOrNull { AudioLyrics.parse(json.optString(it), LyricsSource.LRCLIB) }
            }.getOrNull()
        }?.also { lyrics.put(key, it) }
    }

    private suspend fun onlineCover(tags: AudioTags, http: OkHttpClient): Bitmap? {
        val artist = tags.artist ?: return null
        val album = tags.album ?: return null
        val key = artist to album
        images.get(key)?.let { return it }

        val ids = releases.get(key) ?: run {
            val url = "https://musicbrainz.org/ws/2/release".toHttpUrl().newBuilder()
                .addQueryParameter("query", "release:\"${lucene(album)}\" AND artist:\"${lucene(artist)}\"")
                .addQueryParameter("fmt", "json").addQueryParameter("limit", "3").build()
            val response = musicGate.call(http, url.toString(), MAX_TEXT) ?: return null
            val found = runCatching {
                val items = JSONObject(response.toString(Charsets.UTF_8)).getJSONArray("releases")
                List(items.length()) { items.getJSONObject(it) }.filter { it.optInt("score") >= 90 }
                    .map { it.getString("id") }.filter { UUID.matches(it) }
            }.getOrDefault(emptyList())
            releases.put(key, found)
            found
        }
        for (id in ids) {
            val result = coverGate.call(http, "https://coverartarchive.org/release/$id/front-500", MAX_IMAGE)?.let(::image)
            if (result != null) {
                images.put(key, result)
                return result
            }
        }
        return null
    }

    private fun lucene(value: String) = value.replace("\\", "\\\\").replace("\"", "\\\"")

    private val UUID = Regex("[0-9a-fA-F-]{36}")

    private class RequestGate(private val intervalMs: Long) {
        private val mutex = Mutex()
        private var next = 0L
        private var backoffUntil = 0L
        suspend fun call(http: OkHttpClient, url: String, limit: Int): ByteArray? = mutex.withLock {
            if (SystemClock.elapsedRealtime() < backoffUntil) return@withLock null
            delay((next - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            next = SystemClock.elapsedRealtime() + intervalMs
            try {
                val client = http.newBuilder().callTimeout(10, TimeUnit.SECONDS).build()
                client.newCall(Request.Builder().url(url).header("User-Agent", userAgent).build()).execute().use {
                    if (it.code == 429 || it.code == 503) {
                        val retry = it.header("Retry-After")
                        val waitMs = retry?.toLongOrNull()?.coerceIn(0, 86_400)?.times(1_000)
                            ?: retry?.let { date ->
                                runCatching {
                                    SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", Locale.US)
                                        .parse(date)?.time?.minus(System.currentTimeMillis())
                                }.getOrNull()
                            } ?: 60_000
                        backoffUntil = SystemClock.elapsedRealtime() + waitMs.coerceIn(0, 86_400_000)
                    }
                    if (it.isSuccessful) it.body.byteStream().bounded(limit) else null
                }
            } catch (_: IOException) {
                null
            }
        }
    }

    private fun image(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().also { it.inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options()
        while (maxOf(bounds.outHeight, bounds.outWidth) / maxOf(options.inSampleSize, 1) > 720) {
            options.inSampleSize = maxOf(1, options.inSampleSize) * 2
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    private fun open(context: Context, location: String): InputStream? =
        if (location.startsWith('/')) File(location).inputStream()
        else context.contentResolver.openInputStream(location.toUri())

    private fun read(context: Context, location: String, limit: Int): ByteArray? =
        runCatching { open(context, location)?.use { it.bounded(limit) } }.getOrNull()

    private fun prefix(context: Context, location: String): ByteArray? =
        runCatching { open(context, location)?.use { it.readPrefix(1024 * 1024) } }.getOrNull()

    private fun InputStream.readPrefix(limit: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (output.size() < limit) {
            val count = read(buffer, 0, minOf(buffer.size, limit - output.size()))
            if (count <= 0) break
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun InputStream.bounded(limit: Int): ByteArray? = readPrefix(limit + 1).takeIf { it.size <= limit }
}
