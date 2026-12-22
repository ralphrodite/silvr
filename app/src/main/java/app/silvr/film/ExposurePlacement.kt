package app.silvr.film

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Maximum relative aspect-ratio mismatch (`2%`) accepted by `negs` `placement_reference`. */
const val MAX_REFERENCE_ASPECT_MISMATCH = 0.02f

/** Result of solving negative placement / print exposure against a camera brightness reference. */
data class PlacementResult(
    val ratingEv: Float,
    val exposureEv: Double,
    val highlightLimited: Boolean,
    val elapsedMs: Double,
)

/**
 * The [Recipe.rating] Auto exposure sets, from negs' `place_exposure` result.
 *
 * negs solves `prep.exposure_ev`: a gain on top of the render it was given, whose
 * `camera.exposure_compensation_ev` is already `rating + Recipe.rawBaselineEv(...)` (the RAW
 * calibration, DNG BaselineExposure, sensor and HDR gain). So [exposureEv] is the change from
 * [currentRating]. The RAW baseline is already in that render, so it isn't subtracted again (it
 * was, which set RAW HDR shots 2.7 EV too dark). Rounded to the dial's 0.1 EV steps and clamped
 * to its -3..+3 EV.
 */
fun ratingForPlacement(exposureEv: Double, currentRating: Float): Float {
    val rating = currentRating + exposureEv.toFloat()
    return ((rating * 10f).roundToInt() / 10f).coerceIn(-3f, 3f)
}

/**
 * Scales [width]×[height] proportionally so the longer edge is at most [maxSide] while keeping
 * both dimensions within `negs`'s minimum `2 px` requirement.
 */
fun fitReferenceSize(width: Int, height: Int, maxSide: Int = 1024): Pair<Int, Int> {
    require(width > 0 && height > 0) { "Invalid reference dimensions ${width}x${height}" }
    require(maxSide >= 2) { "maxSide must be >= 2" }
    val longSide = max(width, height)
    if (longSide <= maxSide) return max(2, width) to max(2, height)
    val scale = maxSide.toDouble() / longSide.toDouble()
    val w = max(2, (width * scale).roundToInt())
    val h = max(2, (height * scale).roundToInt())
    return min(maxSide, w) to min(maxSide, h)
}

/** Symmetric relative aspect-ratio mismatch checked against [MAX_REFERENCE_ASPECT_MISMATCH]. */
fun aspectMismatch(expectedW: Int, expectedH: Int, actualW: Int, actualH: Int): Float {
    if (expectedW <= 0 || expectedH <= 0 || actualW <= 0 || actualH <= 0) return Float.POSITIVE_INFINITY
    val expectedAspect = expectedW.toFloat() / expectedH.toFloat()
    val actualAspect = actualW.toFloat() / actualH.toFloat()
    return max(expectedAspect, actualAspect) / min(expectedAspect, actualAspect) - 1f
}

/**
 * Converts a linear-light sRGB RGBA buffer from `NegsEngine.original` into opaque `ARGB_8888`
 * pixels with the camera's metered RAW baseline exposure (`+0.7 EV + baselineExposureEv + rawGainEv`)
 * and soft shoulder roll-off applied — used as the fallback camera brightness reference for
 * RAW-only (RAW HDR) shots that have no companion `camera.jpg` or embedded DNG preview.
 */
fun meteredRawReferencePixels(
    rgba: ByteArray,
    pixelCount: Int,
    baselineExposureEv: Float = 0f,
    rawGainEv: Float = 0f,
): IntArray {
    val count = min(pixelCount, rgba.size / 4).coerceAtLeast(0)
    val baseEv = Recipe.rawBaselineEv(
        raw = true,
        baselineExposureEv = baselineExposureEv,
        rawGainEv = rawGainEv,
    )
    val lut = DisplayExposure.lut(baseEv)
    val copy = rgba.copyOf(count * 4)
    DisplayExposure.apply(copy, count, lut)
    return IntArray(count) { i ->
        val o = i * 4
        val r = copy[o].toInt() and 0xFF
        val g = copy[o + 1].toInt() and 0xFF
        val b = copy[o + 2].toInt() and 0xFF
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
}
