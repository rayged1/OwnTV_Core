package tv.own.owntv.player

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.video.VideoFrameReleaseHelper
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Free frame timing: Media3 builds no vsync sampler, and nothing else loses the display. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FreeFrameTimingTest {
    private val app: Context = RuntimeEnvironment.getApplication()
    private val context = OwnTVRenderersFactory.DisplayHidingContext(app)

    @Test fun theDisplayIsHiddenOnlyWhileAsked() {
        assertNotNull(context.getSystemService(Context.DISPLAY_SERVICE))
        context.hideDisplay = true
        assertNull(context.getSystemService(Context.DISPLAY_SERVICE))
        assertNotNull("other services stay", context.getSystemService(Context.AUDIO_SERVICE))
        context.hideDisplay = false
        assertNotNull(context.getSystemService(Context.DISPLAY_SERVICE))
    }

    @Test fun theRendererKeepsTheWrapperAsItsApplicationContext() {
        assertSame(context, context.applicationContext)
    }

    /**
     * Media3's side of the contract, pinned so an update that moves the sampler's construction fails
     * here instead of quietly lining frames up again.
     */
    @Test fun mediaThreeBuildsNoSamplerWhileTheDisplayIsHidden() {
        assertNull(samplerAfterStart(hidden = true))
        assertNotNull("the setting off: lined up as before", samplerAfterStart(hidden = false))
    }

    private fun samplerAfterStart(hidden: Boolean): Any? {
        val helper = VideoFrameReleaseHelper(context)
        context.hideDisplay = hidden
        try {
            helper.onStarted()
        } finally {
            context.hideDisplay = false
        }
        val sampler = VideoFrameReleaseHelper::class.java.getDeclaredField("vsyncSampler")
            .apply { isAccessible = true }.get(helper)
        helper.onStopped()
        return sampler
    }
}
