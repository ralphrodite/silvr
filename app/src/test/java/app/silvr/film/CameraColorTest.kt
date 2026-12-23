package app.silvr.film

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class CameraColorTest {
    private val sensor = floatArrayOf(
        // An XYZ → camera matrix like a phone sensor's (rows: camera R, G, B).
        0.95f, -0.25f, -0.10f,
        -0.45f, 1.30f, 0.15f,
        -0.05f, 0.20f, 0.60f,
    )

    private fun apply(m: FloatArray, v: FloatArray) = FloatArray(3) { r -> m[3 * r] * v[0] + m[3 * r + 1] * v[1] + m[3 * r + 2] * v[2] }

    @Test
    fun whiteStaysWhite() {
        // White-balanced camera white (1, 1, 1) develops to sRGB white.
        assertArrayEquals(floatArrayOf(1f, 1f, 1f), apply(CameraColor.rgbFromCamera(sensor), floatArrayOf(1f, 1f, 1f)), 1e-4f)
    }

    @Test
    fun aPreviewMadeWithTheRawMatrixNeedsNoCorrection() {
        val rgb = CameraColor.rgbFromCamera(sensor)
        assertArrayEquals(CameraColor.IDENTITY, CameraColor.correction(rgb, rgb), 1e-4f)
    }

    @Test
    fun theCorrectionTurnsThePreviewIntoTheDevelop() {
        // A phone CCM with extra saturation: the corrected preview equals the develop's colour.
        val rgb = CameraColor.rgbFromCamera(sensor)
        val vivid = CameraColor.multiply(floatArrayOf(1.3f, -0.2f, -0.1f, -0.15f, 1.3f, -0.15f, -0.1f, -0.2f, 1.3f), rgb)
        val camera = floatArrayOf(0.4f, 0.3f, 0.2f)
        val corrected = apply(CameraColor.correction(rgb, vivid), apply(vivid, camera))
        val developed = apply(rgb, camera)
        for (c in 0 until 3) assertEquals(developed[c], corrected[c], 1e-4f)
    }

    @Test
    fun degenerateMatricesAndNonFiniteGainsNeverProduceNaN() {
        val zeroCal = IlluminantCalibration(2856f, FloatArray(9), 6504f, FloatArray(9))
        val gains = zeroCal.gains(5500)
        assertArrayEquals(floatArrayOf(1f, 1f, 1f), gains, 1e-6f)

        val validCal = IlluminantCalibration(2856f, sensor, 6504f, sensor)
        org.junit.Assert.assertNull(validCal.estimateKelvinAndTint(Float.NaN, 1f, 1f))
        org.junit.Assert.assertNull(validCal.estimateKelvinAndTint(Float.POSITIVE_INFINITY, 1f, 1f))
        org.junit.Assert.assertNull(validCal.estimateKelvinAndTint(1f, Float.POSITIVE_INFINITY, 1f))
        org.junit.Assert.assertNull(CameraColor.invert(FloatArray(9) { Float.NaN }))
    }
}
