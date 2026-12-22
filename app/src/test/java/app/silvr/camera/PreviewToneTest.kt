package app.silvr.camera

import android.hardware.camera2.CameraMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/** The preview asks for a plain sRGB tone curve in a mode the camera offers. */
class PreviewToneTest {
    @Test
    fun thePresetWinsWhereTheCameraOffersIt() {
        val modes = intArrayOf(
            CameraMetadata.TONEMAP_MODE_FAST,
            CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE,
            CameraMetadata.TONEMAP_MODE_PRESET_CURVE,
        )
        assertEquals(PreviewTone.Mode.PresetSrgb, PreviewTone.choose(modes))
    }

    @Test
    fun aCameraWithoutThePresetKeepsItsOwnCurve() {
        // The POCO X7 Pro's back camera, 2026-11-21: its contrast curve lands on top of its own
        // encoding, so an sRGB curve there brightens the viewfinder 2-3 EV. Not used on its own.
        val poco = intArrayOf(
            CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE,
            CameraMetadata.TONEMAP_MODE_FAST,
            CameraMetadata.TONEMAP_MODE_HIGH_QUALITY,
        )
        assertEquals(PreviewTone.Mode.CameraDefault, PreviewTone.choose(poco))
        val modes = intArrayOf(CameraMetadata.TONEMAP_MODE_FAST, CameraMetadata.TONEMAP_MODE_HIGH_QUALITY)
        assertEquals(PreviewTone.Mode.CameraDefault, PreviewTone.choose(modes))
    }

    @Test
    fun aCameraThatDoesNotSayGetsThePresetAsBefore() {
        assertEquals(PreviewTone.Mode.PresetSrgb, PreviewTone.choose(null))
    }

    @Test
    fun adbCanPickAnyModeForExperiments() {
        assertEquals(PreviewTone.Mode.ContrastCurveSrgb, PreviewTone.override("srgb"))
        assertEquals(PreviewTone.Mode.ContrastCurveIdentity, PreviewTone.override(" Identity\n"))
        assertEquals(PreviewTone.Mode.PresetSrgb, PreviewTone.override("preset"))
        assertEquals(PreviewTone.Mode.CameraDefault, PreviewTone.override("default"))
        assertEquals("unset", null, PreviewTone.override(null))
        assertEquals("unknown", null, PreviewTone.override("vivid"))
    }

    @Test
    fun curvePointsStayWithinWhatTheCameraTakes() {
        assertEquals(64, PreviewTone.curvePoints(null))
        assertEquals(64, PreviewTone.curvePoints(128))
        assertEquals(64, PreviewTone.curvePoints(64))
        assertEquals(32, PreviewTone.curvePoints(32))
        assertEquals("nonsense falls back", 64, PreviewTone.curvePoints(1))
    }

    @Test
    fun theCurveIsSrgbsEncodingFromBlackToWhite() {
        val curve = PreviewTone.srgbCurve(64)
        assertEquals(128, curve.size)
        assertEquals(0f, curve[0], 0f)
        assertEquals(0f, curve[1], 0f)
        assertEquals(1f, curve[126], 1e-6f)
        assertEquals(1f, curve[127], 0f)
        for (k in 0 until 64) {
            val pin = curve[2 * k]
            val pout = curve[2 * k + 1]
            assertEquals("Pout $k evenly spaced", k / 63f, pout, 1e-6f)
            assertEquals("Pout $k is sRGB of Pin", srgbEncode(pin), pout, 1e-4f)
            if (k > 0) assertTrue("Pin rises at $k", pin > curve[2 * (k - 1)])
        }
    }

    @Test
    fun interpolatingBetweenPointsStaysCloseToSrgb() {
        // The camera interpolates linearly between points: check halfway between each pair.
        val curve = PreviewTone.srgbCurve(64)
        var worst = 0f
        for (k in 0 until 63) {
            val x = (curve[2 * k] + curve[2 * k + 2]) / 2
            val y = (curve[2 * k + 1] + curve[2 * k + 3]) / 2
            worst = maxOf(worst, kotlin.math.abs(y - srgbEncode(x)))
        }
        assertTrue("worst interpolation error $worst (half an 8-bit step is 0.002)", worst < 0.002f)
    }

    private fun srgbEncode(lin: Float): Float =
        if (lin <= 0.0031308f) lin * 12.92f else 1.055f * lin.pow(1f / 2.4f) - 0.055f
}
