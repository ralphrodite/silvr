package app.silvr.film

import org.junit.Assert.assertEquals
import org.junit.Test

/** The HLG source's curve and colour conversions match BT.2100 and BT.2020. */
class HlgTest {
    @Test
    fun theConstantsAreBt2100s() {
        assertEquals(0.28466892, Hlg.B, 1e-8)
        assertEquals(0.55991073, Hlg.C, 1e-8)
    }

    @Test
    fun theInverseCurveMeetsItsKnownPoints() {
        assertEquals(0.0, Hlg.inverseOetf(0.0), 1e-12)
        // The gamma and log segments meet at half signal, a twelfth of the scene's peak.
        assertEquals(1.0 / 12.0, Hlg.inverseOetf(0.5), 1e-9)
        assertEquals(1.0 / 12.0, (kotlin.math.exp((0.5 - Hlg.C) / Hlg.A) + Hlg.B) / 12.0, 1e-6)
        assertEquals(1.0, Hlg.inverseOetf(1.0), 1e-5)
    }

    @Test
    fun theInverseUndoesTheCurve() {
        for (i in 0..100) {
            val s = i / 100.0
            assertEquals(s, Hlg.oetf(Hlg.inverseOetf(s)), 1e-9)
        }
    }

    @Test
    fun referenceWhiteLandsAtOne() {
        // BT.2408: 75% HLG signal is 0.265 of the scene's peak.
        assertEquals(0.26496, Hlg.inverseOetf(Hlg.REFERENCE_WHITE_SIGNAL), 1e-5)
        assertEquals(3.774, Hlg.referenceWhiteGain, 1e-3)
    }

    @Test
    fun bt2020WhiteStaysWhiteInSrgb() {
        val m = Hlg.BT2020_TO_SRGB
        for (r in 0 until 3) assertEquals(1f, m[3 * r] + m[3 * r + 1] + m[3 * r + 2], 1e-4f)
    }

    @Test
    fun limitedRangeYuvMapsBlackWhiteAndPrimaries() {
        fun code(v: Int) = v / 1023f
        assertRgb(floatArrayOf(0f, 0f, 0f), Hlg.yuvToRgb(code(64), code(512), code(512)))
        assertRgb(floatArrayOf(1f, 1f, 1f), Hlg.yuvToRgb(code(940), code(512), code(512)))
        // BT.2020 red, R'G'B' (1, 0, 0): Y' = Kr, Cb = -Kr / 1.8814, Cr = 0.5.
        val kr = 0.2627f
        val y = 64f + 876f * kr
        val cb = 512f + 896f * (-kr / (2f * (1f - 0.0593f)))
        val cr = 512f + 896f * 0.5f
        assertRgb(floatArrayOf(1f, 0f, 0f), Hlg.yuvToRgb(y / 1023f, cb / 1023f, cr / 1023f))
    }

    private fun assertRgb(expected: FloatArray, actual: FloatArray) {
        for (c in 0 until 3) assertEquals("channel $c", expected[c], actual[c], 1e-3f)
    }
}
