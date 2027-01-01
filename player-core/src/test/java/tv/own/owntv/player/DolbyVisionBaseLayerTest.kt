package tv.own.owntv.player

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DolbyVisionBaseLayerTest {
    private fun dolbyVision(codecs: String?) = Format.Builder()
        .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).setCodecs(codecs).setWidth(3840).setHeight(2160).build()

    @Test
    fun profile7IsOfferedAsItsHevcBaseLayer() {
        for (codecs in listOf("dvhe.07.06", "dvh1.07.06")) {
            val base = DolbyVisionBaseLayer.of(dolbyVision(codecs))!!
            assertEquals(MimeTypes.VIDEO_H265, base.sampleMimeType)
            assertNull(base.codecs)
            assertEquals(3840, base.width)
        }
    }

    @Test
    fun otherFormatsAreLeftToMedia3() {
        // 5 has no base layer an HEVC decoder can show; Media3 handles 8 itself.
        for (codecs in listOf("dvhe.05.06", "dvhe.08.06", null)) assertNull(DolbyVisionBaseLayer.of(dolbyVision(codecs)))
        assertNull(DolbyVisionBaseLayer.of(Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265).setCodecs("hvc1.2.4.L153").build()))
    }
}
