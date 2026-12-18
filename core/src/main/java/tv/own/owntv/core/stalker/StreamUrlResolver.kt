package tv.own.owntv.core.stalker

import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.SourceType

/**
 * Turns a stored item URL into a playable URL at play time. M3U/Xtream already store a
 * final URL, so they pass through unchanged. Stalker stores the portal `cmd` (not playable) — this
 * resolves it via `create_link` every call (Stalker links are short-lived, so never cache), with a
 * one-shot token re-handshake on expiry. Keep the stored `cmd` as the item's identity everywhere;
 * only the value handed to the player engine comes from here.
 *
 * **Live URL expiry:** a Stalker resolved URL dies after ~2-4h, so the playback
 * engines' auto-reconnect must NOT replay the dead URL for Stalker. Instead they call back into a
 * [ReconnectUrlProvider] (installed by `LiveViewModel` only for a Stalker source) to mint a fresh
 * URL before retrying. M3U/Xtream have no provider → the engines replay their stored URL as before.
 */
class StreamUrlResolver(
    private val stalkerAuth: StalkerAuthManager,
    private val stalkerClient: StalkerClient,
    /** Waits between the retries of a throttled call ([retryThrottled]); a test passes its own. */
    private val throttleWait: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
) {
    /** True when this source needs play-time resolution (so callers can skip the work entirely). */
    fun needsResolve(source: SourceEntity?): Boolean = source?.type == SourceType.STALKER

    /**
     * Resolve [storedUrl] to a playable URL. For Stalker this is a fresh `create_link`; for anything
     * else it returns [storedUrl] untouched. Throws on a portal/auth failure so the caller can show
     * an error instead of handing a dead URL to the engine.
     *
     * Every call is a FRESH resolve (never cached) — this is what the engines' reconnect paths call
     * ("resolve fresh"). For direct-play portals the fresh URL equals the stored one
     * (their embedded token is static); for placeholder-cmd portals it's a brand-new `create_link`.
     */
    suspend fun resolve(
        source: SourceEntity,
        storedUrl: String,
        vod: Boolean = false,
        episode: Int? = null,
        /** A film's portal id: its file is looked up first, as a MAG box does (see [filmFileCmd]). */
        movieId: String? = null,
    ): String {
        if (source.type != SourceType.STALKER) return storedUrl
        StalkerClient.parseVodEpisodeRef(storedUrl)?.let { return resolveVodEpisode(source, it, episode) }
        // Many portals embed the full playable URL right in the channel cmd — play it as-is. Only a
        // placeholder cmd (localhost / no query) needs create_link (which on the former kind blanks
        // the stream id → HTTP 405). Series episodes are the exception: the season cmd is shared by
        // every episode, so it always goes through create_link to mint the episode's URL (series=<ep>).
        val direct = StalkerClient.stripCmdPrefix(storedUrl)
        if (episode == null && StalkerClient.isDirectPlayUrl(direct)) return direct
        val mac = source.mac?.let { StalkerClient.canonicalizeMac(it) } ?: return direct
        val creds = source.stalkerCredentials(mac)
        val film = vod && episode == null && !movieId.isNullOrBlank()
        return stalkerAuth.withAuthRetry(creds) { session ->
            val cmd = if (film) filmFileCmd(source.id, session, mac, creds.userAgent, movieId) ?: storedUrl else storedUrl
            retryThrottled {
                stalkerClient.createLink(
                    session.apiBase, mac, session.token, creds.userAgent, cmd,
                    type = if (vod) "vod" else "itv", episode = episode,
                )
            }
        }
    }

    /**
     * Run a play-time portal call again when the portal answers HTTP 429. A portal that rate-limits
     * counts the catalogue sync's page requests against the same budget, so the one request that
     * starts playback is refused while a sync or backfill is running — and without this the film's
     * file lookup fell back to the catalogue cmd and an episode failed outright. The viewer pressing
     * Play outranks the sync: wait [THROTTLE_RETRY_MS] × attempt (or the portal's longer
     * `Retry-After`, up to [THROTTLE_MAX_WAIT_MS]) and ask again, [THROTTLE_ATTEMPTS] times in all.
     * Any other failure, and the last 429, is thrown to the caller as before.
     */
    private suspend fun <T> retryThrottled(call: suspend () -> T): T {
        var attempt = 1
        while (true) {
            try {
                return call()
            } catch (e: StalkerClient.StalkerHttpException) {
                if (e.code != HTTP_TOO_MANY_REQUESTS || attempt >= THROTTLE_ATTEMPTS) throw e
                throttleWait(maxOf(e.retryAfterMs ?: 0L, THROTTLE_RETRY_MS * attempt).coerceAtMost(THROTTLE_MAX_WAIT_MS))
                attempt++
            }
        }
    }

    /**
     * The film's first file, `/media/file_<id>.mpg` — what a MAG box links instead of the catalogue
     * cmd. Some portals never answer `create_link` for the catalogue cmd of a film that has files
     * (a 20 s timeout and nothing on screen), while others accept either. Null when the portal lists
     * none or the lookup fails for any reason but the session, so the catalogue cmd is tried as before.
     *
     * A portal that answers with other titles instead of files ([StalkerClient.VodFileLookup.listsOtherTitles])
     * does so for every film, and each lookup costs it seconds, so it is not asked again for that
     * source until the app restarts.
     */
    private suspend fun filmFileCmd(sourceId: Long, session: StalkerSession, mac: String, userAgent: String?, movieId: String): String? {
        if (sourceId in sourcesWithoutFileLists) return null
        return try {
            val lookup = retryThrottled {
                stalkerClient.getVodEpisodeFileCmd(session.apiBase, mac, session.token, userAgent, movieId, seasonId = "0", episodeId = "0")
            }
            if (lookup.listsOtherTitles) {
                android.util.Log.i(TAG, "film file lookup lists other titles sourceId=$sourceId — linking catalogue cmds from now on")
                sourcesWithoutFileLists += sourceId
            }
            lookup.cmd
        } catch (e: StalkerClient.StalkerAuthException) {
            throw e
        } catch (e: java.io.IOException) {
            android.util.Log.w(TAG, "film file lookup failed movieId=$movieId — linking the catalogue cmd", e)
            null
        }
    }

    /** Sources whose film file lookup answers with other titles (see [filmFileCmd]). */
    private val sourcesWithoutFileLists: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * An episode of a show from the film catalogue's three-level tree: list the episode's files for
     * its cmd, then `create_link` it with the episode number as `series=<episode>`, as a MAG box
     * does. Some portals pick the episode by that number alone and ignore which file the cmd names:
     * without it they link another episode's stream, which the stream server answers with HTTP 404.
     */
    private suspend fun resolveVodEpisode(source: SourceEntity, ref: StalkerClient.VodEpisodeRef, episode: Int?): String {
        val mac = source.mac?.let { StalkerClient.canonicalizeMac(it) }
            ?: throw java.io.IOException("Stalker source ${source.id} has no valid MAC")
        val creds = source.stalkerCredentials(mac)
        return stalkerAuth.withAuthRetry(creds) { session ->
            val cmd = retryThrottled {
                stalkerClient.getVodEpisodeFileCmd(
                    session.apiBase, mac, session.token, creds.userAgent, ref.movieId, ref.seasonId, ref.episodeId,
                ).cmd
            } ?: throw java.io.IOException("Portal listed no file for episode ${ref.episodeId}")
            retryThrottled {
                stalkerClient.createLink(session.apiBase, mac, session.token, creds.userAgent, cmd, type = "vod", episode = episode)
            }
        }
    }

    /**
     * Mint a playable archive URL for a past programme on a catch-up channel.
     *
     * The archive cmd is `auto /media/<programme>_<channel>.mpg`, and **the first half is the
     * portal's own programme id**, which only the portal's guide table knows. So this asks for the
     * day's guide ([StalkerClient.getArchiveDay]), finds the row covering [startMs], and sends that
     * row's id. Like [resolve], every call is fresh — archive URLs are as short-lived as live ones.
     *
     * Until 1.0.43 the id was synthesized as `<channel>_<start unix>_<duration s>`, which no portal
     * can resolve: a Ministra facade splits the filename on `_`, looks up `(programme, channel)`,
     * finds nothing and returns an empty 200. Catch-up was dead on every such portal, silently.
     *
     * When the guide table yields nothing — a portal that does not serve it, or a day it has no rows
     * for — the legacy cmd is still tried, because that is the shape genuine Ministra accepts and it
     * costs one request to keep those portals working.
     *
     * Throws on portal/auth failure — callers show an error/no-op.
     */
    suspend fun resolveCatchup(source: SourceEntity, channelRemoteId: String, startMs: Long, endMs: Long): String {
        require(source.type == SourceType.STALKER) { "resolveCatchup is Stalker-only" }
        val mac = source.mac?.let { StalkerClient.canonicalizeMac(it) }
            ?: throw java.io.IOException("Stalker source ${source.id} has no valid MAC")
        val creds = source.stalkerCredentials(mac)
        return stalkerAuth.withAuthRetry(creds) { session ->
            val programmeId = runCatching {
                archiveProgrammeId(session.apiBase, mac, session.token, creds.userAgent, channelRemoteId, startMs)
            }.onFailure {
                android.util.Log.w(TAG, "archive guide lookup failed ch=$channelRemoteId", it)
            }.getOrNull()
            val cmd = if (programmeId != null) {
                "auto /media/$programmeId.mpg"
            } else {
                val durationS = ((endMs - startMs) / 1000).coerceAtLeast(60)
                android.util.Log.w(TAG, "no archive programme id for ch=$channelRemoteId — trying the legacy cmd")
                "auto /media/${channelRemoteId}_${startMs / 1000}_$durationS.mpg"
            }
            stalkerClient.createLink(session.apiBase, mac, session.token, creds.userAgent, cmd, type = "tv_archive")
        }
    }

    /**
     * The portal's id for the programme airing at [startMs] on [channelRemoteId], or null if its guide
     * has no such row.
     *
     * The table is per calendar day and paged, and the pages run in time order, so this **binary
     * searches** them rather than reading the day from the beginning. That matters: a busy channel
     * lists eighty programmes a day over eight pages, and an evening programme sat on the last one —
     * eight round trips before playback could even be requested. Four at the very worst now, usually
     * two or three, and it no longer gets slower as the day goes on.
     *
     * The day is [startMs]'s own, in the device timezone — the one this client tells the portal it is
     * in, so the day boundary agrees with the portal's. A row covering the instant wins; failing that
     * the nearest start within [MATCH_TOLERANCE_MS] does, because our guide comes from XMLTV and the
     * portal's own listings routinely differ by a minute or two on the same programme.
     */
    private suspend fun archiveProgrammeId(
        apiBase: String, mac: String, token: String, userAgent: String?, channelRemoteId: String, startMs: Long,
    ): String? {
        val date = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            .apply { timeZone = java.util.TimeZone.getDefault() }
            .format(java.util.Date(startMs))

        suspend fun pageAt(page: Int) =
            stalkerClient.getArchiveDay(apiBase, mac, token, userAgent, channelRemoteId, date, page)

        var nearest: StalkerClient.ArchiveEntry? = null
        fun consider(items: List<StalkerClient.ArchiveEntry>) {
            items.minByOrNull { kotlin.math.abs(it.startMs - startMs) }?.let { best ->
                val soFar = nearest
                if (soFar == null || kotlin.math.abs(best.startMs - startMs) < kotlin.math.abs(soFar.startMs - startMs)) {
                    nearest = best
                }
            }
        }
        fun covering(items: List<StalkerClient.ArchiveEntry>) =
            items.firstOrNull { startMs >= it.startMs && startMs < it.stopMs }

        // The first page is also the probe that reveals how many there are.
        val first = pageAt(1)
        if (first.items.isEmpty()) return null
        covering(first.items)?.let { return it.id }
        consider(first.items)

        val perPage = first.maxPageItems.takeIf { it > 0 } ?: first.items.size
        val pages = ((first.totalItems + perPage - 1) / perPage).coerceAtMost(MAX_GUIDE_PAGES)
        var low = 2
        var high = pages
        while (low <= high) {
            val mid = (low + high) / 2
            val result = pageAt(mid)
            if (result.items.isEmpty()) break
            covering(result.items)?.let { return it.id }
            consider(result.items)
            // Pages are chronological and do not overlap, so one page's bounds say which half to keep.
            when {
                startMs < result.items.first().startMs -> high = mid - 1
                startMs >= result.items.last().stopMs -> low = mid + 1
                // Inside the page's span but in a gap between two of its programmes — no other page can
                // hold it, so the nearest row is the best answer there will be.
                else -> break
            }
        }
        return nearest?.takeIf { kotlin.math.abs(it.startMs - startMs) <= MATCH_TOLERANCE_MS }?.id
    }

    private companion object {
        const val TAG = "StreamUrlResolver"

        /** A day of guide is a handful of pages; the cap only stops a portal that miscounts its totals. */
        const val MAX_GUIDE_PAGES = 12

        /** How far a portal listing may sit from our XMLTV start and still be the same programme. */
        const val MATCH_TOLERANCE_MS = 15 * 60 * 1000L

        const val HTTP_TOO_MANY_REQUESTS = 429

        /** Attempts at a throttled play-time call: the first one and three more. */
        const val THROTTLE_ATTEMPTS = 4

        /** The wait before the first repeat; the second and third wait two and three times as long. */
        const val THROTTLE_RETRY_MS = 1_000L

        /** The longest one wait, whatever `Retry-After` says: somebody is looking at a spinner. */
        const val THROTTLE_MAX_WAIT_MS = 5_000L
    }

    /**
     * The channel's now/next programmes via the portal's per-channel `get_short_epg`
     * (the Stalker counterpart of Xtream's short-EPG fallback in `LiveViewModel.loadEpg`). Throws on
     * portal/auth failure — the caller treats that as "no guide data".
     */
    suspend fun shortEpg(source: SourceEntity, channelRemoteId: String, size: Int = 8): List<StalkerClient.ShortEpgEntry> {
        require(source.type == SourceType.STALKER) { "shortEpg is Stalker-only" }
        val mac = source.mac?.let { StalkerClient.canonicalizeMac(it) }
            ?: throw java.io.IOException("Stalker source ${source.id} has no valid MAC")
        val creds = source.stalkerCredentials(mac)
        return stalkerAuth.withAuthRetry(creds) { session ->
            stalkerClient.getShortEpg(session.apiBase, mac, session.token, creds.userAgent, channelRemoteId, size)
        }
    }
}

/**
 * Installed on a playback engine when the current item's URL can't simply be replayed on reconnect
 * (Stalker — live, and VOD, whose `create_link` URL expires in a couple of hours,
 * comfortably inside a film). Before retrying, the engine awaits [freshUrl]; a null return means
 * "replay the stored URL as-is" (also the default when no provider is set — i.e. M3U/Xtream, whose
 * URLs are stable forever).
 *
 * Engines call this on their MAIN scope (ExoPlayer is single-threaded; mpv dispatches to main) and
 * treat the returned value as the URL to (re)load. A throw means resolution failed — the engine
 * surfaces its normal reconnect-exhausted / error state.
 */
fun interface ReconnectUrlProvider {
    /** Return a fresh playable URL, or null to replay the current (non-expiring) URL as-is. */
    suspend fun freshUrl(): String?
}
