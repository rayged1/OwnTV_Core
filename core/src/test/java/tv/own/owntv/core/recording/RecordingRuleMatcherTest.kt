package tv.own.owntv.core.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.database.entity.RecordingEntity
import tv.own.owntv.core.database.entity.RecordingRuleEntity
import tv.own.owntv.core.model.RecordingStatus

/**
 * "Record every showing of this title on this channel" — the matching and the de-duplication.
 *
 * The folding cases are the ones a real XMLTV feed produces in a single week from one provider, not
 * invented awkwardness: the same programme really does arrive as `The News`, `The News (HD)` and
 * `The News - Episode 4`.
 */
class RecordingRuleMatcherTest {

    private val hour = 3_600_000L
    private val nine = 1_757_710_800_000L

    // --- Folding ---

    @Test
    fun `case and spacing do not make a different programme`() {
        assertEquals(RecordingRuleMatcher.fold("The News"), RecordingRuleMatcher.fold("THE NEWS"))
        assertEquals(RecordingRuleMatcher.fold("The News"), RecordingRuleMatcher.fold("  the   news  "))
    }

    @Test
    fun `a quality or repeat tag describes the showing, not the programme`() {
        assertEquals(RecordingRuleMatcher.fold("The News"), RecordingRuleMatcher.fold("The News (HD)"))
        assertEquals(RecordingRuleMatcher.fold("The News"), RecordingRuleMatcher.fold("The News [Repeat]"))
        // Providers stack them.
        assertEquals(RecordingRuleMatcher.fold("The News"), RecordingRuleMatcher.fold("The News (HD) [S2 E4]"))
    }

    @Test
    fun `an episode suffix does not make each episode its own programme`() {
        assertEquals(RecordingRuleMatcher.fold("The News"), RecordingRuleMatcher.fold("The News - Episode 4"))
        assertEquals(RecordingRuleMatcher.fold("The News"), RecordingRuleMatcher.fold("The News: Part 2"))
        assertEquals(RecordingRuleMatcher.fold("The News"), RecordingRuleMatcher.fold("The News – Ep. 12"))
    }

    @Test
    fun `an apostrophe is not a difference, whichever kind the feed used`() {
        assertEquals(RecordingRuleMatcher.fold("Marvel's What If…?"), RecordingRuleMatcher.fold("Marvels What If"))
        // Straight and curly, which one feed will happily mix inside a single week.
        assertEquals(RecordingRuleMatcher.fold("Marvel's What If"), RecordingRuleMatcher.fold("Marvel’s What If"))
    }

    @Test
    fun `other punctuation separates words rather than vanishing`() {
        // `Law & Order` must fold to "law order", not "laworder" — otherwise titles that differ only
        // by a joining word would start colliding.
        assertNotEquals(RecordingRuleMatcher.fold("Law & Order"), RecordingRuleMatcher.fold("Law and Order"))
        assertEquals(RecordingRuleMatcher.fold("Law & Order"), RecordingRuleMatcher.fold("Law - Order"))
    }

    @Test
    fun `matching is exact after folding, never fuzzy`() {
        // The whole reason: a rule that quietly starts recording Newsnight because the user asked for
        // The News is worse than one that misses a showing — the user finds out when the disk is full.
        assertNotEquals(RecordingRuleMatcher.fold("The News"), RecordingRuleMatcher.fold("Newsnight"))
        assertNotEquals(RecordingRuleMatcher.fold("The News"), RecordingRuleMatcher.fold("The News Quiz"))
        assertNotEquals(RecordingRuleMatcher.fold("The News"), RecordingRuleMatcher.fold("Breakfast News"))
    }

    @Test
    fun `a title that folds away to nothing matches nothing`() {
        assertEquals("", RecordingRuleMatcher.fold(""))
        // …and no rule can be built from one, so nothing is ever scheduled against it.
        assertEquals("", RecordingRuleMatcher.fold("  "))
    }

    @Test
    fun `stripping a trailing tag never leaves a title empty`() {
        // A programme called only "(HD)" is not real, but a fold that returned "" for it would make
        // the guard above fire on a title the provider did supply. It keeps what it has.
        assertTrue(RecordingRuleMatcher.fold("(HD)").isNotEmpty())
    }

    // --- Which showings get a timer ---

    private fun programme(id: Long, title: String, start: Long) = EpgProgrammeEntity(
        id = id,
        sourceId = 1,
        epgChannelId = "bbc1",
        startMs = start,
        stopMs = start + hour,
        title = title,
    )

    private fun recording(
        start: Long,
        channelId: Long = 7,
        status: RecordingStatus = RecordingStatus.SCHEDULED,
        ruleId: Long? = 1,
    ) = RecordingEntity(
        id = start,
        profileId = 1,
        sourceId = 1,
        channelId = channelId,
        channelName = "BBC One",
        streamUrl = "http://example.invalid/1",
        title = "The News",
        programmeStartMs = start,
        programmeStopMs = start + hour,
        startMs = start,
        stopMs = start + hour,
        status = status,
        ruleId = ruleId,
    )

    private val key = RecordingRuleMatcher.fold("The News")

    @Test
    fun `every future showing of the title gets a timer`() {
        val programmes = listOf(
            programme(1, "The News", nine),
            programme(2, "The News (HD)", nine + 24 * hour),
            programme(3, "Newsnight", nine + 25 * hour),
        )
        val picked = RecordingRuleMatcher.showingsToSchedule(key, 7, programmes, emptyList(), nine - hour)
        assertEquals(listOf(1L, 2L), picked.map { it.id })
    }

    @Test
    fun `a showing that has already finished is not scheduled`() {
        // A rule is a standing instruction about the future; the archive is catch-up's job.
        val programmes = listOf(programme(1, "The News", nine - 5 * hour), programme(2, "The News", nine + hour))
        val picked = RecordingRuleMatcher.showingsToSchedule(key, 7, programmes, emptyList(), nine)
        assertEquals(listOf(2L), picked.map { it.id })
    }

    @Test
    fun `a showing already scheduled is not scheduled twice`() {
        // This is what stops every guide refresh re-scheduling the same week.
        val programmes = listOf(programme(1, "The News", nine), programme(2, "The News", nine + 24 * hour))
        val picked = RecordingRuleMatcher.showingsToSchedule(
            key, 7, programmes, listOf(recording(nine)), nine - hour,
        )
        assertEquals(listOf(2L), picked.map { it.id })
    }

    @Test
    fun `a showing the user cancelled by hand stays cancelled`() {
        // Telling the app "not this one" and having it come back on the next refresh would make the
        // rule impossible to live with.
        val programmes = listOf(programme(1, "The News", nine))
        val picked = RecordingRuleMatcher.showingsToSchedule(
            key, 7, programmes, listOf(recording(nine, status = RecordingStatus.CANCELLED)), nine - hour,
        )
        assertTrue(picked.isEmpty())
    }

    @Test
    fun `an already recorded showing is not recorded again`() {
        val programmes = listOf(programme(1, "The News", nine))
        val picked = RecordingRuleMatcher.showingsToSchedule(
            key, 7, programmes, listOf(recording(nine, status = RecordingStatus.COMPLETED)), nine - hour,
        )
        assertTrue(picked.isEmpty())
    }

    @Test
    fun `a recording of the same programme on a different channel does not block this one`() {
        // The rule is scoped to one channel, so the same title elsewhere is a different instruction.
        val programmes = listOf(programme(1, "The News", nine))
        val picked = RecordingRuleMatcher.showingsToSchedule(
            key, 7, programmes, listOf(recording(nine, channelId = 99)), nine - hour,
        )
        assertEquals(listOf(1L), picked.map { it.id })
    }

    @Test
    fun `a rule with no usable title schedules nothing`() {
        val programmes = listOf(programme(1, "The News", nine))
        assertTrue(RecordingRuleMatcher.showingsToSchedule("", 7, programmes, emptyList(), nine - hour).isEmpty())
    }

    // --- A showing the guide has moved ---

    @Test
    fun `episode identity frees the neighbouring slot before it is reused`() {
        for (shift in listOf(hour, -hour)) {
            val rows = listOf(recording(nine).copy(episode = "1"), recording(nine + hour).copy(episode = "2"))
            val guide = rows.map { programme(it.id, it.title, it.startMs + shift).copy(episode = it.episode) }
            val result = plan(guide.reversed(), rows)
            assertTrue(result.add.isEmpty())
            assertEquals(2, result.move.size)
            assertEquals(if (shift > 0) "2" else "1", result.move.first().first.episode)
            for ((row, p) in result.move) assertEquals(row.episode, p.episode)
        }
    }

    @Test
    fun `a description or full title beats a nearer slot and a showing is used once`() {
        for (title in listOf("The News", "The News - Episode 2")) {
            val detail = if (title == "The News") "second" else null
            val later = recording(nine + hour).copy(title = title, description = detail)
            val guide = programme(1, title, nine + minute).copy(description = detail)
            assertEquals(listOf(later to guide), plan(listOf(guide), listOf(recording(nine), later)).move)
        }
    }

    @Test
    fun `the nearest timer wins when episode details are missing`() {
        val nearer = recording(nine + hour)
        val guide = programme(1, nearer.title, nine + hour - minute)
        assertEquals(listOf(nearer to guide), plan(listOf(guide), listOf(recording(nine), nearer)).move)
    }

    private val minute = 60_000L
    private val rule = RecordingRuleEntity(
        id = 1, profileId = 1, sourceId = 1, channelId = 7, channelName = "BBC One", title = "The News", titleKey = key,
    )

    private fun plan(programmes: List<EpgProgrammeEntity>, existing: List<RecordingEntity>, now: Long = nine - hour) =
        RecordingRuleMatcher.planFor(rule, programmes, existing, now)

    @Test
    fun `a moved showing takes its timer along instead of getting a second one`() {
        for (shift in listOf(-5 * minute, 5 * minute, 50 * minute)) {
            val plan = plan(listOf(programme(1, "The News (HD)", nine + shift)), listOf(recording(nine)))
            assertEquals(listOf(nine to nine + shift), plan.move.map { it.first.programmeStartMs to it.second.startMs })
            assertTrue(plan.add.isEmpty() && plan.extend.isEmpty())
        }
    }

    @Test
    fun `a repeat at another time is a showing of its own`() {
        val later = nine + 3 * hour
        val plan = plan(listOf(programme(1, "The News", nine), programme(2, "The News", later)), listOf(recording(nine)))
        assertEquals(listOf(later), plan.add.map { it.startMs })
        assertTrue(plan.move.isEmpty())
        // Also when the first showing has left the guide.
        assertEquals(listOf(later), plan(listOf(programme(2, "The News", later)), listOf(recording(nine))).add.map { it.startMs })
    }

    @Test
    fun `back to back episodes that all shift keep one timer each`() {
        val plan = plan(
            listOf(programme(1, "The News", nine + 5 * minute), programme(2, "The News", nine + hour + 5 * minute)),
            listOf(recording(nine), recording(nine + hour)),
        )
        assertEquals(
            listOf(nine to nine + 5 * minute, nine + hour to nine + hour + 5 * minute),
            plan.move.map { it.first.programmeStartMs to it.second.startMs },
        )
        assertTrue(plan.add.isEmpty())
    }

    @Test
    fun `an episode whose listed time overlaps the one before by a minute is still scheduled`() {
        val next = nine + hour - minute
        val plan = plan(listOf(programme(1, "The News", nine), programme(2, "The News", next)), listOf(recording(nine)))
        assertEquals(listOf(next), plan.add.map { it.startMs })
    }

    @Test
    fun `two feeds listing one showing minutes apart make one timer that stays put`() {
        val both = listOf(programme(1, "The News", nine), programme(2, "The News", nine + 5 * minute))
        assertEquals(listOf(nine), plan(both, emptyList()).add.map { it.startMs })
        val again = plan(both, listOf(recording(nine)))
        assertTrue(again.add.isEmpty() && again.move.isEmpty() && again.extend.isEmpty())
    }

    @Test
    fun `a running recording is not moved but goes on when the programme ends later`() {
        val running = recording(nine, status = RecordingStatus.RECORDING)
        val later = plan(listOf(programme(1, "The News", nine + 10 * minute)), listOf(running), now = nine + minute)
        assertEquals(listOf(nine + 10 * minute + hour), later.extend.map { it.second.stopMs })
        assertTrue(later.add.isEmpty() && later.move.isEmpty())
        val earlier = plan(listOf(programme(1, "The News", nine - 10 * minute)), listOf(running), now = nine + minute)
        assertTrue(earlier.add.isEmpty() && earlier.move.isEmpty() && earlier.extend.isEmpty())
    }

    @Test
    fun `a showing cancelled or recorded already does not come back by moving`() {
        for (status in listOf(RecordingStatus.CANCELLED, RecordingStatus.COMPLETED)) {
            val plan = plan(listOf(programme(1, "The News", nine + 5 * minute)), listOf(recording(nine, status = status)))
            assertTrue(plan.add.isEmpty() && plan.move.isEmpty())
        }
    }

    @Test
    fun `a missed showing that moved to later gets another chance`() {
        val plan = plan(listOf(programme(1, "The News", nine + 5 * minute)), listOf(recording(nine, status = RecordingStatus.MISSED)))
        assertEquals(1, plan.add.size)
    }

    @Test
    fun `changed guide text at the same time refreshes only a waiting timer`() {
        val timer = recording(nine)
        for (guide in listOf(programme(1, "The NEWS", nine), programme(1, timer.title, nine).copy(description = "Updated"))) {
            assertEquals(listOf(timer to guide), plan(listOf(guide), listOf(timer)).move)
            for (status in listOf(RecordingStatus.RECORDING, RecordingStatus.COMPLETED)) {
                assertTrue(plan(listOf(guide), listOf(timer.copy(status = status))).move.isEmpty())
            }
        }
    }

    @Test
    fun `only the end moving changes the timer too`() {
        val longer = programme(1, "The News", nine).copy(stopMs = nine + 2 * hour)
        assertEquals(listOf(nine + 2 * hour), plan(listOf(longer), listOf(recording(nine))).move.map { it.second.stopMs })
        assertTrue(plan(listOf(programme(1, "The News", nine)), listOf(recording(nine))).move.isEmpty())
    }

    @Test
    fun `a recording scheduled by hand is left where the user put it`() {
        val plan = plan(listOf(programme(1, "The News", nine + 5 * minute)), listOf(recording(nine, ruleId = null)))
        assertTrue(plan.move.isEmpty())
        assertEquals(1, plan.add.size)
    }

    // --- Deleting a failed server recording ---

    @Test
    fun `only a recording written straight onto the share needs its server to be deleted`() {
        val size = 27_000_000L
        assertFalse(sentToServer(writesDirectly = false, recordedBytes = size, localBytes = 0))
        assertFalse(sentToServer(writesDirectly = false, recordedBytes = size, localBytes = size))
        assertFalse(sentToServer(writesDirectly = true, recordedBytes = size, localBytes = size))
        // The share was offline from the start.
        assertFalse(sentToServer(writesDirectly = true, recordedBytes = 0, localBytes = 0))
        assertTrue(sentToServer(writesDirectly = true, recordedBytes = size, localBytes = 0))
    }

    // --- Turning a rule off ---

    @Test
    fun `turning a rule off cancels only what has not happened yet`() {
        val rows = listOf(
            recording(nine, status = RecordingStatus.SCHEDULED),
            recording(nine + hour, status = RecordingStatus.RECORDING),
            recording(nine - hour, status = RecordingStatus.COMPLETED),
            recording(nine + 2 * hour, status = RecordingStatus.SCHEDULED, ruleId = 2),
        )
        val pending = RecordingRuleMatcher.pendingFor(ruleId = 1, recordings = rows)
        // Only the scheduled row belonging to THIS rule. Not the one being recorded right now, not
        // last week's file, and not another rule's.
        assertEquals(listOf(nine), pending.map { it.programmeStartMs })
    }
}
