package tv.own.owntv.core.settings

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tv.own.owntv.core.settings.SettingsRepository.Keys

/** The player's remote-button options: unset is today's behaviour, and every choice survives a write. */
class PlayerRemoteOptionsPrefsTest {

    @Test
    fun `nothing stored reads as the player's own behaviour`() {
        val options = readPlayerRemoteOptions(emptyPreferences())
        assertEquals(PlayerRemoteOptions(), options)
        assertEquals(PlayerHoldOkAction.OFF, options.holdOk)
        assertEquals(PlayerShortOkAction.SHOW_CONTROLS, options.shortOk)
        assertEquals(false, options.swapChannelKeys)
        assertEquals(true, options.numberKeysTune)
        assertEquals(PlayerDpadUpDownAction.ZAP, options.dpadUpDown)
    }

    @Test
    fun `every field round-trips`() {
        val chosen = PlayerRemoteOptions(
            holdOk = PlayerHoldOkAction.PROGRAMME_INFO,
            shortOk = PlayerShortOkAction.GUIDE,
            swapChannelKeys = true,
            numberKeysTune = false,
            dpadUpDown = PlayerDpadUpDownAction.CONTROLS_AND_HISTORY,
        )
        val prefs = mutablePreferencesOf()
        writePlayerRemoteOptions(prefs, chosen)
        assertEquals(chosen, readPlayerRemoteOptions(prefs))
    }

    @Test
    fun `an update keeps typing as the two older switches had it`() {
        for (show in listOf(null, true, false)) for (type in listOf(null, true, false)) {
            val prefs = mutablePreferencesOf()
            show?.let { prefs[Keys.DIRECT_TUNE] = it }
            type?.let { prefs[Keys.PLAYER_NUMBER_KEYS_TUNE] = it }
            assertEquals("show=$show type=$type", (show ?: true) && (type ?: true), readNumberKeysTune(prefs))
        }
    }

    @Test
    fun `showing and typing no longer change each other`() {
        val prefs = mutablePreferencesOf()
        writeShowChannelNumbers(prefs, false)
        assertEquals(false, prefs[Keys.DIRECT_TUNE])
        assertEquals("typing stays on", true, readNumberKeysTune(prefs))

        val off = mutablePreferencesOf(Keys.DIRECT_TUNE to false)
        writeShowChannelNumbers(off, true)
        assertEquals("typing stays off", false, readNumberKeysTune(off))
        writePlayerRemoteOptions(off, readPlayerRemoteOptions(off).copy(numberKeysTune = true))
        writeShowChannelNumbers(off, false)
        assertEquals(true, readNumberKeysTune(off))
    }

    @Test
    fun `an older backup brings the typing its device had`() {
        fun restored(json: String, vararg here: androidx.datastore.preferences.core.Preferences.Pair<*>) =
            mutablePreferencesOf(*here).also { restoreNumberKeysTune(it, org.json.JSONObject(json)) }.let(::readNumberKeysTune)
        val typingOn = Keys.TYPE_CHANNEL_NUMBERS to true
        assertEquals(false, restored("""{"direct_tune":false}""", typingOn))
        assertEquals(false, restored("""{"direct_tune":true,"player_number_keys_tune":false}""", typingOn))
        assertEquals(true, restored("""{"direct_tune":true}""", Keys.TYPE_CHANNEL_NUMBERS to false))
        assertEquals("a file that says nothing changes nothing", false, restored("{}", Keys.TYPE_CHANNEL_NUMBERS to false))
        // A newer file was imported key by key before this runs.
        assertEquals(true, restored("""{"direct_tune":false,"type_channel_numbers":true}""", typingOn))
    }

    @Test
    fun `a name this build does not know falls back to the default`() {
        val prefs = mutablePreferencesOf(Keys.PLAYER_HOLD_OK to "TELETEXT", Keys.PLAYER_SHORT_OK to "MENU", Keys.PLAYER_DPAD_UP_DOWN to "VOLUME")
        val options = readPlayerRemoteOptions(prefs)
        assertEquals(PlayerHoldOkAction.OFF, options.holdOk)
        assertEquals(PlayerShortOkAction.SHOW_CONTROLS, options.shortOk)
        assertEquals(PlayerDpadUpDownAction.ZAP, options.dpadUpDown)
    }

    @Test
    fun `a restored choice must be one this build has`() {
        assertNull(SettingsImportRules.string("player_hold_ok", "TELETEXT"))
        assertEquals("GUIDE", SettingsImportRules.string("player_hold_ok", "GUIDE"))
        assertNull(SettingsImportRules.string("player_short_ok", "MENU"))
        assertEquals("CHANNEL_LIST", SettingsImportRules.string("player_short_ok", "CHANNEL_LIST"))
        assertNull(SettingsImportRules.string("player_dpad_up_down", "VOLUME"))
        assertEquals("DISABLED", SettingsImportRules.string("player_dpad_up_down", "DISABLED"))
    }
}
