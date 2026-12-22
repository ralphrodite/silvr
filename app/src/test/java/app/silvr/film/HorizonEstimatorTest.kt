package app.silvr.film

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.abs
import kotlin.math.tan
import kotlin.random.Random

class HorizonEstimatorTest {

    private fun renderSkewedScene(width: Int, height: Int, tiltDeg: Double): IntArray {
        val slope = tan(Math.toRadians(tiltDeg))
        val cx = width / 2.0
        val cy = height / 2.0
        return IntArray(width * height) { i ->
            val x = i % width
            val y = i / width
            // Rigid counter-clockwise scene roll by tiltDeg requires clockwise +tiltDeg straighten:
            // horizon y = cy - (x - cx) * slope, plus a perpendicular wall x = cx + (y - cy) * slope.
            val horizonY = cy - (x - cx) * slope
            val wallX = cx + (y - cy) * slope
            val luma = when {
                y < horizonY && x < wallX -> 220
                y < horizonY -> 175
                x < wallX -> 55
                else -> 35
            }
            (0xFF shl 24) or (luma shl 16) or (luma shl 8) or luma
        }
    }

    @Test
    fun clockwiseTiltCorrectionLevelsPositiveAndNegativeHorizons() {
        val cwNeeded = estimateHorizonTilt(renderSkewedScene(256, 256, 6.0), 256, 256)
        assertEquals(6.0f, cwNeeded, 0.7f)

        val ccwNeeded = estimateHorizonTilt(renderSkewedScene(256, 256, -4.5), 256, 256)
        assertEquals(-4.5f, ccwNeeded, 0.7f)
    }

    @Test
    fun flatAndChaoticTexturesStayNearZero() {
        val flat = IntArray(128 * 128) { 0xFF808080.toInt() }
        assertEquals(0f, estimateHorizonTilt(flat, 128, 128), 1e-4f)

        val rng = Random(42)
        val noisy = IntArray(160 * 160) {
            val v = rng.nextInt(256)
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val noiseAngle = estimateHorizonTilt(noisy, 160, 160)
        assertEquals(0f, abs(noiseAngle), 0.1f)
    }
}
