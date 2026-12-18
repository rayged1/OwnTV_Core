package tv.own.owntv.core.epg

import org.junit.Assert.assertEquals
import org.junit.Test

class GuideIdVariantsTest {
    private val wanted = setOf("3sat.de@sd", "3sat.de@hd", "ard.de", "srf1.ch@schweiz", "zdf.de@sd", "arte.de@4k")
    private val byBase = GuideIdVariants.byBase(wanted)

    private fun targets(key: String, listed: Set<String> = emptySet()) =
        GuideIdVariants.targets(key, wanted, byBase, listed)

    @Test
    fun `a guide id without the playlist's quality tag fills every tagged channel`() {
        assertEquals(listOf("3sat.de@sd", "3sat.de@hd"), targets("3sat.de"))
        assertEquals(listOf("arte.de@4k"), targets("arte.de"))
    }

    @Test
    fun `a regional tag is a schedule of its own and is never filled from its base`() {
        assertEquals(emptyList<String>(), targets("srf1.ch"))
        assertEquals(listOf("srf1.ch@schweiz"), targets("srf1.ch@schweiz"))
    }

    @Test
    fun `a tagged id the guide lists itself keeps its own programmes`() {
        assertEquals(listOf("zdf.de@sd"), targets("zdf.de@sd", listed = setOf("zdf.de", "zdf.de@sd")))
        assertEquals(emptyList<String>(), targets("zdf.de", listed = setOf("zdf.de", "zdf.de@sd")))
    }

    @Test
    fun `exact ids and ids nobody wants are unchanged`() {
        assertEquals(listOf("ard.de"), targets("ard.de"))
        assertEquals(emptyList<String>(), targets("kika.de"))
        assertEquals(listOf("kika.de"), GuideIdVariants.targets("kika.de", null, byBase, emptySet()))
    }

    @Test
    fun `a base wanted by itself is kept alongside its variants`() {
        val both = setOf("3sat.de", "3sat.de@sd")
        assertEquals(listOf("3sat.de", "3sat.de@sd"), GuideIdVariants.targets("3sat.de", both, GuideIdVariants.byBase(both), emptySet()))
    }
}
