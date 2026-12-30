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

    @Test
    fun correctionPreservesNeutralWhiteWhenHalCcmRowsAreUnnormalized() {
        val rgb = CameraColor.rgbFromCamera(sensor)
        // Simulate a front-camera HAL CCM whose rows don't sum to 1 (warm R bias 1.08, cool B 0.92).
        val unnormalizedCcm = floatArrayOf(
            rgb[0] * 1.08f, rgb[1] * 1.08f, rgb[2] * 1.08f,
            rgb[3] * 1.00f, rgb[4] * 1.00f, rgb[5] * 1.00f,
            rgb[6] * 0.92f, rgb[7] * 0.92f, rgb[8] * 0.92f,
        )
        val corr = CameraColor.correction(rgb, unnormalizedCcm)
        val neutralOut = apply(corr, floatArrayOf(1f, 1f, 1f))
        assertArrayEquals("Neutral white must stay neutral regardless of HAL CCM row scaling", floatArrayOf(1f, 1f, 1f), neutralOut, 1e-4f)
    }

    @Test
    fun correctionGuardsAgainstPlaceholderIdentityHalCcm() {
        val rgb = CameraColor.rgbFromCamera(sensor)
        assertArrayEquals(
            "Placeholder identity CCM in FAST mode must not double-apply rgbFromCamera",
            CameraColor.IDENTITY,
            CameraColor.correction(rgb, CameraColor.IDENTITY),
            1e-5f,
        )
    }

    @Test
    fun developedRgbFromCameraPreservesWhiteAndMatchesD65Endpoint() {
        val cmA = floatArrayOf(1.5315f, -0.4696f, -0.2151f, -0.4762f, 1.4453f, 0.0067f, -0.0717f, 0.2387f, 0.2330f)
        val cmD65 = floatArrayOf(0.6668f, -0.1589f, -0.0857f, -0.5739f, 1.3898f, 0.1430f, -0.1379f, 0.2652f, 0.6036f)
        val cal = IlluminantCalibration.ordered(2856f, cmA, 6504f, cmD65)

        assertArrayEquals(cal.ccm(6504), cal.developedRgbFromCamera(6504f), 1e-4f)
        for (k in floatArrayOf(2856f, 3400f, 4500f, 6504f, 8000f)) {
            val m = cal.developedRgbFromCamera(k)
            assertArrayEquals("white stays white at ${k}K", floatArrayOf(1f, 1f, 1f), apply(m, floatArrayOf(1f, 1f, 1f)), 1e-3f)
        }
    }

    @Test
    fun fromMatricesSupportsSingleIlluminantCodes18And19AndCameraCalibration() {
        assertEquals(4874f, IlluminantCalibration.kelvinForIlluminantCode(18)!!, 0.1f)
        assertEquals(6774f, IlluminantCalibration.kelvinForIlluminantCode(19)!!, 0.1f)

        // Single-illuminant front camera with non-identity factory CameraCalibration (R 0.85, B 1.20).
        val camCal = floatArrayOf(
            0.85f, 0f, 0f,
            0f, 1.00f, 0f,
            0f, 0f, 1.20f,
        )
        val cal = IlluminantCalibration.fromMatrices(k1 = 6504f, cm1 = sensor, cal1 = camCal)
        org.junit.Assert.assertNotNull("Single-illuminant sensor must still build IlluminantCalibration", cal)
        val wp3200 = LabWhiteBalance.whitepoint(3200.0)
        val xyz3200 = floatArrayOf(wp3200[0].toFloat(), wp3200[1].toFloat(), wp3200[2].toFloat())
        val rawNeutral = apply(CameraColor.multiply(camCal, sensor), xyz3200)
        val normalizedNeutral = floatArrayOf(rawNeutral[0] / rawNeutral[1], 1f, rawNeutral[2] / rawNeutral[1])

        val estWithCal = LabWhiteBalance.sceneKelvin(DngColor(normalizedNeutral, cal!!))!!
        assertEquals("Composed CameraCalibration recovers true 3200K illuminant", 3200f, estWithCal, 60f)

        // Without CameraCalibration, the same neutral would be mis-estimated ~800 K cooler (~3998 K vs 3200 K).
        val uncalibrated = IlluminantCalibration(6504f, sensor, 6504f, sensor)
        val estUncalibrated = LabWhiteBalance.sceneKelvin(DngColor(normalizedNeutral, uncalibrated))!!
        org.junit.Assert.assertTrue("Uncalibrated matrix skews cool ($estUncalibrated K vs 3200 K)", estUncalibrated > 3800f)
    }
}
