package app.silvr.film

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * The viewfinder's colour, made to match the develop's. The camera's preview is white-balanced
 * camera RGB through the phone's own colour matrix (CCM, tuned for its screen: warmer, more
 * saturated); the develop is the same camera RGB through the RAW's standard matrix, from the
 * sensor's calibration. Undoing one and applying the other per frame leaves the film to act on
 * the colours the develop sees. 3×3 matrices are row-major FloatArrays.
 */
object CameraColor {
    val IDENTITY = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

    /** CIE XYZ from linear sRGB (D65). */
    private val XYZ_FROM_SRGB = floatArrayOf(
        0.4124564f, 0.3575761f, 0.1804375f,
        0.2126729f, 0.7151522f, 0.0721750f,
        0.0193339f, 0.1191920f, 0.9503041f,
    )

    /**
     * Linear sRGB from white-balanced camera RGB, given the sensor's XYZ → camera matrix for
     * daylight (DNG ColorMatrix, Camera2 SENSOR_COLOR_TRANSFORM), the way dcraw and rawler
     * develop a RAW: camera-from-sRGB with each row scaled so white stays white, inverted.
     */
    fun rgbFromCamera(xyzToCamera: FloatArray): FloatArray {
        val camFromRgb = multiply(xyzToCamera, XYZ_FROM_SRGB)
        for (r in 0 until 3) {
            val sum = camFromRgb[3 * r] + camFromRgb[3 * r + 1] + camFromRgb[3 * r + 2]
            if (sum != 0f) for (c in 0 until 3) camFromRgb[3 * r + c] /= sum
        }
        return invert(camFromRgb) ?: IDENTITY
    }

    /** From the preview's linear sRGB (made with [ccm]) to the develop's ([rgbFromCamera]). */
    fun correction(rgbFromCamera: FloatArray, ccm: FloatArray): FloatArray =
        invert(ccm)?.let { multiply(rgbFromCamera, it) } ?: IDENTITY

    fun multiply(a: FloatArray, b: FloatArray) = FloatArray(9) { i ->
        val r = i / 3
        val c = i % 3
        a[3 * r] * b[c] + a[3 * r + 1] * b[3 + c] + a[3 * r + 2] * b[6 + c]
    }

    fun invert(m: FloatArray): FloatArray? {
        val a = m.map { it.toDouble() }
        val det = a[0] * (a[4] * a[8] - a[5] * a[7]) - a[1] * (a[3] * a[8] - a[5] * a[6]) + a[2] * (a[3] * a[7] - a[4] * a[6])
        if (!det.isFinite() || kotlin.math.abs(det) < 1e-9) return null
        val inv = doubleArrayOf(
            a[4] * a[8] - a[5] * a[7], a[2] * a[7] - a[1] * a[8], a[1] * a[5] - a[2] * a[4],
            a[5] * a[6] - a[3] * a[8], a[0] * a[8] - a[2] * a[6], a[2] * a[3] - a[0] * a[5],
            a[3] * a[7] - a[4] * a[6], a[1] * a[6] - a[0] * a[7], a[0] * a[4] - a[1] * a[3],
        )
        return FloatArray(9) { (inv[it] / det).toFloat() }
    }
}

/**
 * A camera's colour calibration: its XYZ-to-camera matrices under two reference illuminants.
 * Both white-balance gains and the colour transform for a Kelvin come from the matrix interpolated
 * by inverse colour temperature (mireds), following DNG specification math. Shared between live
 * Camera2 preview telemetry and offline DNG scene analysis in the Editor.
 */
class IlluminantCalibration(val t1: Float, val cm1: FloatArray, val t2: Float, val cm2: FloatArray) {
    fun matrix(kelvin: Int): FloatArray {
        val t = kelvin.toFloat().coerceIn(minOf(t1, t2), maxOf(t1, t2))
        val w = if (t1 == t2) 1f else ((1f / t - 1f / t2) / (1f / t1 - 1f / t2)).coerceIn(0f, 1f)
        return FloatArray(9) { w * cm1[it] + (1f - w) * cm2[it] }
    }

    fun ccm(kelvin: Int): FloatArray = CameraColor.rgbFromCamera(matrix(kelvin))

    fun gains(kelvin: Int): FloatArray {
        val t = kelvin.toFloat().coerceIn(1667f, 25000f)
        val x = if (t <= 4000f) -0.2661239e9f / (t * t * t) - 0.2343589e6f / (t * t) + 0.8776956e3f / t + 0.179910f
        else -3.0258469e9f / (t * t * t) + 2.1070379e6f / (t * t) + 0.2226347e3f / t + 0.240390f
        val y = when {
            t <= 2222f -> -1.1063814f * x * x * x - 1.34811020f * x * x + 2.18555832f * x - 0.20219683f
            t <= 4000f -> -0.9549476f * x * x * x - 1.37418593f * x * x + 2.09137015f * x - 0.16748867f
            else -> 3.0817580f * x * x * x - 5.87338670f * x * x + 3.75112997f * x - 0.37001483f
        }
        val xyz = floatArrayOf(x / y, 1f, (1f - x - y) / y)
        val cm = matrix(kelvin)
        val n = FloatArray(3) { r -> cm[r * 3] * xyz[0] + cm[r * 3 + 1] * xyz[1] + cm[r * 3 + 2] * xyz[2] }
        if ((0 until 3).any { !n[it].isFinite() || n[it] <= 1e-6f }) return floatArrayOf(1f, 1f, 1f)
        val rGain = (n[1] / n[0]).takeIf { it.isFinite() }?.coerceIn(0.25f, 8f) ?: 1f
        val bGain = (n[1] / n[2]).takeIf { it.isFinite() }?.coerceIn(0.25f, 8f) ?: 1f
        return floatArrayOf(rGain, 1f, bGain)
    }

    fun estimateKelvinAndTint(rGain: Float, gGain: Float, bGain: Float): Pair<Int, Float>? {
        if (!rGain.isFinite() || !gGain.isFinite() || !bGain.isFinite() ||
            rGain <= 0.05f || gGain <= 0.05f || bGain <= 0.05f
        ) return null
        val measR = rGain / gGain
        val measB = bGain / gGain
        val targetRatio = measB / measR
        if (!targetRatio.isFinite()) return null
        var lo = 2200f
        var hi = 9500f
        repeat(16) {
            val mid = 0.5f * (lo + hi)
            val g = gains(mid.roundToInt())
            val ratio = g[2] / g[0]
            if (ratio > targetRatio) lo = mid else hi = mid
        }
        val kelvin = ((lo + hi) * 0.5f).roundToInt().coerceIn(2200, 9500)
        val predicted = gains(kelvin)
        val predProduct = (predicted[0] * predicted[2]).coerceAtLeast(1e-4f)
        val measProduct = (measR * measB).coerceAtLeast(1e-4f)
        val duvLog = abs(ln(measProduct / predProduct)) * 0.5f
        val tintDeviation = ((duvLog - 0.12f) / 0.35f).coerceIn(0f, 1f)
        return kelvin to tintDeviation
    }

    companion object {
        /** Maps a TIFF/EXIF/DNG `CalibrationIlluminant` code to its reference Kelvin, or null if unknown. */
        fun kelvinForIlluminantCode(code: Int?): Float? = when (code) {
            17, 3 -> 2856f
            24 -> 3200f
            2, 12, 13, 14, 15 -> 4150f
            23 -> 5003f
            1, 20, 4, 9 -> 5503f
            21, 10 -> 6504f
            22, 11 -> 7504f
            else -> null
        }

        fun ordered(t1: Float, cm1: FloatArray, t2: Float, cm2: FloatArray): IlluminantCalibration =
            if (t1 <= t2) IlluminantCalibration(t1, cm1, t2, cm2) else IlluminantCalibration(t2, cm2, t1, cm1)
    }
}
