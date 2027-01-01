package tv.own.owntv.core.sports

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.sports.model.League
import tv.own.owntv.core.sports.model.Match
import tv.own.owntv.core.sports.model.MatchState
import tv.own.owntv.core.sports.model.MatchSummary
import tv.own.owntv.core.sports.model.Ranking
import tv.own.owntv.core.sports.model.Sport
import tv.own.owntv.core.sports.model.StandingsGroup
import tv.own.owntv.core.sports.model.StandingsTable
import tv.own.owntv.core.sports.model.StandingsRow
import tv.own.owntv.core.sports.model.Team
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneOffset

class SportsLeagueFinderTest {

    private val day = 24L * 60 * 60_000
    private var now = 1_798_700_000_000L // 2026-12-31

    private val australia = League(Sport.SOCCER, "aus.w.1", "Australian Super League", "Super League")
    private val mexico = League(Sport.SOCCER, "mex.2", "Mexican Liga de Expansión MX", "Liga de Expansión MX")
    private val english = League(Sport.SOCCER, "eng.1", "English Premier League", "Premier League")

    private inner class FakeSource : SportsSource {
        val asked = mutableListOf<Sport>()
        var failing: Sport? = null
        var months: (YearMonth) -> MonthBoard = { MonthBoard(emptyList(), null) }
        var rows = emptyList<StandingsRow>()

        override suspend fun leagues(sport: Sport): List<League> {
            synchronized(asked) { asked += sport }
            if (sport == failing) throw SportsHttpException(500)
            return if (sport == Sport.SOCCER) listOf(
                english, australia, mexico, League(Sport.SOCCER, "mex.2.promotion.relegation", "Mexican Liga de Expansión Playoffs"),
            ) else emptyList()
        }
        override suspend fun month(league: League, month: YearMonth) = months(month)
        override suspend fun standings(league: League) = StandingsTable(league.key, listOf(StandingsGroup("", rows)))
        override suspend fun scoreboard(league: League, day: LocalDate?): List<Match> = error("not asked")
        override suspend fun summary(match: Match): MatchSummary = error("not asked")
        override suspend fun teams(league: League): List<Team> = error("not asked")
        override suspend fun rankings(league: League): Ranking = error("not asked")
        override suspend fun teamSchedule(league: League, teamId: String, fixtures: Boolean): List<Match> = error("not asked")
    }

    private val source = FakeSource()
    private val finder = SportsLeagueFinder(source, SportsGate(SportsRefreshPolicy(), { now }), { now }, { ZoneOffset.UTC })

    private fun search(q: String) = runBlocking { finder.search(q) }

    @Test fun `a built-in league is found by its short name and stays the built-in one`() {
        assertEquals("eng.1", search("EPL").leagues.first().slug)
        assertEquals("Premier League", search("english premier").leagues.single { it.slug == "eng.1" }.name)
    }

    @Test fun `another league is found by any words of its name, without its deciders`() {
        assertEquals(listOf("mex.2"), search("expansion").leagues.map { it.slug })
        assertEquals(listOf("aus.w.1"), search("super austral").leagues.map { it.slug })
        assertTrue(search("g").leagues.isEmpty())
        assertTrue(search("algeria").leagues.isEmpty())
    }

    @Test fun `only a short name that says enough is searched for in guides`() {
        assertEquals(listOf("Liga de Expansión MX"), search("expansión").leagues.single().aliases)
        assertTrue(search("super austral").leagues.single().aliases.isEmpty())
    }

    @Test fun `each list is fetched once, and one that failed again later`() {
        source.failing = Sport.GOLF
        assertTrue(search("australian").incomplete)
        search("australian")
        assertEquals(Sport.entries.size - 1, source.asked.size)
        assertTrue("one list per sport, cricket has its own entry", Sport.CRICKET !in source.asked)
        source.failing = null
        now += 31_000
        assertEquals(false, search("australian").incomplete)
        assertEquals(2, source.asked.count { it == Sport.GOLF })
    }

    @Test fun `a league with matches can be added`() {
        val m = Match("1", Sport.SOCCER, australia.key, "aus.w.1", "x", now, MatchState.PRE, "", "A v B")
        source.months = { MonthBoard(if (it == YearMonth.of(2027, 1)) listOf(m) else emptyList(), null) }
        assertEquals(LeagueCheck.OK, runBlocking { finder.check(australia) })
    }

    @Test fun `without matches only the table of a current season counts`() {
        source.rows = listOf(StandingsRow(1, Team("1", "A"), 0, 0, 0, 0, 0, 0, "0", 0))
        source.months = { MonthBoard(emptyList(), now - 200 * day) }
        assertEquals(LeagueCheck.OK, runBlocking { finder.check(australia) })
        source.months = { MonthBoard(emptyList(), now - 540 * day) }
        assertEquals("the last table of a league no longer followed", LeagueCheck.EMPTY, runBlocking { finder.check(australia) })
    }

    @Test fun `no pages is empty, no answer is a failure`() {
        source.months = { throw SportsHttpException(400) }
        assertEquals(LeagueCheck.EMPTY, runBlocking { finder.check(australia) })
        source.months = { if (it.monthValue == 1) MonthBoard(emptyList(), now - 200 * day) else throw SportsHttpException(404) }
        source.rows = listOf(StandingsRow(1, Team("1", "A"), 0, 0, 0, 0, 0, 0, "0", 0))
        assertEquals("one month without a page", LeagueCheck.OK, runBlocking { finder.check(australia) })
        source.months = { throw SportsHttpException(503) }
        assertEquals(LeagueCheck.FAILED, runBlocking { finder.check(australia) })
    }

    @Test fun `an added league is kept, found by key, listed for this profile only, and can be removed`() {
        val c = SportsConfig.fromJson(SportsConfig().withLeague(mexico).toJson().toString())
        assertEquals(listOf(mexico), c.addedLeagues)
        assertEquals(listOf(mexico.key), c.leagues)
        assertEquals(mexico, SportsCatalog.league(mexico.key))
        assertTrue(mexico in c.leaguesOf(Sport.SOCCER))
        assertTrue(mexico !in SportsConfig().leaguesOf(Sport.SOCCER))
        assertTrue(mexico.key in c.copy(allSports = true).followedLeagues())
        assertTrue("another profile does not get it", SportsConfig.fromJson("""{"leagues":["${mexico.key}"]}""").leagues.isEmpty())
        val without = c.withoutLeague(mexico.key)
        assertTrue(without.addedLeagues.isEmpty() && without.leagues.isEmpty())
    }

    @Test fun `a league that no longer fits is not chosen either`() {
        val full = (1..SportsConfig.MAX_ADDED_LEAGUES).fold(SportsConfig()) { c, i -> c.withLeague(mexico.copy(slug = "x.$i")) }
        assertEquals(SportsConfig.MAX_ADDED_LEAGUES, full.addedLeagues.size)
        assertEquals(full, full.withLeague(mexico))
        assertEquals("one it has already", full, full.withLeague(mexico.copy(slug = "x.1")))
    }

    @Test fun `a built-in league is only chosen`() {
        val c = SportsConfig().withLeague(english)
        assertTrue(c.addedLeagues.isEmpty())
        assertEquals(listOf("soccer/eng.1"), c.leagues)
    }

    @Test fun `an id that is not an id is dropped`() {
        val raw = """{"added":[{"s":"soccer","id":"a/../b?x=1","n":"X"},{"s":"chess","id":"a","n":"X"},{"s":"soccer","id":"zzz.1","n":" "}],"leagues":["soccer/a/../b?x=1"]}"""
        assertTrue(SportsConfig.fromJson(raw).run { addedLeagues.isEmpty() && leagues.isEmpty() })
        assertNull(SportsCatalog.league("soccer/a/../b?x=1"))
    }

    @Test fun `the league list is read, entries without a page left out`() {
        val body = """{"leagues":[{"slug":"mex.2","name":"Mexican Liga de Expansión MX","shortName":"Liga de Expansión MX","hasStandings":true},{"slug":"","name":"Later"},{"slug":"mex.cup","name":"Cup","hasStandings":false}]}"""
        assertEquals(listOf(mexico, League(Sport.SOCCER, "mex.cup", "Cup", hasTable = false)), EspnParser.leagues(Sport.SOCCER, body))
    }
}
