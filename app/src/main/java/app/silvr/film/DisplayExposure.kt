package app.silvr.film

import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Exposure for an 8-bit sRGB image of linear light, such as negs' unprocessed view of a RAW
 * (linear values with only the sRGB transfer). Brightened by [lut]'s stops, values past white
 * roll off on a soft shoulder instead of clipping, so highlights a RAW kept stay visible.
 */
object DisplayExposure {
    /** Where the shoulder starts, in linear light (sRGB code 203): midtones stay exact. */
    private const val KNEE = 0.6

    /** Maps each sRGB code to its code [ev] stops brighter (or darker). */
    fun lut(ev: Float): ByteArray {
        val gain = 2.0.pow(ev.toDouble())
        return ByteArray(256) { code ->
            val x = toLinear(code / 255.0) * gain
            // Full scale lands at gain; past white it's compressed to end exactly at white.
            val y = if (gain <= 1.0) min(x, 1.0) else shoulder(x, gain)
            (toSrgb(y) * 255.0).roundToInt().coerceIn(0, 255).toByte()
        }
    }

    /** Applies [lut] to the colour of RGBA pixels in place. */
    fun apply(rgba: ByteArray, pixels: Int, lut: ByteArray) {
        for (i in 0 until pixels * 4 step 4) {
            rgba[i] = lut[rgba[i].toInt() and 0xFF]
            rgba[i + 1] = lut[rgba[i + 1].toInt() and 0xFF]
            rgba[i + 2] = lut[rgba[i + 2].toInt() and 0xFF]
        }
    }

    /**
     * Above [KNEE], [KNEE, top] is squeezed into [KNEE, 1] by e(1 + a) / (e + a), e being how far
     * along it is: it leaves the knee at slope 1 (no visible bend) and reaches white at [top].
     */
    private fun shoulder(x: Double, top: Double): Double {
        if (x <= KNEE) return x
        val e = (x - KNEE) / (top - KNEE)
        val a = 1.0 / ((top - KNEE) / (1.0 - KNEE) - 1.0)
        return KNEE + (1.0 - KNEE) * e * (1.0 + a) / (e + a)
    }

    private fun toLinear(v: Double) = if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)

    private fun toSrgb(v: Double) = if (v <= 0.0031308) v * 12.92 else 1.055 * v.pow(1.0 / 2.4) - 0.055
}
