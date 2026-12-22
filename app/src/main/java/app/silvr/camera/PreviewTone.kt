package app.silvr.camera

import android.hardware.camera2.CameraMetadata
import kotlin.math.pow

/**
 * The preview's tone curve. The viewfinder takes the preview as plain sRGB of the scene and puts
 * the film on top (film.frag), so the camera's own tone curve should stay out of it. The sRGB
 * preset asks for exactly that, but not every camera offers it: the POCO X7 Pro's back camera
 * lists only contrast curve, fast and high quality (2026-11-21), and echoes an unoffered preset
 * back in its results while keeping its own curve.
 *
 * A contrast curve doesn't stand in for the preset there. On the POCO an explicit sRGB curve
 * left the viewfinder 2–3 EV brighter than the develop (the curve lands on top of the camera's
 * own encoding), and a straight line was no better than the default (backlog Now #2). So a
 * camera without the preset keeps its own curve, and the contrast curves are only for adb
 * experiments ([override]).
 */
internal object PreviewTone {
    enum class Mode {
        /** TONEMAP_MODE_PRESET_CURVE with TONEMAP_PRESET_CURVE_SRGB. */
        PresetSrgb,
        /** TONEMAP_MODE_CONTRAST_CURVE with [srgbCurve] on all three channels: adb experiments only. */
        ContrastCurveSrgb,
        /** TONEMAP_MODE_CONTRAST_CURVE with a straight line: adb experiments only. */
        ContrastCurveIdentity,
        /** No tone request: the camera's own tone mapping. */
        CameraDefault,
    }

    /** The mode for a camera offering [available] (TONEMAP_AVAILABLE_TONE_MAP_MODES; null if it doesn't say). */
    fun choose(available: IntArray?): Mode = when {
        available == null -> Mode.PresetSrgb
        CameraMetadata.TONEMAP_MODE_PRESET_CURVE in available -> Mode.PresetSrgb
        else -> Mode.CameraDefault
    }

    /**
     * The mode adb asked for with `adb shell setprop debug.silvr.preview_tone <srgb|identity|preset|default>`
     * (read when the camera screen opens), or null for [choose]'s pick. debug.* properties can be set from
     * adb, not by apps.
     */
    fun override(value: String?): Mode? = when (value?.trim()?.lowercase()) {
        "srgb" -> Mode.ContrastCurveSrgb
        "identity" -> Mode.ContrastCurveIdentity
        "preset" -> Mode.PresetSrgb
        "default" -> Mode.CameraDefault
        else -> null
    }

    /** A straight-line curve, (0, 0) to (1, 1). */
    val identityCurve: FloatArray get() = floatArrayOf(0f, 0f, 1f, 1f)

    /** How many curve points to use, given TONEMAP_MAX_CURVE_POINTS (at least 64 where contrast curves are offered). */
    fun curvePoints(maxPoints: Int?): Int = if (maxPoints != null && maxPoints >= 2) minOf(maxPoints, MAX_POINTS) else MAX_POINTS

    /**
     * The sRGB encoding as [points] (Pin, Pout) pairs for a TonemapCurve channel, Pin linear and
     * Pout encoded, both 0–1. Outputs are evenly spaced, so the camera's linear interpolation
     * between points is exact in sRGB's linear toe and close on its power segment.
     */
    fun srgbCurve(points: Int = MAX_POINTS): FloatArray {
        val n = points.coerceAtLeast(2)
        return FloatArray(n * 2) { i ->
            val out = (i / 2) / (n - 1).toFloat()
            if (i % 2 == 0) srgbDecode(out) else out
        }
    }

    private fun srgbDecode(v: Float): Float =
        (if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f)).coerceIn(0f, 1f)

    private const val MAX_POINTS = 64
}
