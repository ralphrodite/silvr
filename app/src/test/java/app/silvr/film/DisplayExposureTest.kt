package app.silvr.film

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayExposureTest {
    private fun ByteArray.code(i: Int) = this[i].toInt() and 0xFF

    @Test
    fun noExposureChangesNothing() {
        val lut = DisplayExposure.lut(0f)
        for (c in 0..255) assertEquals(c, lut.code(c))
    }

    @Test
    fun blackStaysBlackAndWhiteEndsAtWhite() {
        for (ev in listOf(0.5f, 0.9f, 2.9f, 4f)) {
            val lut = DisplayExposure.lut(ev)
            assertEquals(0, lut.code(0))
            assertEquals(255, lut.code(255))
            for (c in 1..255) assertTrue("ev $ev code $c", lut.code(c) >= lut.code(c - 1))
        }
    }

    @Test
    fun midGreyComesBackUnderTheShoulder() {
        // 18% grey is sRGB code 118; a RAW HDR merge holds it 2.9 EV down (+0.9 calibration, +2 headroom).
        val under = DisplayExposure.lut(-2.9f).code(118)
        assertEquals(118.0, DisplayExposure.lut(2.9f).code(under).toDouble(), 3.0)
    }

    @Test
    fun highlightsRollOffInsteadOfClipping() {
        // Two stops up, codes from 137 (a quarter of full scale) would all clip; the shoulder keeps them apart.
        val lut = DisplayExposure.lut(2f)
        val codes = (137..255).map { lut.code(it) }.toSet()
        assertTrue("${codes.size} distinct", codes.size > 15)
        // And below the knee nothing is compressed: 0.1 linear (code 89) is exactly two stops up.
        assertEquals(89.0, DisplayExposure.lut(-2f).code(lut.code(89)).toDouble(), 2.0)
    }

    @Test
    fun appliesToColourNotAlpha() {
        val rgba = byteArrayOf(10, 20, 30, 77)
        DisplayExposure.apply(rgba, 1, DisplayExposure.lut(1f))
        assertEquals(77, rgba[3].toInt())
        assertTrue(rgba[0] > 10 && rgba[1] > 20 && rgba[2] > 30)
    }
}
