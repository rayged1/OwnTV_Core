package tv.own.owntv.core.settings

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import tv.own.owntv.core.settings.SettingsRepository.Keys

/** Reads [PlayerRemoteOptions] from the settings file; anything missing or unknown is its default. */
internal fun readPlayerRemoteOptions(prefs: Preferences): PlayerRemoteOptions = PlayerRemoteOptions(
    holdOk = PlayerHoldOkAction.fromName(prefs[Keys.PLAYER_HOLD_OK]),
    shortOk = PlayerShortOkAction.fromName(prefs[Keys.PLAYER_SHORT_OK]),
    swapChannelKeys = prefs[Keys.PLAYER_SWAP_CHANNEL_KEYS] ?: false,
    numberKeysTune = readNumberKeysTune(prefs),
    dpadUpDown = PlayerDpadUpDownAction.fromName(prefs[Keys.PLAYER_DPAD_UP_DOWN]),
)

/**
 * Whether number keys type a channel number. Until [Keys.TYPE_CHANNEL_NUMBERS] is written, the answer is
 * what the two older switches gave together: typing worked only with channel numbers shown as well.
 */
internal fun readNumberKeysTune(prefs: Preferences): Boolean =
    prefs[Keys.TYPE_CHANNEL_NUMBERS] ?: ((prefs[Keys.DIRECT_TUNE] ?: true) && (prefs[Keys.PLAYER_NUMBER_KEYS_TUNE] ?: true))

/** Shows or hides channel numbers, leaving typing as it is: its older value was tied to this switch. */
internal fun writeShowChannelNumbers(prefs: MutablePreferences, show: Boolean) {
    prefs[Keys.TYPE_CHANNEL_NUMBERS] = readNumberKeysTune(prefs)
    prefs[Keys.DIRECT_TUNE] = show
}

/**
 * After a restore of [backup]: a file from before showing and typing were separate switches brings the
 * typing its device had. Without this, a value already stored here would hide what the file says.
 */
internal fun restoreNumberKeysTune(prefs: MutablePreferences, backup: org.json.JSONObject) {
    val (show, type) = Keys.DIRECT_TUNE.name to Keys.PLAYER_NUMBER_KEYS_TUNE.name
    if (backup.has(Keys.TYPE_CHANNEL_NUMBERS.name) || !(backup.has(show) || backup.has(type))) return
    prefs[Keys.TYPE_CHANNEL_NUMBERS] = backup.optBoolean(show, true) && backup.optBoolean(type, true)
}

/** Writes every field of [options], so a backup carries the whole choice. */
internal fun writePlayerRemoteOptions(prefs: MutablePreferences, options: PlayerRemoteOptions) {
    prefs[Keys.PLAYER_HOLD_OK] = options.holdOk.name
    prefs[Keys.PLAYER_SHORT_OK] = options.shortOk.name
    prefs[Keys.PLAYER_SWAP_CHANNEL_KEYS] = options.swapChannelKeys
    prefs[Keys.TYPE_CHANNEL_NUMBERS] = options.numberKeysTune
    prefs[Keys.PLAYER_DPAD_UP_DOWN] = options.dpadUpDown.name
}
