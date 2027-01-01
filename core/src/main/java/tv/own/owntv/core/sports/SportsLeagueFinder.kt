package tv.own.owntv.core.sports

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tv.own.owntv.core.sports.model.League
import tv.own.owntv.core.sports.model.Sport
import java.text.Normalizer
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** What Add league found. [incomplete]: a sport's list could not be loaded, so something may be missing. */
data class LeagueSearch(val leagues: List<League> = emptyList(), val incomplete: Boolean = false)

/** Whether a league can be added: [EMPTY] has neither matches around now nor a current table. */
enum class LeagueCheck { OK, EMPTY, FAILED }

/**
 * Settings → Sports → Add league: finds a league by name in the catalogue and in the source's own list of
 * each sport, and checks that it is a running one before it is added. The lists are fetched on the first
 * search and kept for this object's life; one that failed is tried again on a later search.
 */
class SportsLeagueFinder(
    private val source: SportsSource,
    private val gate: SportsGate,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    private val lock = Mutex()
    private val lists = ConcurrentHashMap<Sport, List<League>>()
    private val failedAt = ConcurrentHashMap<Sport, Long>()

    suspend fun search(query: String): LeagueSearch {
        if (query.trim().length < 2) return LeagueSearch()
        lock.withLock {
            val now = clock()
            val missing = SPORTS.filter { !lists.containsKey(it) && failedAt[it]?.let { t -> now - t < RETRY_MS } != true }
            coroutineScope {
                missing.map { sport ->
                    async {
                        try {
                            lists[sport] = gate.call { source.leagues(sport) }.filterNot { DECIDERS.containsMatchIn(it.slug) }.map(::withShortName)
                            failedAt.remove(sport)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "league list failed sport=${sport.path} error=${e.javaClass.simpleName}")
                            failedAt[sport] = now
                        }
                    }
                }.awaitAll()
            }
        }
        val listed = SPORTS.flatMap { lists[it].orEmpty() }
        return LeagueSearch(find(query, listed), incomplete = SPORTS.any { !lists.containsKey(it) })
    }

    /** Asks for [league]'s last, current and next month and, where it has one, its table. */
    suspend fun check(league: League): LeagueCheck {
        if (SportsCatalog.isBuiltIn(league.key)) return LeagueCheck.OK
        val month = YearMonth.from(Instant.ofEpochMilli(clock()).atZone(zone()))
        return try {
            var season: Long? = null
            for (m in listOf(month, month.plusMonths(1), month.minusMonths(1))) {
                val board = pageOrNull { source.month(league, m) } ?: continue
                if (board.matches.isNotEmpty()) return LeagueCheck.OK
                season = board.seasonStartMs ?: season
            }
            // Between two seasons only the table is left. A league the source stopped following keeps its last one for good.
            val current = season != null && clock() - season < SEASON_MS
            if (current && league.hasTable && pageOrNull { source.standings(league) }?.groups.orEmpty().any { it.rows.isNotEmpty() }) LeagueCheck.OK
            else LeagueCheck.EMPTY
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LeagueCheck.FAILED
        }
    }

    /** Null for 400 and 404, the source's answer where it has no such page; another month can still have matches. */
    private suspend fun <T> pageOrNull(ask: suspend () -> T): T? = try {
        gate.call { ask() }
    } catch (e: SportsHttpException) {
        if (e.code in NO_PAGES) null else throw e
    }

    internal companion object {
        private const val TAG = "OwnTV-Sports"
        private const val RETRY_MS = 30_000L
        private const val MAX_RESULTS = 40
        private const val SEASON_MS = 400L * 24 * 60 * 60_000
        private val NO_PAGES = setOf(400, 404)

        /** Cricket is one entry in the catalogue that already carries every series. */
        private val SPORTS = Sport.entries - Sport.CRICKET

        /** Promotion and relegation deciders: a handful of games a year, listed beside the league itself. */
        private val DECIDERS = Regex("(promotion|playoff)\\.relegation|\\.ply\\.rel")

        /** Words that name no competition by themselves: "Super League" is played in a dozen countries. */
        private val GENERIC = setOf(
            "super", "league", "liga", "ligue", "superliga", "premier", "premiership", "division", "first", "second", "third", "primera", "segunda",
            "serie", "championship", "cup", "copa", "national", "women", "womens", "men", "mens", "playoffs", "qualifying", "a", "b", "c", "1", "2", "3",
        )

        private val ACCENTS = Regex("\\p{Mn}+")
        private val NOT_WORD = Regex("[^\\p{L}\\p{N}]+")

        internal fun words(s: String): List<String> =
            Normalizer.normalize(s, Normalizer.Form.NFD).replace(ACCENTS, "").replace("'", "").replace("’", "")
                .lowercase(Locale.ROOT).split(NOT_WORD).filter { it.isNotEmpty() }

        /** Guides say "Liga de Expansión MX", not "Mexican Liga de Expansión MX"; the short name helps to find it when it says enough. */
        internal fun withShortName(l: League): League =
            if (l.abbreviation != l.name && words(l.abbreviation).any { it.length > 3 && it !in GENERIC }) l.copy(aliases = listOf(l.abbreviation)) else l

        /**
         * The leagues whose name holds every word of [query], from the start of a word, in any order; the
         * name's initials count too ("EPL"). Built-in leagues come first, under their own name.
         */
        internal fun find(query: String, listed: List<League>): List<League> {
            val wanted = words(query)
            if (wanted.isEmpty()) return emptyList()
            fun hit(names: List<String>): Boolean = names.any { name ->
                val has = words(name)
                wanted.all { w -> has.any { it.startsWith(w) } } ||
                    (wanted.size == 1 && has.size > 2 && has.joinToString("") { it.take(1) } == wanted[0])
            }
            val known = listed.filter { SportsCatalog.isBuiltIn(it.key) }.associateBy { it.key }
            val builtIn = SportsCatalog.leagues.filter { hit(listOfNotNull(it.name, known[it.key]?.name) + it.aliases) }
            val others = listed.filter { !SportsCatalog.isBuiltIn(it.key) && hit(listOf(it.name, it.abbreviation)) }
            return (builtIn + others).distinctBy { it.key }.take(MAX_RESULTS)
        }
    }
}
