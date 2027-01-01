package tv.own.owntv.core.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.settings.SettingsRepository.CatchupPlayer

class CatchupPlaybackTest {

    private val day = 24L * 60 * 60 * 1000
    private val now = 1_700_000_000_000L

    private fun channel(days: Int, catchup: Boolean = true) =
        ChannelEntity(id = 1, sourceId = 1, name = "One", streamUrl = "http://x/1.ts", catchup = catchup, catchupDays = days)

    @Test
    fun aPlaylistWithoutANumberOfDaysGetsTheSharedDefault() {
        assertEquals(DEFAULT_CATCHUP_DAYS, CatchupWindow.days(0))
        assertEquals(DEFAULT_CATCHUP_DAYS, CatchupWindow.days(-3))
        assertEquals(2, CatchupWindow.days(2))
        assertEquals(MAX_CATCHUP_DAYS, CatchupWindow.days(99_999))
    }

    @Test
    fun aProgrammeFromDaysAgoReplaysWhenThePlaylistGivesNoNumber() {
        assertTrue(CatchupWindow.canReplay(channel(0), now - 6 * day, now))
        assertFalse(CatchupWindow.canReplay(channel(0), now - 8 * day, now))
    }

    @Test
    fun thePlaylistsOwnNumberIsTheLimit() {
        assertTrue(CatchupWindow.canReplay(channel(2), now - 2 * day, now))
        assertFalse(CatchupWindow.canReplay(channel(2), now - 2 * day - 1, now))
    }

    @Test
    fun onlyAProgrammeThatHasBegunOnAChannelWithAnArchive() {
        assertTrue(CatchupWindow.canReplay(channel(1), now, now))
        assertFalse(CatchupWindow.canReplay(channel(1), now + 1, now))
        assertFalse(CatchupWindow.canReplay(channel(7, catchup = false), now - day, now))
    }

    @Test
    fun theSettingDecidesExceptForAProtectedChannel() {
        CatchupPlayer.entries.forEach { assertEquals(it, CatchupPlayback.choose(it, drmProtected = false)) }
        CatchupPlayer.entries.forEach { assertEquals(CatchupPlayer.INTERNAL, CatchupPlayback.choose(it, drmProtected = true)) }
    }
}
