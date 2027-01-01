package tv.own.owntv.core.settings

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.model.MediaType

/** A file on the drive opens in the player chosen for the section it came from. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExternalPlayerForFileTest {

    @Test
    fun `episodes follow Series, recordings follow Live TV, films follow Movies`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val settings = SettingsRepository(context, LocaleStore(context.getSharedPreferences("locale", 0), null))
        settings.setExternalPlayer(SettingsRepository.ExternalPlayerSection.MOVIES, true)
        settings.setExternalPlayer(SettingsRepository.ExternalPlayerSection.SERIES, false)
        settings.setExternalPlayer(SettingsRepository.ExternalPlayerSection.LIVE_TV, false)

        assertEquals(true, settings.externalPlayerFor(MediaType.MOVIE).first())
        assertEquals(false, settings.externalPlayerFor(MediaType.EPISODE).first())
        assertEquals(false, settings.externalPlayerFor(MediaType.SERIES).first())
        assertEquals(false, settings.externalPlayerFor(MediaType.LIVE).first())
    }
}
