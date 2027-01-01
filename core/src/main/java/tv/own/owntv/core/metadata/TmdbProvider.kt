package tv.own.owntv.core.metadata

import android.util.Log
import org.json.JSONObject
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.settings.SettingsRepository
import java.net.URLEncoder

/**
 * TMDB-backed [MetadataProvider]. All three access tiers run through this one class: [fetch] picks the
 * base URL and the key from the current [MetadataConfig], so search/details calls are tier-agnostic.
 *
 * Only small JSON calls go through here. Images load directly from image.tmdb.org (no key), never via the
 * provider, so a proxy/Worker never sees heavy image traffic.
 */
class TmdbProvider(
    private val http: HttpClient,
    private val settings: SettingsRepository,
    private val routes: TmdbRoutes,
) : MetadataProvider {

    private suspend fun language(): String = settings.metadataConfig().resolvedLanguage

    override suspend fun canLoadExtraRows(): Boolean =
        settings.metadataConfig().tier != MetadataConfig.Tier.BUILT_IN || routes.isDirect()

    /**
     * Every TMDB call goes through here, so no endpoint added later can get around the limits of the
     * built-in service ([TmdbRoutes]). Precedence: self-host URL > user key > built-in service.
     *
     * Returns null both when an allowance is spent and when the request fails. That is deliberate:
     * callers already treat null as a transport failure and skip negative-caching, so a refused call
     * behaves exactly like being offline — provider data still shows, and nothing is poisoned for the
     * next 7 days. A user's own key or server is never metered.
     */
    private suspend fun fetch(label: String, allowWorker: Boolean = true, url: (baseUrl: String, apiKey: String?) -> String): String? {
        val cfg = settings.metadataConfig()
        val own = when (cfg.tier) {
            MetadataConfig.Tier.SELF_HOST -> url(cfg.customServerUrl.trimEnd('/'), null)
            MetadataConfig.Tier.OWN_KEY -> url(TMDB_DIRECT_BASE, cfg.tmdbApiKey.trim())
            MetadataConfig.Tier.BUILT_IN -> return routes.fetch(label, allowWorker, url)
        }
        return runCatching { http.getText(own) }
            .onFailure { Log.w(TAG, "TMDB $label failed: ${it.message}") }
            .getOrNull()
    }

    /** `&language=<code>`, or "" when no language is configured (TMDB falls back to en-US). */
    private fun langParam(language: String): String =
        if (language.isBlank()) "" else "&language=" + enc(language)

    override suspend fun trendingPage(type: MetadataType, page: Int, allowWorker: Boolean): TrendingFeedPage? {
        require(type == MetadataType.MOVIE || type == MetadataType.TV)
        require(page > 0)
        val language = language()
        val body = fetch("Trending type=$type page=$page", allowWorker) { base, key -> buildTrendingUrl(base, key, language, type, page) } ?: return null
        return TmdbTrendingParser.parsePage(type, page, body).also {
            if (it == null) Log.w(TAG, "TMDB Trending parse failed type=$type page=$page")
        }
    }

    override suspend fun listPage(list: TmdbList, type: MetadataType, page: Int): TrendingFeedPage? {
        require(type == MetadataType.MOVIE || type == MetadataType.TV)
        require(page > 0)
        val language = language()
        val path = if (type == MetadataType.TV) list.tvPath else list.moviePath
        val body = fetch("list=${list.feed} type=$type page=$page", allowWorker = false) { base, key ->
            buildFeedUrl(base, key, language, path, page)
        } ?: return null
        return TmdbTrendingParser.parsePage(type, page, body)
    }

    override suspend fun searchMovie(title: String, year: Int?, includeAdult: Boolean): List<MetadataSearchResult>? =
        search(MetadataType.MOVIE, title, year, includeAdult)

    override suspend fun searchTv(title: String, year: Int?, includeAdult: Boolean): List<MetadataSearchResult>? =
        search(MetadataType.TV, title, year, includeAdult)

    private suspend fun search(type: MetadataType, title: String, year: Int?, includeAdult: Boolean): List<MetadataSearchResult>? {
        val query = title.trim()
        if (query.isEmpty()) return emptyList()
        val language = language()
        val path = if (type == MetadataType.TV) "/3/search/tv" else "/3/search/movie"
        val yearParam = when {
            year == null -> ""
            type == MetadataType.TV -> "&first_air_date_year=$year"
            else -> "&year=$year"
        }
        fun url(base: String, key: String?) = buildString {
            append(base).append(path)
            append("?query=").append(enc(query))
            append(yearParam)
            append("&include_adult=").append(includeAdult)
            append(langParam(language))
            key?.takeIf { it.isNotBlank() }?.let { append("&api_key=").append(enc(it)) }
        }
        // Transport failure (network down, HTTP 429 rate limit, proxy error) → null, NOT empty:
        // an empty list means "TMDB said no results" and gets negative-cached for 7 days upstream.
        val json = fetch("search type=$type", url = ::url) ?: return null

        return parseResults(type, json, includeAdult)
    }

    override suspend fun movieDetails(tmdbId: Int): MovieDetails? {
        if (tmdbId <= 0) return null
        val language = language()
        val json = fetch("movie details id=$tmdbId") { base, key -> buildDetailsUrl(base, key, language, MetadataType.MOVIE, tmdbId) } ?: return null
        return runCatching { parseMovieDetails(json, language.substringBefore('-')) }.getOrNull()
    }

    override suspend fun tvDetails(tmdbId: Int): MovieDetails? {
        if (tmdbId <= 0) return null
        val language = language()
        val json = fetch("tv details id=$tmdbId") { base, key -> buildDetailsUrl(base, key, language, MetadataType.TV, tmdbId) } ?: return null
        return runCatching { parseTvDetails(json, language.substringBefore('-')) }.getOrNull()
    }

    override suspend fun tvSeasonBundle(tvId: Int, seasons: List<Int>): List<SeasonEpisode>? {
        if (tvId <= 0 || seasons.isEmpty()) return null
        val language = language()
        // TMDB rejects the WHOLE request with status_code 27 past 20 appended parts, so this must clamp
        // rather than rely on the server to trim. Verified against the Worker: 20 parts pass, 21 fails.
        val wanted = seasons.distinct().sorted().take(MAX_BUNDLED_SEASONS)
        fun url(base: String, key: String?) = buildString {
            append(base).append("/3/tv/").append(tvId)
            append("?append_to_response=").append(wanted.joinToString(",") { "season/$it" })
            append(langParam(language))
            key?.takeIf { it.isNotBlank() }?.let { append("&api_key=").append(enc(it)) }
        }
        val json = fetch("season bundle tv=$tvId seasons=${wanted.firstOrNull()}..${wanted.lastOrNull()}", url = ::url)
            ?: return null
        return runCatching {
            val root = JSONObject(json)
            val out = mutableListOf<SeasonEpisode>()
            for (season in wanted) {
                // Absent = that season does not exist. Not an error, and not worth logging per show.
                val episodes = root.optJSONObject("season/$season")?.optJSONArray("episodes") ?: continue
                for (i in 0 until episodes.length()) {
                    val o = episodes.optJSONObject(i) ?: continue
                    val number = o.optInt("episode_number", -1)
                    if (number < 0) continue
                    // season_number is echoed per episode; trust it over the key for specials ordering.
                    out += SeasonEpisode(o.optInt("season_number", season), number, parseEpisode(o))
                }
            }
            out.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    /** Shared by the single-episode endpoint and the bundled season payload — identical field shapes. */
    private fun parseEpisode(o: JSONObject): EpisodeDetails =
        EpisodeDetails(
            name = o.optString("name").takeIf { it.isNotBlank() },
            overview = o.optString("overview").takeIf { it.isNotBlank() },
            stillPath = o.optString("still_path").takeIf { it.isNotBlank() && it != "null" },
            airDate = o.optString("air_date").takeIf { it.isNotBlank() && it != "null" },
            rating = o.optDouble("vote_average", 0.0).takeIf { it > 0.0 },
        )

    private fun parseResults(type: MetadataType, body: String, includeAdult: Boolean): List<MetadataSearchResult> {
        val results = runCatching { JSONObject(body).optJSONArray("results") }.getOrNull() ?: return emptyList()
        val out = ArrayList<MetadataSearchResult>(results.length())
        for (i in 0 until results.length()) {
            val o = results.optJSONObject(i) ?: continue
            if (!includeAdult && o.optBoolean("adult", false)) continue
            val id = o.optInt("id", 0)
            if (id == 0) continue
            val name = if (type == MetadataType.TV) o.optString("name") else o.optString("title")
            val date = if (type == MetadataType.TV) o.optString("first_air_date") else o.optString("release_date")
            // Language-independent title: `name`/`title` above is translated when &language= is set, so
            // the matcher needs the original alongside it (see MetadataSearchResult.originalTitle).
            val original =
                if (type == MetadataType.TV) o.optString("original_name") else o.optString("original_title")
            out += MetadataSearchResult(
                tmdbId = id,
                type = type,
                title = name.ifBlank { "?" },
                originalTitle = original.takeIf { it.isNotBlank() && it != "null" },
                year = date.take(4).toIntOrNull(),
                overview = o.optString("overview").takeIf { it.isNotBlank() },
                posterPath = o.optString("poster_path").takeIf { it.isNotBlank() && it != "null" },
                popularity = o.optDouble("popularity", 0.0),
            )
        }
        // TMDB already sorts by relevance; keep its order but drop obvious empties.
        return out
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    companion object {
        private const val TAG = "TmdbProvider"
        private const val CAST_LIMIT = 15

        /**
         * Seasons bundled into one `append_to_response`. TMDB's hard ceiling is 20 appended parts in
         * total and this endpoint spends none of them on anything else, so 16+ would fit — but 16
         * seasons of a long-running show measured 834 KB, which is a lot to pull before an episode grid
         * can draw. 10 keeps the worst case near half that while still covering almost every show in one
         * request; anything longer costs a second request only if the user actually browses that far.
         */
        const val MAX_BUNDLED_SEASONS = 10

        /** TMDB itself: the built-in service's first choice, and the address for a user's own key. */
        const val TMDB_DIRECT_BASE = "https://api.themoviedb.org"

        /** TMDB's other name for the same service, for networks where the first one is blocked. */
        const val TMDB_SECOND_BASE = "https://api.tmdb.org"

        /** The shared caching Worker, the built-in service's last resort. The app never sends a key to it;
         *  the Worker adds its own.
         *
         *  Behind a Cloudflare edge rule that refuses anything without the right `x-owntv-key`, so only
         *  a build that carries the key can use it. */
        const val DEFAULT_WORKER_BASE = "https://tmdb.owntv.me"

        /** The original, unprotected address. Kept as the fallback for builds with no edge key — fork CI
         *  and fresh clones have no secret and would otherwise get a 403 for every lookup. */
        const val LEGACY_WORKER_BASE = "https://owntv-tmdb-meta.xiannero.workers.dev"

        /** TMDB image CDN — poster/backdrop paths render straight from here, no key. */
        const val IMAGE_BASE = "https://image.tmdb.org/t/p"

        internal fun buildTrendingUrl(
            baseUrl: String,
            apiKey: String?,
            language: String,
            type: MetadataType,
            page: Int,
        ): String {
            require(type == MetadataType.MOVIE || type == MetadataType.TV)
            val mediaPath = if (type == MetadataType.TV) "tv" else "movie"
            return buildFeedUrl(baseUrl, apiKey, language, "trending/$mediaPath/day", page)
        }

        internal fun buildFeedUrl(baseUrl: String, apiKey: String?, language: String, path: String, page: Int): String {
            require(page > 0)
            return buildString {
                append(baseUrl.trimEnd('/')).append("/3/").append(path)
                append("?page=").append(page)
                if (language.isNotBlank()) append("&language=").append(URLEncoder.encode(language, "UTF-8"))
                apiKey?.takeIf { it.isNotBlank() }
                    ?.let { append("&api_key=").append(URLEncoder.encode(it, "UTF-8")) }
            }
        }

        internal fun buildDetailsUrl(
            baseUrl: String,
            apiKey: String?,
            language: String,
            type: MetadataType,
            tmdbId: Int,
        ): String {
            require(type == MetadataType.MOVIE || type == MetadataType.TV)
            require(tmdbId > 0)
            val mediaPath = if (type == MetadataType.TV) "tv" else "movie"
            val base = language.substringBefore('-').takeIf { it.isNotBlank() && !it.equals("en", ignoreCase = true) }
            val mediaLangs = if (base != null) "$base,en,null" else "en,null"
            return buildString {
                append(baseUrl.trimEnd('/')).append("/3/").append(mediaPath).append("/").append(tmdbId)
                append("?append_to_response=credits,external_ids,videos,images")
                if (base != null) append(",translations")
                // Always keeps `en,null` (null = textless art, which is what most posters/backdrops are)
                // and prepends the chosen language so localized artwork/trailers win when TMDB has them.
                // Uses the base language only — TMDB indexes images/videos by ISO 639-1, not by region.
                append("&include_image_language=").append(mediaLangs)
                append("&include_video_language=").append(mediaLangs)
                if (language.isNotBlank()) append("&language=").append(URLEncoder.encode(language, "UTF-8"))
                apiKey?.takeIf { it.isNotBlank() }
                    ?.let { append("&api_key=").append(URLEncoder.encode(it, "UTF-8")) }
            }
        }

        internal fun parseTvDetails(body: String, preferredLang: String): MovieDetails? {
            val o = JSONObject(body)
            val id = o.optInt("id", 0)
            if (id == 0) return null
            val genres = o.optJSONArray("genres")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("name")?.takeIf { n -> n.isNotBlank() } }
            }.orEmpty()
            val cast = parseCast(o)
            val imdb = o.optJSONObject("external_ids")?.optString("imdb_id")?.takeIf { it.isNotBlank() && it != "null" }
            return MovieDetails(
                tmdbId = id,
                imdbId = imdb,
                title = o.optString("name").ifBlank { "?" },
                year = o.optString("first_air_date").take(4).toIntOrNull(),
                overview = parseOverview(o),
                posterPath = o.optString("poster_path").takeIf { it.isNotBlank() && it != "null" },
                backdropPath = o.optString("backdrop_path").takeIf { it.isNotBlank() && it != "null" },
                rating = o.optDouble("vote_average", 0.0).takeIf { it > 0.0 },
                genres = genres,
                cast = cast,
                trailerKey = parseTrailerKey(o, preferredLang),
                logoPath = parseLogoPath(o, preferredLang),
                originalLanguage = o.optString("original_language").takeIf { it.isNotBlank() && it != "null" },
            )
        }

        internal fun parseMovieDetails(body: String, preferredLang: String): MovieDetails? {
            val o = JSONObject(body)
            val id = o.optInt("id", 0)
            if (id == 0) return null
            val genres = o.optJSONArray("genres")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("name")?.takeIf { n -> n.isNotBlank() } }
            }.orEmpty()
            val cast = parseCast(o)
            val imdb = o.optJSONObject("external_ids")?.optString("imdb_id")?.takeIf { it.isNotBlank() && it != "null" }
                ?: o.optString("imdb_id").takeIf { it.isNotBlank() && it != "null" }
            return MovieDetails(
                tmdbId = id,
                imdbId = imdb,
                title = o.optString("title").ifBlank { "?" },
                year = o.optString("release_date").take(4).toIntOrNull(),
                overview = parseOverview(o),
                posterPath = o.optString("poster_path").takeIf { it.isNotBlank() && it != "null" },
                backdropPath = o.optString("backdrop_path").takeIf { it.isNotBlank() && it != "null" },
                rating = o.optDouble("vote_average", 0.0).takeIf { it > 0.0 },
                genres = genres,
                cast = cast,
                trailerKey = parseTrailerKey(o, preferredLang),
                logoPath = parseLogoPath(o, preferredLang),
                originalLanguage = o.optString("original_language").takeIf { it.isNotBlank() && it != "null" },
            )
        }

        private fun JSONObject.nonBlankString(key: String): String? =
            if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

        /**
         * Primary localized overview, or the English translation bundled via `append_to_response=translations`
         * when a non-English TMDB entry has no localized overview. Prefers `en-US` when multiple English
         * entries exist, otherwise the first `en` entry with a non-blank overview.
         */
        private fun parseOverview(details: JSONObject): String? {
            details.nonBlankString("overview")?.let { return it }
            val translations = details.optJSONObject("translations")?.optJSONArray("translations") ?: return null
            var fallback: String? = null
            for (i in 0 until translations.length()) {
                val entry = translations.optJSONObject(i) ?: continue
                if (!entry.optString("iso_639_1").equals("en", ignoreCase = true)) continue
                val overview = entry.optJSONObject("data")?.nonBlankString("overview") ?: continue
                if (entry.optString("iso_3166_1").equals("US", ignoreCase = true)) return overview
                if (fallback == null) fallback = overview
            }
            return fallback
        }

        /**
         * YouTube trailer keys from an `append_to_response=videos` payload, best first: official
         * Trailers, other Trailers, Teasers; each tier in the user's language before others. Several are kept
         * because an owner can block a video from embedded players — the in-app player then tries the next
         * one. Stored joined (see [TrailerKeys]). Null when the title has no usable video.
         */
        private fun parseTrailerKey(details: JSONObject, preferredLang: String): String? {
            val arr = details.optJSONObject("videos")?.optJSONArray("results") ?: return null
            data class Video(val key: String, val tier: Int, val otherLang: Int)
            val videos = ArrayList<Video>()
            for (i in 0 until arr.length()) {
                val v = arr.optJSONObject(i) ?: continue
                if (!v.optString("site").equals("YouTube", ignoreCase = true)) continue
                val key = v.optString("key").takeIf { it.isNotBlank() } ?: continue
                val tier = when (v.optString("type")) {
                    "Trailer" -> if (v.optBoolean("official")) 0 else 1
                    "Teaser" -> 2
                    else -> continue
                }
                videos += Video(key, tier, if (v.optString("iso_639_1") == preferredLang) 0 else 1)
            }
            return TrailerKeys.join(videos.sortedWith(compareBy({ it.tier }, { it.otherLang })).map { it.key })
        }

        /**
         * Top-billed cast with their profile photo paths. `credits` is already part of the details request,
         * so the photo path costs nothing extra — it was previously parsed and dropped.
         */
        private fun parseCast(details: JSONObject): List<CastMember> {
            val arr = details.optJSONObject("credits")?.optJSONArray("cast") ?: return emptyList()
            val out = ArrayList<CastMember>(minOf(arr.length(), CAST_LIMIT))
            for (i in 0 until minOf(arr.length(), CAST_LIMIT)) {
                val c = arr.optJSONObject(i) ?: continue
                val name = c.optString("name").takeIf { it.isNotBlank() } ?: continue
                val path = c.optString("profile_path").takeIf { it.isNotBlank() && it != "null" }
                out += CastMember(name, path)
            }
            return out
        }

        private data class LogoCandidate(val path: String, val languageRank: Int, val width: Int)

        /**
         * Best title logo. [preferredLang] (base ISO 639-1 of the user's chosen metadata language, blank when
         * unset) ranks first so a localized logo wins; English and textless art stay as the fallbacks.
         */
        private fun parseLogoPath(details: JSONObject, preferredLang: String): String? {
            val arr = details.optJSONObject("images")?.optJSONArray("logos") ?: return null
            val candidates = ArrayList<LogoCandidate>(arr.length())
            for (i in 0 until arr.length()) {
                val logo = arr.optJSONObject(i) ?: continue
                val path = logo.optString("file_path").takeIf { it.isNotBlank() && it != "null" } ?: continue
                if (path.endsWith(".svg", ignoreCase = true)) continue
                val languageRank = when (logo.optString("iso_639_1").takeIf { it.isNotBlank() && it != "null" }) {
                    preferredLang.takeIf { it.isNotBlank() && it != "en" } -> 0
                    "en" -> 1
                    null -> 2
                    else -> 3
                }
                candidates += LogoCandidate(path = path, languageRank = languageRank, width = logo.optInt("width", 0))
            }
            return candidates.minWithOrNull(compareBy<LogoCandidate> { it.languageRank }.thenByDescending { it.width })?.path
        }
    }
}
