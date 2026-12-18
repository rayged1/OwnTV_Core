package tv.own.owntv.player

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tv.own.owntv.core.drm.InlineClearKeyDrmProvider

/**
 * Media3's provider hands out the same session manager again for an equal licence configuration, and
 * that manager belongs to the first player's playback thread. Each player therefore builds its own
 * provider: two providers must never share a manager.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DrmProviderTest {
    private val item = MediaItem.Builder()
        .setUri("https://example.invalid/live.mpd")
        .setDrmConfiguration(
            MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID)
                .setLicenseUri("https://example.invalid/licence")
                .setMultiSession(true)
                .build(),
        )
        .build()

    @Test
    fun `two players never share a licence-server session manager`() {
        val first = InlineClearKeyDrmProvider(DefaultHttpDataSource.Factory())
        val second = InlineClearKeyDrmProvider(DefaultHttpDataSource.Factory())
        assertNotSame(first.get(item), second.get(item))
    }

    @Test
    fun `one player keeps its own manager for an unchanged licence`() {
        val provider = InlineClearKeyDrmProvider(DefaultHttpDataSource.Factory())
        assertSame(provider.get(item), provider.get(item))
    }
}
