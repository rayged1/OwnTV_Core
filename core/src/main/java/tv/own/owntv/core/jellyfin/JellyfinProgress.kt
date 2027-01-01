package tv.own.owntv.core.jellyfin

import android.content.Context
import androidx.core.content.edit
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import org.json.JSONObject
import tv.own.owntv.core.backup.UserDataResolver
import org.json.JSONArray
import tv.own.owntv.core.database.OwnTVDatabase
import tv.own.owntv.core.database.entity.PlaybackProgressEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.entity.WatchHistoryEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.settings.SettingsRepository

enum class JellyfinProgressKind { START, PROGRESS, STOP }

data class JellyfinProgressEvent(
    val kind: JellyfinProgressKind,
    val positionMs: Long,
    val playSessionId: String?,
    val mediaSourceId: String?,
    val transcode: Boolean,
    val paused: Boolean,
    val watched: Boolean,
    val at: Long = System.currentTimeMillis(),
    val offline: Boolean = false,
    val audio: Boolean = false,
    val profileId: Long? = null,
)

/**
 * This event with the time of [previous] when nothing was played in between. A paused title is reported
 * every few seconds, and the time decides which device's position wins: a fresh one each time would beat
 * the place reached meanwhile somewhere else.
 */
internal fun JellyfinProgressEvent.keepingTimeOf(previous: JellyfinProgressEvent): JellyfinProgressEvent =
    if (positionMs == previous.positionMs && watched == previous.watched) copy(at = previous.at) else this

class JellyfinProgress(
    context: Context,
    private val client: JellyfinClient,
    private val db: OwnTVDatabase,
    private val settings: SettingsRepository,
    private val resolver: UserDataResolver,
) {
    private val app = context.applicationContext
    private val pending = app.getSharedPreferences("jellyfin_pending_progress", Context.MODE_PRIVATE)
    private val music = app.getSharedPreferences("jellyfin_music_progress", Context.MODE_PRIVATE)
    private val reports = Channel<Report>(Channel.UNLIMITED)
    private val lock = Mutex()

    private data class Report(val sourceId: Long, val userId: String, val item: String, val event: JellyfinProgressEvent)

    /** The last event delivered; only the reports loop touches it. */
    private var last: Report? = null

    private val background = CoroutineScope(Dispatchers.IO + SupervisorJob())

    init {
        background.launch {
            for (report in reports) lock.withLock { deliver(report) }
        }
    }

    fun enqueue(source: SourceEntity, storedUri: String, event: JellyfinProgressEvent) {
        val item = jellyfinItemId(storedUri) ?: return
        val user = source.username ?: return
        reports.trySend(Report(source.id, user, item, event))
    }

    private suspend fun deliver(sent: Report) {
        val report = last?.takeIf { it.sourceId == sent.sourceId && it.userId == sent.userId && it.item == sent.item }
            ?.let { sent.copy(event = sent.event.keepingTimeOf(it.event)) } ?: sent
        last = report
        val source = sourceFor(report) ?: return
        if (report.event.audio && report.event.kind != JellyfinProgressKind.START) {
            rememberTrack(report)
        } else if (report.event.offline) {
            saveOfflineProgress(source, report)
        }
        try {
            if (report.event.offline) {
                client.reportOfflinePlayback(source, report.item, report.event)
            } else client.reportPlayback(source, report.item, report.event)
            val queued = pending.getString(key(report), null)?.let(::decode)
            if (queued != null && queued.event.at <= report.event.at) pending.edit(commit = true) { remove(key(report)) }
        } catch (_: IOException) {
            val old = pending.getString(key(report), null)?.let(::decode)
            if (old == null || report.event.at >= old.event.at) {
                pending.edit(commit = true) { putString(key(report), encode(report)) }
                schedule()
            }
        }
    }

    private suspend fun saveOfflineProgress(source: SourceEntity, report: Report) {
        val profile = report.event.profileId?.takeIf { it >= 0L && it in db.sourceDao().profileIdsForSource(source.id) } ?: return
        val local = db.movieDao().findByRemote(source.id, report.item)
        val episode = if (local == null) db.seriesDao().findEpisodeBySourceRemote(source.id, report.item) else null
        val id = local?.id ?: episode?.id ?: return
        val kind = if (local != null) MediaType.MOVIE else MediaType.EPISODE
        val at = report.event.at
        val duration = (local?.durationSecs ?: episode?.durationSecs ?: 0).toLong() * 1_000
        val length = if (report.event.watched) duration.coerceAtLeast(1L) else duration
        val position = if (report.event.watched) length else report.event.positionMs
        db.progressDao().insertIfAbsent(PlaybackProgressEntity(profileId = profile, mediaType = kind,
            itemId = id, positionMs = position, durationMs = length, updatedAt = at))
        db.progressDao().updateIfNewer(profile, kind, id, position, length, at)
        if (settings.savesHistory(profile, kind)) {
            // A queued report can be older than what is already here: insert, then only move forward.
            db.historyDao().insertIfAbsent(WatchHistoryEntity(profileId = profile, mediaType = kind, itemId = id, watchedAt = at))
            db.historyDao().bumpIfNewer(profile, kind, id, at)
        }
    }

    /**
     * Keeps the newest [MAX_MUSIC] tracks. Written with `apply`: a progress tick every 10 s must not
     * block on a disk write of the whole file, and losing the last tick in a crash costs seconds.
     */
    private fun rememberTrack(report: Report) {
        val old = music.getString(key(report), null)?.let(::decode)
        if (old != null && report.event.at < old.event.at) return
        val all = music.all
        music.edit {
            putString(key(report), encode(report))
            if (all.size >= MAX_MUSIC) {
                all.mapNotNull { (k, v) -> (v as? String)?.let(::decode)?.let { k to it.event.at } }
                    .filter { it.first != key(report) }
                    .sortedByDescending { it.second }.drop(MAX_MUSIC - 1).forEach { remove(it.first) }
            }
        }
    }

    fun musicPosition(source: SourceEntity, track: JellyfinMusicItem): Long {
        val entry = music.getString("${source.id}:${source.username}:${track.id}", null)?.let(::decode)?.event
        val remote = track.userData
        return if (entry != null && entry.at > (remote?.lastPlayedAt ?: 0)) {
            entry.positionMs.takeUnless { entry.watched } ?: 0L
        } else remote?.positionMs ?: 0L
    }

    fun recentlyPlayedMusic(source: SourceEntity): List<String> = music.all.values
        .mapNotNull { (it as? String)?.let(::decode) }.filter { it.sourceId == source.id && it.userId == source.username }
        .sortedByDescending { it.event.at }.take(60).map { it.item }

    internal suspend fun exportBackup(sourceIds: Set<Long>, resume: Boolean, history: Boolean): JSONObject = lock.withLock {
        fun rows(storage: android.content.SharedPreferences) = JSONArray().apply {
            storage.all.values.mapNotNull { (it as? String)?.let(::decode) }.filter { it.sourceId in sourceIds }.forEach { report ->
                val data = JSONObject(encode(report))
                if (!resume) data.put("position", 0L)
                put(data)
            }
        }
        JSONObject().apply {
            if (resume || history) put("music", rows(music))
            if (resume) put("pending", rows(pending))
        }
    }

    internal suspend fun restoreBackup(data: JSONObject, remap: Map<Long, Long>, sourceIds: Set<Long>, resume: Boolean, history: Boolean) {
        lock.withLock {
            suspend fun restore(array: JSONArray?, storage: android.content.SharedPreferences) {
                if (array == null) return
                for (i in 0 until array.length()) {
                    val report = array.optJSONObject(i)?.toString()?.let(::decode) ?: continue
                    val restored = report.copy(sourceId = remap[report.sourceId] ?: report.sourceId)
                    if (restored.sourceId !in sourceIds || sourceFor(restored) == null) continue
                    val old = storage.getString(key(restored), null)?.let(::decode)
                    if (old == null || restored.event.at > old.event.at) storage.edit(commit = true) { putString(key(restored), encode(restored)) }
                }
            }
            if (resume || history) restore(data.optJSONArray("music"), music)
            if (resume) {
                restore(data.optJSONArray("pending"), pending)
                if (pending.all.isNotEmpty()) schedule()
            }
        }
    }

    internal suspend fun flush(): Boolean = lock.withLock {
        var retry = false
        for ((key, raw) in pending.all) {
            val report = (raw as? String)?.let(::decode)
            val source = report?.let { sourceFor(it) }
            if (source != null) {
                try {
                    client.reportOfflinePlayback(source, report.item, report.event)
                } catch (e: IOException) {
                    if (e !is JellyfinClient.Failure || e.status !in listOf(401, 403, 404)) {
                        retry = true
                        continue
                    }
                }
            }
            pending.edit(commit = true) { remove(key) }
        }
        !retry
    }

    private fun schedule() {
        val work = OneTimeWorkRequestBuilder<JellyfinProgressWorker>()
            .setConstraints(tv.own.owntv.core.network.ConnectivityObserver.anyNetwork()).build()
        WorkManager.getInstance(app).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, work)
    }

    private suspend fun sourceFor(report: Report) = db.sourceDao().getById(report.sourceId)?.takeIf {
        it.type == SourceType.JELLYFIN && it.username == report.userId && !it.password.isNullOrBlank()
    }

    /** One item's server state, mapped onto this device's catalogue. */
    internal data class Pulled(val type: MediaType, val itemId: Long, val seriesId: Long?, val positionMs: Long,
                              val durationMs: Long, val at: Long)

    /**
     * Brings Jellyfin's resume points and watched marks into every profile linked to [source], with
     * the same rules as a local sync: the newer moment wins, a row is only moved forward, and a row
     * the user removed here after the server's moment stays removed. Kids profiles are left out —
     * the server account's viewing is not theirs. Only rows that actually move are written, in one
     * batch, so a sync of a large watched library costs a few reads once nothing has changed.
     */
    internal suspend fun pull(source: SourceEntity, movies: Boolean, episodes: Boolean) {
        val types = listOfNotNull("Movie".takeIf { movies }, "Episode".takeIf { episodes }).joinToString(",")
        if (types.isEmpty()) return
        val profiles = db.sourceDao().profileIdsForSource(source.id).filter { db.profileDao().getById(it)?.isKids == false }
        if (profiles.isEmpty()) return
        val items = (client.watchedItems(source, types, "IsPlayed") + client.watchedItems(source, types, "IsResumable"))
            .groupBy { it.id }.values.map { versions -> versions.maxBy { it.userData?.lastPlayedAt ?: 0L } }
            .filter { it.userData?.lastPlayedAt != null }
        apply(source, items, profiles, movies, episodes)
    }

    /**
     * Fetches the server's resume point and watched mark for one title as it is opened — a film, or
     * every episode of a show — so a film started in Jellyfin's own app offers Resume here without
     * waiting for the next sync. Anything that is not a Jellyfin title, or a server that does not
     * answer within a few seconds, leaves the local state as it is. Runs in the background; the
     * screens see the result through the progress they already observe.
     */
    fun refreshTitle(type: MediaType, itemId: Long) {
        background.launch { refreshTitleNow(type, itemId) }
    }

    private suspend fun refreshTitleNow(type: MediaType, itemId: Long) {
        val (sourceId, remoteId) = when (type) {
            MediaType.MOVIE -> db.movieDao().getById(itemId)?.let { it.sourceId to it.remoteId }
            MediaType.SERIES -> db.seriesDao().getSeriesById(itemId)?.let { it.sourceId to it.remoteId }
            else -> null
        } ?: return
        val source = db.sourceDao().getById(sourceId)?.takeIf { it.type == SourceType.JELLYFIN && !it.password.isNullOrBlank() } ?: return
        val remote = remoteId ?: return
        val profiles = db.sourceDao().profileIdsForSource(source.id).filter { db.profileDao().getById(it)?.isKids == false }
        if (profiles.isEmpty()) return
        val items = kotlinx.coroutines.withTimeoutOrNull(REFRESH_TIMEOUT_MS) {
            try {
                if (type == MediaType.MOVIE) client.itemsByIds(source, listOf(remote)) else client.showEpisodes(source, remote)
            } catch (_: IOException) { null }
        }?.filter { it.userData?.lastPlayedAt != null } ?: return
        lock.withLock { apply(source, items, profiles, movies = type == MediaType.MOVIE, episodes = type == MediaType.SERIES) }
    }

    private suspend fun apply(source: SourceEntity, items: List<JellyfinItem>, profiles: List<Long>, movies: Boolean, episodes: Boolean) {
        if (items.isEmpty()) return
        val ids = items.map { it.id }
        val movieIds = if (movies) ids.chunked(QUERY_CHUNK).flatMap { db.movieDao().findByRemoteIds(source.id, it) }
            .mapNotNull { m -> m.remoteId?.let { it to m.id } }.toMap() else emptyMap()
        val episodeRows = if (episodes) ids.chunked(QUERY_CHUNK).flatMap { db.seriesDao().findEpisodesBySourceRemoteIds(source.id, it) }
            .mapNotNull { e -> e.remoteId?.let { it to e } }.toMap() else emptyMap()
        val pulled = items.mapNotNull { item ->
            val data = requireNotNull(item.userData)
            val at = requireNotNull(data.lastPlayedAt)
            val length = (item.durationSecs?.toLong() ?: 0L) * 1_000L
            val watched = data.played && data.positionMs <= 0L
            val duration = if (watched) length.coerceAtLeast(1L) else length
            val position = if (watched) duration else data.positionMs
            if (item.type == "Movie") {
                movieIds[item.id]?.let { Pulled(MediaType.MOVIE, it, null, position, duration, at) }
            } else {
                episodeRows[item.id]?.let { Pulled(MediaType.EPISODE, it.id, it.seriesId, position, duration, at) }
            }
        }
        for (profile in profiles) pullInto(profile, pulled)
    }

    private suspend fun pullInto(profile: Long, pulled: List<Pulled>) {
        val storedProgress = buildMap {
            for (type in listOf(MediaType.MOVIE, MediaType.EPISODE)) {
                db.progressDao().getForProfileType(profile, type).forEach { put(type to it.itemId, it.updatedAt) }
            }
        }
        val storedHistory = buildMap {
            for (type in listOf(MediaType.MOVIE, MediaType.EPISODE, MediaType.SERIES)) {
                db.historyDao().watchedTimes(profile, type).forEach { put(type to it.itemId, it.at) }
            }
        }
        val (progress, history) = planPull(
            pulled, storedProgress, storedHistory, savesHistory = { settings.savesHistory(profile, it) },
        ) { kind, type, itemId, at ->
            val identity = resolver.identityOf(type, itemId)
            val deleted = identity?.let { db.tombstoneDao().deletedAt(profile, kind, resolver.canonicalIdentity(it)) }
            deleted != null && deleted >= at
        }
        if (progress.isEmpty() && history.isEmpty()) return
        db.useWriterConnection { connection ->
            connection.immediateTransaction {
                usePrepared(UPSERT_PROGRESS_SQL) { statement ->
                    for (p in progress) {
                        statement.bindLong(1, profile)
                        statement.bindText(2, p.type.name)
                        statement.bindLong(3, p.itemId)
                        statement.bindLong(4, p.positionMs)
                        statement.bindLong(5, p.durationMs)
                        statement.bindLong(6, p.at)
                        statement.step()
                        statement.reset()
                    }
                }
                usePrepared(UPSERT_HISTORY_SQL) { statement ->
                    for ((type, itemId, at) in history) {
                        statement.bindLong(1, profile)
                        statement.bindText(2, type.name)
                        statement.bindLong(3, itemId)
                        statement.bindLong(4, at)
                        statement.step()
                        statement.reset()
                    }
                }
            }
        }
    }

    private fun key(r: Report) = "${r.sourceId}:${r.userId}:${r.item}"

    private fun encode(r: Report) = JSONObject().put("source", r.sourceId).put("user", r.userId).put("item", r.item)
        .put("position", r.event.positionMs).put("at", r.event.at).put("watched", r.event.watched).put("audio", r.event.audio).toString()

    private fun decode(raw: String): Report? = runCatching {
        val json = JSONObject(raw)
        Report(json.getLong("source"), json.getString("user"), json.getString("item"),
            JellyfinProgressEvent(JellyfinProgressKind.STOP, json.getLong("position"), null, null,
                transcode = false, paused = false, watched = json.getBoolean("watched"), at = json.getLong("at"),
                audio = json.optBoolean("audio")))
    }.getOrNull()

    private companion object {
        const val WORK_NAME = "jellyfin-progress"
        const val QUERY_CHUNK = 500
        const val MAX_MUSIC = 200
        const val REFRESH_TIMEOUT_MS = 4_000L

        /** Insert, or move an existing row forward — never back (the `WHERE` is the whole rule). */
        const val UPSERT_PROGRESS_SQL =
            "INSERT INTO playback_progress (profileId, mediaType, itemId, positionMs, durationMs, updatedAt) " +
                "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(profileId, mediaType, itemId) DO UPDATE SET " +
                "positionMs = excluded.positionMs, durationMs = excluded.durationMs, updatedAt = excluded.updatedAt " +
                "WHERE excluded.updatedAt > playback_progress.updatedAt"
        const val UPSERT_HISTORY_SQL =
            "INSERT INTO watch_history (profileId, mediaType, itemId, watchedAt) VALUES (?, ?, ?, ?) " +
                "ON CONFLICT(profileId, mediaType, itemId) DO UPDATE SET watchedAt = excluded.watchedAt " +
                "WHERE excluded.watchedAt > watch_history.watchedAt"
    }
}

/**
 * What one profile takes from the server: a resume point or a watched mark only when the
 * server's is newer than the stored one and nothing deleted it on this device since. The
 * show's own history row carries its newest episode, once.
 */
internal suspend fun planPull(
    pulled: List<JellyfinProgress.Pulled>,
    storedProgress: Map<Pair<MediaType, Long>, Long>,
    storedHistory: Map<Pair<MediaType, Long>, Long>,
    savesHistory: suspend (MediaType) -> Boolean,
    deletedSince: suspend (kind: String, type: MediaType, itemId: Long, at: Long) -> Boolean,
): Pair<List<JellyfinProgress.Pulled>, List<Triple<MediaType, Long, Long>>> {
    val progress = pulled.filter { p ->
        p.at > (storedProgress[p.type to p.itemId] ?: Long.MIN_VALUE) && !deletedSince("prog", p.type, p.itemId, p.at)
    }
    val history = mutableListOf<Triple<MediaType, Long, Long>>()
    val historyRows = pulled.filter { savesHistory(it.type) }
    for (p in historyRows) {
        if (p.at > (storedHistory[p.type to p.itemId] ?: Long.MIN_VALUE) && !deletedSince("his", p.type, p.itemId, p.at)) {
            history += Triple(p.type, p.itemId, p.at)
        }
    }
    if (savesHistory(MediaType.SERIES)) {
        historyRows.filter { it.seriesId != null }.groupBy { requireNotNull(it.seriesId) }.forEach { (show, rows) ->
            val at = rows.maxOf { it.at }
            if (at > (storedHistory[MediaType.SERIES to show] ?: Long.MIN_VALUE) &&
                !deletedSince("his", MediaType.SERIES, show, at)) history += Triple(MediaType.SERIES, show, at)
        }
    }
    return progress to history
}

class JellyfinProgressWorker(context: Context, params: WorkerParameters, private val progress: JellyfinProgress) :
    CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = if (progress.flush()) Result.success() else Result.retry()
}
