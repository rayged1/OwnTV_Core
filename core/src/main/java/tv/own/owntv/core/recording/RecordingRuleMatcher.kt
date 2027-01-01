package tv.own.owntv.core.recording

import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.database.entity.RecordingEntity
import tv.own.owntv.core.database.entity.RecordingRuleEntity
import tv.own.owntv.core.model.RecordingStatus

/**
 * "Record every showing of this title on this channel" — deciding *which* showings.
 *
 * Arithmetic and string work only, so every rule here is testable without a guide, a database or a
 * clock. [RecordingManager] does the scheduling.
 */
object RecordingRuleMatcher {

    /**
     * The form two programme titles are compared in.
     *
     * A guide is not consistent with itself: the same programme is `The News`, `The News (HD)`,
     * `THE NEWS`, `The News - Episode 4` and `The News [S2 E4]` across a week of XMLTV from one
     * provider. Folding is what makes "every showing" mean what the user meant rather than what the
     * provider happened to type.
     *
     * What is removed, and why each one:
     *
     * - **Case and surrounding space** — the cheapest and most common difference.
     * - **A trailing bracketed tag** — `(HD)`, `[S2 E4]`, `(Repeat)`, `(2024)`. These describe *this
     *   showing*, which is the opposite of what a title-match should key on.
     * - **A trailing episode suffix** after a dash or colon — `The News - Episode 4`. Keeping it
     *   would make every episode its own rule, which is precisely not "every showing".
     * - **Runs of whitespace and punctuation** — `The  News`, `The News.`, `The News:`.
     *
     * Deliberately **not** fuzzy. No edit distance, no substring matching: a rule that quietly starts
     * recording *Newsnight* because the user asked for *The News* is worse than one that misses a
     * showing, because the user finds out when the disk is full.
     */
    fun fold(title: String): String {
        var text = title.trim()
        // Repeatedly, because providers stack them: "The News (HD) [S2 E4]".
        while (true) {
            val stripped = TRAILING_TAG.replace(text, "").trim()
            if (stripped == text || stripped.isEmpty()) break
            text = stripped
        }
        text = EPISODE_SUFFIX.replace(text, "").trim()
        return text
            .lowercase()
            // Apostrophes are removed rather than turned into a space, so `Marvel's` and `Marvels`
            // fold together. Every other punctuation mark becomes a space, because there it really
            // does separate words — `Law & Order` must not become `laworder`.
            .replace(APOSTROPHES, "")
            .replace(PUNCTUATION, " ")
            .replace(WHITESPACE, " ")
            .trim()
    }

    /**
     * Which of [programmes] this rule should create a timer for.
     *
     * Three things are excluded, and the order matters less than the fact that all three are:
     *
     * - **Anything that has already finished.** A rule is a standing instruction about the future;
     *   the archive is what catch-up recording is for.
     * - **Anything already in [existing]** — matched on `(channelId, programmeStartMs)`, the same
     *   identity the table's unique index uses. This is the de-duplication series recording needs, and it is
     *   what stops every guide refresh from re-scheduling the same week.
     * - **Anything whose title does not fold to the rule's key.** A guide row on the right channel
     *   at the right time is still the wrong programme if it is not the one asked for.
     *
     * A showing the user **cancelled by hand** stays excluded, because a cancelled row is still in
     * `existing`. That is deliberate: telling the app "not this one" and having it come back on the
     * next guide refresh would make the rule impossible to live with.
     */
    fun showingsToSchedule(
        titleKey: String,
        channelId: Long,
        programmes: List<EpgProgrammeEntity>,
        existing: List<RecordingEntity>,
        now: Long,
    ): List<EpgProgrammeEntity> {
        if (titleKey.isBlank()) return emptyList()
        val taken = existing
            .filter { it.channelId == channelId }
            .mapTo(HashSet()) { it.programmeStartMs }
        return programmes.filter { programme ->
            programme.stopMs > now &&
                programme.startMs !in taken &&
                fold(programme.title) == titleKey
        }
    }

    /** What a guide refresh asks of one rule. A row in [move] is a timer, one in [extend] is being recorded now. */
    data class Plan(
        val add: List<EpgProgrammeEntity>,
        val move: List<Pair<RecordingEntity, EpgProgrammeEntity>>,
        val extend: List<Pair<RecordingEntity, EpgProgrammeEntity>>,
    )

    /**
     * [showingsToSchedule], with a showing the guide has **moved** told apart from a new one: a second
     * row for it would record the same programme twice, and on a one-connection account the stale row
     * would take the connection from the right one.
     *
     * Match timers before excluding occupied starts. A neighbouring episode can move into
     * the old slot. Running and finished rows keep their slots, as do manual timers.
     */
    fun planFor(
        rule: RecordingRuleEntity,
        programmes: List<EpgProgrammeEntity>,
        existing: List<RecordingEntity>,
        now: Long,
    ): Plan {
        val own = existing.filter {
            it.ruleId == rule.id && it.channelId == rule.channelId && it.status in CLAIMING && fold(it.title) == rule.titleKey
        }
        val timers = own.filter { it.status == RecordingStatus.SCHEDULED }
        val fixed = existing - timers.toSet()
        val showings = showingsToSchedule(rule.titleKey, rule.channelId, programmes, fixed, now)
            .sortedBy { it.startMs }
        val matches = linkedMapOf<RecordingEntity, EpgProgrammeEntity>()
        val used = mutableSetOf<Long>()
        // Give the strongest matches first choice across the whole run of episodes.
        val candidates = timers.flatMap { row ->
            showings.mapNotNull { p ->
                val overlaps = overlapMs(row.programmeStartMs, row.programmeStopMs, p.startMs, p.stopMs) > 0
                val adjacent = row.programmeStopMs == p.startMs || p.stopMs == row.programmeStartMs
                if (!overlaps && !adjacent) return@mapNotNull null
                val score = similarity(row, p)
                // A plain series title alone cannot distinguish the next showing from a repeat.
                val plainTitleOnly = score == 2 && !EPISODE_SUFFIX.containsMatchIn(p.title) && !TRAILING_TAG.containsMatchIn(p.title)
                if (overlaps || (score > 0 && !plainTitleOnly)) {
                    Triple(row, p, score)
                } else null
            }
        }.sortedWith(
            compareByDescending<Triple<RecordingEntity, EpgProgrammeEntity, Int>> { it.third }
                .thenBy { kotlin.math.abs(it.first.programmeStartMs - it.second.startMs) }
                .thenBy { it.first.programmeStartMs },
        )
        for ((row, p) in candidates) {
            if (row !in matches && used.add(p.startMs)) matches[row] = p
        }

        // Free each destination before moving another timer into it. If all slots are
        // occupied, refresh their programme details in place to preserve the unique key.
        val moves = mutableListOf<Pair<RecordingEntity, EpgProgrammeEntity>>()
        val occupied = timers.associateBy { it.programmeStartMs }.toMutableMap()
        while (matches.isNotEmpty()) {
            val next = matches.entries.firstOrNull { (row, p) ->
                p.startMs == row.programmeStartMs || p.startMs !in occupied
            } ?: break
            val (row, p) = next
            if (row.programmeStartMs != p.startMs || row.programmeStopMs != p.stopMs || similarity(row, p) < 0 ||
                row.title != p.title || (p.description != null && row.description != p.description)
            ) {
                moves += row to p
            }
            occupied.remove(row.programmeStartMs)
            matches.remove(row)
        }
        for (p in matches.values) moves += occupied.getValue(p.startMs) to p

        val add = mutableListOf<EpgProgrammeEntity>()
        val extend = mutableListOf<Pair<RecordingEntity, EpgProgrammeEntity>>()
        val claimed = showings.filter { it.startMs in used }.toMutableList()
        val other = own.filter { it.status != RecordingStatus.SCHEDULED }
        val listed = programmes.filter { fold(it.title) == rule.titleKey }.groupBy { it.startMs }
        for (row in other.filter { it.status == RecordingStatus.RECORDING }) {
            val same = listed[row.programmeStartMs].orEmpty()
            if (same.none { it.stopMs == row.programmeStopMs }) {
                same.maxByOrNull { it.stopMs }?.takeIf { it.stopMs > row.programmeStopMs }?.let { extend += row to it }
            }
        }
        for (p in showings) {
            if (claimed.any { mostlySame(it.startMs, it.stopMs, p.startMs, p.stopMs) }) continue
            val row = other.filter { mostlySame(it.programmeStartMs, it.programmeStopMs, p.startMs, p.stopMs) }
                .minByOrNull { kotlin.math.abs(it.programmeStartMs - p.startMs) }
            if (row == null) add += p
            else if (row.status == RecordingStatus.RECORDING && row.programmeStartMs !in listed && p.stopMs > row.programmeStopMs) {
                extend += row to p
            }
            claimed += p
        }
        return Plan(add, moves, extend)
    }

    private fun similarity(row: RecordingEntity, p: EpgProgrammeEntity): Int {
        val numbered = !row.episode.isNullOrBlank() && !p.episode.isNullOrBlank()
        if (numbered && !row.episode.equals(p.episode, ignoreCase = true)) return -1
        val title = row.title.trim().equals(p.title.trim(), ignoreCase = true)
        val description = !row.description.isNullOrBlank() && row.description == p.description
        return (if (numbered) 4 else 0) + (if (title) 2 else 0) + (if (description) 1 else 0)
    }

    private fun overlapMs(aStart: Long, aStop: Long, bStart: Long, bStop: Long): Long =
        (minOf(aStop, bStop) - maxOf(aStart, bStart)).coerceAtLeast(0)

    private fun mostlySame(aStart: Long, aStop: Long, bStart: Long, bStop: Long): Boolean {
        val overlap = overlapMs(aStart, aStop, bStart, bStop)
        return overlap > 0 && overlap * 2 >= minOf(aStop - aStart, bStop - bStart)
    }

    /** A failed or missed row does not hold on to its showing: moved to later, it can still be recorded. */
    private val CLAIMING = setOf(
        RecordingStatus.SCHEDULED, RecordingStatus.RECORDING, RecordingStatus.COMPLETED, RecordingStatus.CANCELLED,
    )

    /**
     * Rows this rule created that are still to come — what has to be cancelled when the user turns
     * the rule off. A showing already recorded, or being recorded now, is kept: the user asked to
     * stop recording *future* showings, not to throw away last week's.
     */
    fun pendingFor(ruleId: Long, recordings: List<RecordingEntity>): List<RecordingEntity> =
        recordings.filter { it.ruleId == ruleId && it.status == RecordingStatus.SCHEDULED }

    /** `(HD)`, `[S2 E4]`, `(Repeat)` at the very end. */
    private val TRAILING_TAG = Regex("""[\[(][^\[\]()]*[\])]\s*$""")

    /** `- Episode 4`, `: Part 2`, `- Ep. 12` at the very end. */
    private val EPISODE_SUFFIX = Regex(
        """\s*[-–—:]\s*(?:episode|ep\.?|part|pt\.?)\s*\d+\s*$""",
        RegexOption.IGNORE_CASE,
    )

    /** Straight and curly apostrophes, and the prime some feeds use for one. */
    private val APOSTROPHES = Regex("""['‘’ʼ′]""")

    private val PUNCTUATION = Regex("""[^\p{L}\p{N}]+""")
    private val WHITESPACE = Regex("""\s+""")
}
