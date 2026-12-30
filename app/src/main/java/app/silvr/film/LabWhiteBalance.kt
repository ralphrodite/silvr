package app.silvr.film

/**
 * A RAW's colour calibration as negs develops it: the camera's white balance (DNG
 * `AsShotNeutral`, Camera2 `SENSOR_NEUTRAL_COLOR_POINT`: the camera RGB it took for grey) and its
 * XYZ → camera matrices.
 */
class DngColor(val asShotNeutral: FloatArray, val calibration: IlluminantCalibration)

/** What a develop reads from a shot's DNG: its colour, and its longest side in pixels. */
class DngFacts(val color: DngColor?, val longSide: Int?)

/**
 * "Lab" white balance: how a lab prints daylight colour negative shot under other light.
 *
 * Daylight film under tungsten comes back warm, and in open shade blue. The lab printing it (or
 * scanning it on a Frontier or Noritsu) takes most of the cast out, but not all of it, so warm
 * interiors and golden hour stay warm. The phone's white balance (negs' As shot) takes all of it
 * out, the way a phone renders the scene.
 *
 * Lab develops As shot, whose camera matrix negs interpolates at the light's own temperature, and
 * then gives grey back part of the cast with negs' `cast` (Silvr's addition to its RAW white
 * balance): the cast light at [Cast.light] K has on film balanced for [Cast.film] K. The light is
 * the scene's colour temperature, found from the camera's grey the way rawler finds the
 * temperature it interpolates the matrix at ([sceneKelvin]); the film's balance is that moved
 * back toward [FILM_BALANCE_K] in mireds so a share of the cast stays ([print]). Colour negatives
 * keep [KEEP_WARM] of a warm cast and [KEEP_COOL] of a cool one; slides and black-and-white film
 * keep all of it against the film's own daylight balance, since a slide is looked at as exposed.
 *
 * The viewfinder shows the same cast with [castMatrix], on top of the phone's own white balance.
 */
object LabWhiteBalance {
    /** Daylight colour films are balanced for 5500 K: grey lit by it prints grey. */
    const val FILM_BALANCE_K = 5500f

    /**
     * Share of a warm cast (light below [FILM_BALANCE_K]) the lab leaves in, in mireds. A design
     * starting point from lab practice (correct, but keep warmth), not a measurement: tune it by
     * A/B on the phone against lab scans of the same scenes.
     */
    const val KEEP_WARM = 0.3f

    /** Share of a cool cast left in: labs take blue out more fully than warmth. Also a starting point. */
    const val KEEP_COOL = 0.15f

    /** negs' `cast`: grey takes the cast light at [light] K has on film balanced for [film] K. */
    data class Cast(val film: Float, val light: Float)

    /** negs accepts cast temperatures of 1667–25000 K, rawler's estimate's range too. */
    private const val MIN_K = 1667.0
    private const val MAX_K = 25000.0

    /** A colour negative's lab print of the light in [color]; null when it can't be read. */
    fun forNegative(color: DngColor): Cast? = sceneKelvin(color)?.let { Cast(print(it), it) }

    /** A slide's or black-and-white film's: all of the cast, against the film's own balance. */
    fun forFilmBalance(color: DngColor): Cast? = sceneKelvin(color)?.let { Cast(FILM_BALANCE_K, it) }

    /**
     * The colour temperature of the light the camera took as white, the way rawler estimates the
     * temperature it interpolates the camera matrix at for As shot: starting at 5000 K, map the
     * camera's grey to XYZ through the matrix interpolated (in mireds) at the current estimate,
     * take McCamy's temperature of that, eight times or until it settles. Null when the neutral
     * or the matrix is unusable.
     */
    fun sceneKelvin(color: DngColor): Float? {
        val n = color.asShotNeutral
        if (n.size < 3 || (0 until 3).any { !n[it].isFinite() || n[it] <= 0f }) return null
        val cal = color.calibration
        val lo = minOf(cal.t1, cal.t2).toDouble()
        val hi = maxOf(cal.t1, cal.t2).toDouble()
        val neutral = DoubleArray(3) { n[it].toDouble() }
        var est = 5000.0.coerceIn(lo, hi)
        repeat(8) {
            val inverse = inverse(matrixAt(cal, est)) ?: return null
            val next = mcCamy(mv(inverse, neutral)) ?: return null
            val settled = kotlin.math.abs(next - est) < 0.5
            est = next
            if (settled) return est.toFloat()
        }
        return est.toFloat()
    }

    /**
     * The film balance Lab tells negs about for light at [sceneK]: moved toward [FILM_BALANCE_K]
     * so that [keepWarm] of a warm cast, or [keepCool] of a cool one, stays in the print.
     */
    fun print(sceneK: Float, keepWarm: Float = KEEP_WARM, keepCool: Float = KEEP_COOL): Float {
        val film = 1e6 / FILM_BALANCE_K
        val mired = 1e6 / sceneK
        val keep = if (mired > film) keepWarm else keepCool
        val told = mired - keep * (mired - film)
        return (1e6 / told).coerceIn(MIN_K, MAX_K).toFloat()
    }

    /**
     * negs' cast on linear sRGB, row-major (`cast_matrix` in white_balance.rs): CAT02 from the
     * film's white to the light's, in the ACES-adapted XYZ its Custom adjustment works in.
     * Memoized by exact `(film, light)` IEEE-754 bits for zero-cost repeat hits.
     */
    fun castMatrix(cast: Cast): FloatArray {
        val key = (cast.film.toRawBits().toLong() shl 32) or (cast.light.toRawBits().toLong() and 0xFFFF_FFFFL)
        castMatrixCache[key]?.let { return it }
        val m = castMatrix(cast.film.toDouble(), cast.light.toDouble())
        val out = FloatArray(9) { m[it].toFloat() }
        if (castMatrixCache.size >= MAX_CAST_CACHE) castMatrixCache.clear()
        castMatrixCache[key] = out
        return out
    }

    internal fun castMatrix(film: Double, light: Double): DoubleArray =
        mm(TO_D60_XYZ_INVERSE, mm(adaptation(whitepoint(film), whitepoint(light)), TO_D60_XYZ))

    /** negs' Custom adjustment for [temperature] and [tint], on linear sRGB (`adjustment_matrix`). */
    internal fun adjustmentMatrix(temperature: Double, tint: Double): DoubleArray {
        val temperatureAdjust = adaptation(whitepoint(temperature), whitepoint(6504.0))
        val tintScale = doubleArrayOf(1.0, 0.0, 0.0, 0.0, tint, 0.0, 0.0, 0.0, 1.0)
        val tintXyz = mm(ACES_TO_XYZ, mm(tintScale, XYZ_TO_ACES))
        return mm(TO_D60_XYZ_INVERSE, mm(tintXyz, mm(temperatureAdjust, TO_D60_XYZ)))
    }

    /** XYZ (Y = 1) of a temperature: the CIE daylight locus from 4000 K, Kang 2002 below (negs' `whitepoint`). */
    internal fun whitepoint(t: Double): DoubleArray {
        val x = if (t >= 4000.0) {
            if (t <= 7000.0) {
                -4.607e9 / (t * t * t) + 2.9678e6 / (t * t) + 99.11 / t + 0.244063
            } else {
                -2.0064e9 / (t * t * t) + 1.9018e6 / (t * t) + 247.48 / t + 0.237040
            }
        } else {
            -0.2661239e9 / (t * t * t) - 0.2343589e6 / (t * t) + 0.8776956e3 / t + 0.179910
        }
        val y = when {
            t >= 4000.0 -> -3.0 * x * x + 2.87 * x - 0.275
            t <= 2222.0 -> -1.1063814 * x * x * x - 1.34811020 * x * x + 2.18555832 * x - 0.20219683
            else -> -0.9549476 * x * x * x - 1.37418593 * x * x + 2.09137015 * x - 0.16748867
        }
        return doubleArrayOf(x / y, 1.0, (1.0 - x - y) / y)
    }

    /** rawler's matrix at [kelvin]: linear in mireds between the two calibrations, clamped to them. */
    private fun matrixAt(cal: IlluminantCalibration, kelvin: Double): DoubleArray {
        val lo = minOf(cal.t1, cal.t2).toDouble()
        val hi = maxOf(cal.t1, cal.t2).toDouble()
        val (loM, hiM) = if (cal.t1 <= cal.t2) cal.cm1 to cal.cm2 else cal.cm2 to cal.cm1
        if (hi - lo <= 100.0) return DoubleArray(9) { loM[it].toDouble() }
        val g = ((1e6 / kelvin - 1e6 / lo) / (1e6 / hi - 1e6 / lo)).coerceIn(0.0, 1.0)
        return DoubleArray(9) { loM[it] + g * (hiM[it] - loM[it]) }
    }

    /** McCamy's correlated colour temperature of [xyz], clamped as rawler clamps it. */
    private fun mcCamy(xyz: DoubleArray): Double? {
        val sum = xyz[0] + xyz[1] + xyz[2]
        if (!sum.isFinite() || sum <= 1e-6) return null
        val x = xyz[0] / sum
        val y = xyz[1] / sum
        val denom = 0.1858 - y
        if (!denom.isFinite() || kotlin.math.abs(denom) < 1e-5) return null
        val n = (x - 0.3320) / denom
        val cct = 449.0 * n * n * n + 3525.0 * n * n + 6823.3 * n + 5520.33
        return if (cct.isFinite()) cct.coerceIn(MIN_K, MAX_K) else null
    }

    /** CAT02 adaptation of XYZ from the [source] white to the [target] white. */
    private fun adaptation(source: DoubleArray, target: DoubleArray): DoubleArray {
        val s = mv(CAT02, source)
        val t = mv(CAT02, target)
        val scale = doubleArrayOf(t[0] / s[0], 0.0, 0.0, 0.0, t[1] / s[1], 0.0, 0.0, 0.0, t[2] / s[2])
        return mm(CAT02_INVERSE, mm(scale, CAT02))
    }

    // 3×3 matrices are row-major DoubleArrays.

    private fun mv(m: DoubleArray, v: DoubleArray) = DoubleArray(3) { r ->
        m[3 * r] * v[0] + m[3 * r + 1] * v[1] + m[3 * r + 2] * v[2]
    }

    private fun mm(a: DoubleArray, b: DoubleArray) = DoubleArray(9) { i ->
        val r = i / 3
        val c = i % 3
        a[3 * r] * b[c] + a[3 * r + 1] * b[3 + c] + a[3 * r + 2] * b[6 + c]
    }

    private fun inverse(m: DoubleArray): DoubleArray? {
        val det = m[0] * (m[4] * m[8] - m[5] * m[7]) - m[1] * (m[3] * m[8] - m[5] * m[6]) + m[2] * (m[3] * m[7] - m[4] * m[6])
        if (!det.isFinite() || kotlin.math.abs(det) < 1e-12) return null
        val inv = doubleArrayOf(
            m[4] * m[8] - m[5] * m[7], m[2] * m[7] - m[1] * m[8], m[1] * m[5] - m[2] * m[4],
            m[5] * m[6] - m[3] * m[8], m[0] * m[8] - m[2] * m[6], m[2] * m[3] - m[0] * m[5],
            m[3] * m[7] - m[4] * m[6], m[1] * m[6] - m[0] * m[7], m[0] * m[4] - m[1] * m[3],
        )
        return DoubleArray(9) { inv[it] / det }
    }

    private val CAT02 = doubleArrayOf(
        0.7328, 0.4296, -0.1624,
        -0.7036, 1.6975, 0.0061,
        0.0030, 0.0136, 0.9834,
    )
    private val CAT02_INVERSE = inverse(CAT02)!!

    /** negs' white_balance.rs sRGB → XYZ (rounded to four places, as there). */
    private val SRGB_TO_XYZ = doubleArrayOf(
        0.4124, 0.3576, 0.1805,
        0.2126, 0.7152, 0.0722,
        0.0193, 0.1192, 0.9505,
    )

    private val ACES_TO_XYZ = doubleArrayOf(
        0.9525523959, 0.0, 0.0000936786,
        0.3439664498, 0.7281660966, -0.0721325464,
        0.0, 0.0, 1.0088251844,
    )
    private val XYZ_TO_ACES = inverse(ACES_TO_XYZ)!!

    /** Linear sRGB → XYZ adapted from D65 to ACES' D60, where negs applies its adjustment. */
    private val TO_D60_XYZ: DoubleArray = run {
        val d65 = doubleArrayOf(0.3127 / 0.3290, 1.0, (1.0 - 0.3127 - 0.3290) / 0.3290)
        val d60 = doubleArrayOf(0.32168 / 0.33767, 1.0, (1.0 - 0.32168 - 0.33767) / 0.33767)
        mm(adaptation(d65, d60), SRGB_TO_XYZ)
    }
    private val TO_D60_XYZ_INVERSE = inverse(TO_D60_XYZ)!!

    private const val MAX_CAST_CACHE = 128
    private val castMatrixCache = java.util.concurrent.ConcurrentHashMap<Long, FloatArray>()
}

/**
 * Zero-allocation 60 fps memoizer for Camera2 viewfinder colour correction (`CameraColor.correction`
 * composed with optional `LabWhiteBalance` cast). Confined to the camera callback thread.
 *
 * Callers populate [ccmScratch] (9 floats) and [neutralScratch] (3 floats when [hasNeutral] is
 * true) in place and invoke [update]. Returns `null` with zero allocations when neither CCM nor
 * neutral moved beyond [neutralEpsilon]; returns a fresh immutable `FloatArray(9)` ready to
 * publish to the GL thread whenever a recomputation is needed.
 */
internal class ViewfinderColorMemo(private val neutralEpsilon: Float = 0.004f) {
    val ccmScratch = FloatArray(9)
    val neutralScratch = FloatArray(3)

    private val lastCcm = FloatArray(9)
    private var hasLastCcm = false
    private var hadCcm = false
    private val lastNeutral = FloatArray(3)
    private var hasLastNeutral = false
    private var lastCast: FloatArray? = null
    private var lastSceneRgb: FloatArray? = null

    val isFirst: Boolean get() = !hasLastCcm

    fun reset() {
        hasLastCcm = false
        hadCcm = false
        hasLastNeutral = false
        lastCast = null
        lastSceneRgb = null
    }

    /** Seeds the cached CCM after a manual WB lock so subsequent AWB frames compare cleanly. */
    fun setManualCcm(ccm: FloatArray) {
        ccm.copyInto(lastCcm, endIndex = 9)
        hasLastCcm = true
        hadCcm = true
        hasLastNeutral = false
        lastCast = null
        lastSceneRgb = null
    }

    /**
     * Evaluates [ccmScratch] and optional [neutralScratch] (when [hasNeutral]) against the cached
     * state. Computes [computeCast] only when the camera's neutral point moved beyond
     * [neutralEpsilon] (or transitioned between present/absent), and returns `null` when the
     * resulting viewfinder correction is unchanged.
     */
    inline fun update(
        rgbFromCamera: FloatArray,
        hasNeutral: Boolean,
        computeCast: (FloatArray?) -> FloatArray?,
    ): FloatArray? = update(
        rgbFromCamera = rgbFromCamera,
        hasCcm = true,
        hasNeutral = hasNeutral,
        computeCast = computeCast,
        computeSceneRgb = null,
    )

    /**
     * Full update supporting HALs that omit `COLOR_CORRECTION_TRANSFORM` ([hasCcm] = false, where
     * the CCM undo stays [CameraColor.IDENTITY] while Lab cast still runs) and optional
     * scene-CCT-adapted [rgbFromCamera] via [computeSceneRgb] (computed only when neutral moves).
     */
    inline fun update(
        rgbFromCamera: FloatArray?,
        hasCcm: Boolean,
        hasNeutral: Boolean,
        computeCast: (FloatArray?) -> FloatArray?,
        noinline computeSceneRgb: ((FloatArray) -> FloatArray?)? = null,
    ): FloatArray? {
        val ccmSame = hasLastCcm && hadCcm == hasCcm && (!hasCcm || (0 until 9).all { lastCcm[it] == ccmScratch[it] })
        val greyMoved = when {
            !hasNeutral -> hasLastNeutral
            !hasLastNeutral -> true
            else -> (0 until 3).any { kotlin.math.abs(neutralScratch[it] - lastNeutral[it]) > neutralEpsilon }
        }
        if (ccmSame && !greyMoved) return null

        if (hasCcm) ccmScratch.copyInto(lastCcm, endIndex = 9)
        hasLastCcm = true
        hadCcm = hasCcm
        if (greyMoved) {
            if (hasNeutral) {
                neutralScratch.copyInto(lastNeutral, endIndex = 3)
                hasLastNeutral = true
                lastCast = computeCast(lastNeutral)
                lastSceneRgb = computeSceneRgb?.invoke(lastNeutral)
            } else {
                hasLastNeutral = false
                lastCast = null
                lastSceneRgb = null
            }
        }
        val activeRgb = lastSceneRgb ?: rgbFromCamera
        val base = if (hasCcm && activeRgb != null) {
            CameraColor.correction(activeRgb, lastCcm)
        } else {
            CameraColor.IDENTITY
        }
        return lastCast?.let { CameraColor.multiply(it, base) } ?: base
    }
}
