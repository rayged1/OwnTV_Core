package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Test
import tv.own.owntv.core.CoreBuildInfo
import tv.own.owntv.core.R

class PlaybackFailureTest {
    @Test
    fun `device specific failures use the host wording`() {
        fun checkMessage(failure: PlaybackFailure, tv: Int, mobile: Int) {
            CoreBuildInfo.tvHome = true
            assertEquals(tv.toString(), failure.describe { id, _ -> id.toString() })
            CoreBuildInfo.tvHome = false
            assertEquals(mobile.toString(), failure.describe { id, _ -> id.toString() })
        }

        val original = CoreBuildInfo.tvHome
        try {
            checkMessage(
                PlaybackFailure.DecoderBusy,
                R.string.player_error_decoder_busy,
                R.string.player_error_decoder_busy_mobile,
            )
            checkMessage(
                PlaybackFailure.DecoderExhausted,
                R.string.multiview_decoder_exhausted,
                R.string.multiview_decoder_exhausted_mobile,
            )
            checkMessage(
                PlaybackFailure.BothEnginesExoFirst,
                R.string.player_error_both_engines_exo_first,
                R.string.player_error_both_engines_exo_first_mobile,
            )
            checkMessage(
                PlaybackFailure.BothEnginesMpvFirst(PlaybackFailure.Channel),
                R.string.player_error_both_engines_mpv_first,
                R.string.player_error_both_engines_mpv_first_mobile,
            )
            checkMessage(
                PlaybackFailure.HardwareFallback("4K"),
                R.string.player_error_hardware_fallback,
                R.string.player_error_hardware_fallback_mobile,
            )
            checkMessage(
                PlaybackFailure.HardwareFormat("4K", "AV1"),
                R.string.player_error_hardware_format,
                R.string.player_error_hardware_format_mobile,
            )
        } finally {
            CoreBuildInfo.tvHome = original
        }
    }
}
