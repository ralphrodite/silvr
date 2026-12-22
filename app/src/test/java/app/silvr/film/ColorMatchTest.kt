package app.silvr.film

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

class ColorMatchTest {
    private fun srgb(linear: Double): Int {
        val v = if (linear <= 0.0031308) linear * 12.92 else 1.055 * linear.pow(1 / 2.4) - 0.055
        return (v * 255).roundToInt().coerceIn(0, 255)
    }

    private fun image(gain: Double = 1.0, red: Double = 1.0) = IntArray(64 * 48) { i ->
        val base = 0.03 + 0.25 * (i % 64) / 64.0 + 0.1 * (i / 64) / 48.0
        val r = srgb(base * gain * red); val g = srgb(base * gain); val b = srgb(base * gain * 0.8)
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    @Test
    fun theSameImageMatches() {
        val m = ColorMatch.compare(image(), image())!!
        assertEquals(0f, m.ev, 1e-4f)
        assertEquals(0f, m.deltaE, 1e-4f)
        assertEquals(0f, m.deltaE00, 1e-4f)
        assertEquals(1f, m.ssim, 1e-4f)
        assertEquals(1f, m.chroma, 1e-4f)
    }

    @Test
    fun aStopBrighterReadsAsPlusOneEv() {
        val m = ColorMatch.compare(image(), image(gain = 2.0))!!
        assertEquals(1f, m.ev, 0.05f)
        assertTrue(m.deltaE > 5f)
    }

    @Test
    fun aRedderDevelopShowsAsPositiveA() {
        val m = ColorMatch.compare(image(), image(red = 1.3))!!
        assertTrue("cast a* ${m.castA}", m.castA > 3f)
    }

    @Test
    fun ciede2000MatchesSharmaReferencePairs() {
        // Sharma, Wu, Dalal (2005) supplementary test data: Pairs 1 and 2.
        assertEquals(0.0, ColorMatch.ciede2000(50.0, 0.0, 0.0, 50.0, 0.0, 0.0), 1e-9)
        assertEquals(2.0425, ColorMatch.ciede2000(50.0, 2.6772, -79.7751, 50.0, 0.0, -82.7485), 1e-4)
        assertEquals(2.8615, ColorMatch.ciede2000(50.0, 3.1571, -77.2803, 50.0, 0.0, -82.7485), 1e-4)
    }

    @Test
    fun alignedComparisonFindsTranslationShiftAndHighSsim() {
        val w = 96
        val h = 64
        fun pixel(x: Int, y: Int): Int {
            val base = 0.08 + 0.14 * (x / w.toDouble()) + 0.07 * sin(x * 0.25) * cos(y * 0.21)
            val r = srgb(base * 1.1)
            val g = srgb(base)
            val b = srgb(base * 0.85)
            return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val vf = IntArray(w * h) { i -> pixel(i % w, i / w) }
        // Place pattern(x - 2, y + 1) into develop so develop(x + 2, y - 1) matches vf(x, y).
        val dev = IntArray(w * h) { i -> pixel(i % w - 2, i / w + 1) }

        val m = ColorMatch.compare(vf, dev, w, h)!!
        assertEquals(2, m.shiftX)
        assertEquals(-1, m.shiftY)
        assertEquals(0f, m.deltaE00, 1e-3f)
        assertEquals(1f, m.ssim, 1e-4f)
    }

    @Test
    fun zonalExposureDistinguishesShadowAndHighlightLift() {
        val w = 48
        val h = 48
        fun bandImage(shadowGain: Double, midGain: Double, highGain: Double) = IntArray(w * h) { i ->
            val y = i / w
            val linear = when {
                y < 16 -> 0.03 * shadowGain // L* ~ 20 (shadow band)
                y < 32 -> 0.18 * midGain    // L* ~ 50 (midtone band)
                else -> 0.65 * highGain     // L* ~ 84 (highlight band)
            }
            val c = srgb(linear)
            (0xFF shl 24) or (c shl 16) or (c shl 8) or c
        }

        val vf = bandImage(1.0, 1.0, 1.0)
        val dev = bandImage(shadowGain = 2.0, midGain = 1.0, highGain = 0.5.pow(0.5)) // +1 EV, 0 EV, -0.5 EV
        val m = ColorMatch.compare(vf, dev, w, h)!!

        assertEquals(1.0f, m.shadowEv, 0.08f)
        assertEquals(0.0f, m.midtoneEv, 0.05f)
        assertEquals(-0.5f, m.highlightEv, 0.08f)
    }
}
