package tv.own.owntv.core.settings

import tv.own.owntv.core.backup.AddressSecrets
import tv.own.owntv.core.player.MiniPlayerPosition
import tv.own.owntv.core.sports.SportsCatalog
import tv.own.owntv.core.sports.SportsConfig
import tv.own.owntv.core.sports.SportsRefreshPolicy
import tv.own.owntv.core.sports.model.League

/**
 * What a restored setting may be. The Settings screens can only ever write values in range, but a
 * backup is a file — written by another build, or edited by hand — and its values used to be applied
 * unchecked. A seek step of 0 broke seeking outright. Null means "skip it, keep this device's value".
 *
 * Keyed by preference name, the same name the backup file uses.
 */
internal object SettingsImportRules {

    /** The player's own audio-delay range (its HUD stepper stops at ±5 s). */
    const val AUDIO_DELAY_LIMIT_MS = 5_000

    /** Sanity bounds for an imported subtitle scale — far wider than any stepper, narrow enough that a
     *  corrupt value cannot draw subtitles invisibly small or larger than the screen. */
    const val SUB_SCALE_MIN = 0.25
    const val SUB_SCALE_MAX = 4.0

    /** How far a guide or a provider's clock can be set off: every time zone there is. */
    val CLOCK_OFFSET_MINUTES = -12 * 60..14 * 60

    const val MAX_PREROLL_SECS = 30

    /** Settings that hold a server's address; without a backup password it is written without its account. */
    val ADDRESSES = setOf("dns_doh_url", "metadata_server_url", "open_subtitles_server_url")

    /** The numbers that are read as they are stored, with the range their settings row offers. */
    private val ranges = mapOf(
        "focus_highlight_width" to 1..6,
        "gesture_sensitivity_pct" to 50..200,
        "guide_density_pct" to 70..130,
        // -1 follows the device's caption style.
        "sub_bg_opacity" to -1..100,
        "vod_grid_columns" to 0..12,
        "epg_offset_minutes" to CLOCK_OFFSET_MINUTES,
        "catchup_offset_minutes" to CLOCK_OFFSET_MINUTES,
    )

    fun int(name: String, v: Int): Int? = when (name) {
        "seek_step_sec" -> v.takeIf { it in SeekSteps.SEEK_CHOICES }
        "live_rewind_step_sec" -> v.takeIf { it in SeekSteps.LIVE_REWIND_CHOICES }
        "audio_delay_ms" -> v.coerceIn(-AUDIO_DELAY_LIMIT_MS, AUDIO_DELAY_LIMIT_MS)
        // Another port is another server, so a wrong one is left out rather than moved to the nearest.
        "proxy_port" -> v.takeIf { it in 0..65_535 }
        "dns_port" -> v.takeIf { it in 1..65_535 }
        else -> ranges[name]?.let { v.coerceIn(it) } ?: v
    }

    /** Named presets must name one this build has; the readers would fall back anyway, but silently. */
    fun string(name: String, v: String): String? = when (name) {
        "live_latency_mode" -> v.takeIf { value -> LiveLatency.entries.any { it.name == value } }
        "mini_player_position" -> v.takeIf { value -> MiniPlayerPosition.entries.any { it.name == value } }
        "player_hold_ok" -> v.takeIf { value -> PlayerHoldOkAction.entries.any { it.name == value } }
        "player_short_ok" -> v.takeIf { value -> PlayerShortOkAction.entries.any { it.name == value } }
        "player_dpad_up_down" -> v.takeIf { value -> PlayerDpadUpDownAction.entries.any { it.name == value } }
        "skip_intro", "skip_recap", "skip_credits", "skip_preview" ->
            v.takeIf { value -> tv.own.owntv.core.skip.SkipMode.entries.any { it.name == value } }
        in ADDRESSES -> v.takeUnless { AddressSecrets.isMasked(it) }
        "skip_button_show" -> v.takeIf { value -> tv.own.owntv.core.skip.SkipButtonShow.entries.any { it.name == value } }
        else -> v
    }

    /** The subtitle scales: a zero, negative or non-finite multiplier draws nothing (or everything). */
    fun float(v: Double): Float? =
        v.takeIf { it.isFinite() && it > 0 }?.coerceIn(SUB_SCALE_MIN, SUB_SCALE_MAX)?.toFloat()

    // --- Settings → Sports (per-profile `sports_config_<id>`, read through these on every load) ---

    /** Live refresh: 30, 60, 90 or 120 s; anything else is the default. */
    fun sportsLiveRefresh(v: Int): Int = SportsRefreshPolicy.liveSeconds(v)

    fun sportsReminderLead(v: Int): Int =
        v.takeIf { it in SportsConfig.REMINDER_LEAD_CHOICES } ?: SportsConfig.DEFAULT_REMINDER_LEAD_MINUTES

    /** Calendar refresh: one of the stepper's days; anything else is the default. */
    fun sportsCalendarRefresh(v: Int): Int =
        v.takeIf { it in SportsConfig.CALENDAR_REFRESH_CHOICES } ?: SportsConfig.DEFAULT_CALENDAR_REFRESH_DAYS

    fun sportsFindChannels(v: Int): Int =
        v.takeIf { it in SportsConfig.FIND_CHANNELS_CHOICES } ?: SportsConfig.DEFAULT_FIND_CHANNELS_MINUTES

    /** Only leagues this build can fetch, or this profile [added]; one from a newer build's catalogue is dropped. */
    fun sportsLeagues(keys: List<String>, added: List<League> = emptyList()): List<String> =
        keys.filter { k -> SportsCatalog.isBuiltIn(k) || added.any { it.key == k } }.distinct()

    /**
     * Added leagues that can be used: named, not in the catalogue already, and with an id that is nothing
     * but an id, because it goes into the address of every request.
     */
    fun sportsAddedLeagues(leagues: List<League>): List<League> = leagues
        .filter { it.name.isNotBlank() && LEAGUE_ID.matches(it.slug) && !SportsCatalog.isBuiltIn(it.key) }
        .distinctBy { it.key }.take(SportsConfig.MAX_ADDED_LEAGUES)

    private val LEAGUE_ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,59}")

    /**
     * Play counts: positive, named, and only the [SportsConfig.MAX_PLAYED] most played — a backup
     * cannot grow the blob without bound.
     */
    fun sportsPlayed(map: Map<String, tv.own.owntv.core.sports.Played>): Map<String, tv.own.owntv.core.sports.Played> =
        map.filter { (k, p) -> k.isNotBlank() && p.count > 0 && p.name.isNotBlank() }
            .entries.sortedByDescending { it.value.count }.take(SportsConfig.MAX_PLAYED)
            .associate { it.key to it.value }

    /** Playlist ids: positive only. */
    fun sportsSources(ids: List<Long>): Set<Long> = ids.filter { it > 0 }.toSet()

    /** Language and country codes: letters only, of the given [length], upper-cased. */
    fun sportsCodes(codes: List<String>, length: Int): Set<String> =
        codes.map { it.trim().uppercase() }.filter { c -> c.length == length && c.all { it in 'A'..'Z' } }.toSet()
}
