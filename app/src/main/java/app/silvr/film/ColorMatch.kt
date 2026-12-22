package app.silvr.film

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Perceptual colorimetry and spatial registration between the live GL viewfinder frame and the
 * finished darkroom develop. Computes exposure deltas across tonal zones, CIE76 and CIEDE2000 colour
 * differences, spatial shift (hand/latency alignment), and structural similarity (SSIM).
 */
object ColorMatch {

    data class Result(
        /** Exposure difference, stops: + means the develop is brighter. */
        val ev: Float,
        /** Mean colour difference, CIE76 ΔE in CIELAB. */
        val deltaE: Float,
        /** Mean shift towards red (+a*) and yellow (+b*). */
        val castA: Float,
        val castB: Float,
        /** The develop's mean chroma over the viewfinder's: above 1 is more saturated. */
        val chroma: Float,
        /** The develop's spread of lightness over the viewfinder's: above 1 is more contrast. */
        val contrast: Float,
        val pixels: Int,
        /** Mean perceptual colour difference, CIEDE2000 (kL = kC = kH = 1). */
        val deltaE00: Float = deltaE,
        /** Mean local 5x5 luminance structural similarity (1.0 = identical). */
        val ssim: Float = 1f,
        /** Shadow zone (L* < 35) exposure difference, stops. */
        val shadowEv: Float = 0f,
        /** Midtone zone (35 <= L* <= 70) exposure difference, stops. */
        val midtoneEv: Float = 0f,
        /** Highlight zone (L* > 70) exposure difference, stops. */
        val highlightEv: Float = 0f,
        /** Horizontal pixel offset applied to align [develop] onto [viewfinder]. */
        val shiftX: Int = 0,
        /** Vertical pixel offset applied to align [develop] onto [viewfinder]. */
        val shiftY: Int = 0,
    ) {
        override fun toString(): String = String.format(
            Locale.US,
            "ΔEV %+.2f (S %+.2f M %+.2f H %+.2f), ΔE %.1f / ΔE00 %.1f, SSIM %.3f, shift (%d,%d), cast a* %+.1f b* %+.1f, chroma ×%.2f, contrast ×%.2f (%d px)",
            ev, shadowEv, midtoneEv, highlightEv,
            deltaE, deltaE00, ssim, shiftX, shiftY,
            castA, castB, chroma, contrast, pixels,
        )
    }

    /**
     * Compares ARGB_8888 [viewfinder] and [develop] buffers. When [width] and [height] are supplied,
     * crops a 5% border margin, searches a ±3 px translation offset for registration via zero-mean
     * normalized cross-correlation, and computes local 5×5 window SSIM over the aligned ROI.
     */
    @JvmOverloads
    fun compare(
        viewfinder: IntArray,
        develop: IntArray,
        width: Int = 0,
        height: Int = 0,
    ): Result? {
        require(viewfinder.size == develop.size) { "Images differ in size" }
        val hasSpatial = width > 0 || height > 0
        if (hasSpatial) {
            require(width > 0 && height > 0 && width * height == viewfinder.size) {
                "Dimensions ${width}x${height} do not match ${viewfinder.size} pixels"
            }
        }

        val useRoi = hasSpatial && width >= 16 && height >= 16
        val x0 = if (useRoi) maxOf(MAX_SHIFT, (width * ROI_MARGIN).roundToInt()) else 0
        val y0 = if (useRoi) maxOf(MAX_SHIFT, (height * ROI_MARGIN).roundToInt()) else 0
        val x1 = if (hasSpatial) width - x0 else viewfinder.size
        val y1 = if (hasSpatial) height - y0 else 1

        val (shiftX, shiftY) = if (useRoi) {
            findAlignment(viewfinder, develop, width, x0, y0, x1, y1)
        } else {
            0 to 0
        }

        var count = 0
        var sumEv = 0.0
        var shadowSum = 0.0
        var shadowCount = 0
        var midtoneSum = 0.0
        var midtoneCount = 0
        var highlightSum = 0.0
        var highlightCount = 0
        var sumDe76 = 0.0
        var sumDe00 = 0.0
        var sumCastA = 0.0
        var sumCastB = 0.0
        var sumCv = 0.0
        var sumCd = 0.0
        var sumLv = 0.0
        var sumLv2 = 0.0
        var sumLd = 0.0
        var sumLd2 = 0.0

        val labV = DoubleArray(3)
        val labD = DoubleArray(3)

        if (hasSpatial) {
            for (y in y0 until y1) {
                val vy = y * width
                val dy = (y + shiftY) * width + shiftX
                for (x in x0 until x1) {
                    val pv = viewfinder[vy + x]
                    val pd = develop[dy + x]
                    val rv = (pv ushr 16) and 0xFF
                    val gv = (pv ushr 8) and 0xFF
                    val bv = pv and 0xFF
                    val rd = (pd ushr 16) and 0xFF
                    val gd = (pd ushr 8) and 0xFF
                    val bd = pd and 0xFF
                    if (maxOf(rv, gv, bv) !in 9..249 || maxOf(rd, gd, bd) !in 9..249) continue

                    val yv = rgbToLab(rv, gv, bv, labV)
                    val yd = rgbToLab(rd, gd, bd, labD)
                    val lv = labV[0]
                    val av = labV[1]
                    val bvv = labV[2]
                    val ld = labD[0]
                    val ad = labD[1]
                    val bdd = labD[2]

                    val dEv = log2((yd + 1e-4) / (yv + 1e-4))
                    sumEv += dEv
                    when {
                        lv < 35.0 -> { shadowSum += dEv; shadowCount++ }
                        lv <= 70.0 -> { midtoneSum += dEv; midtoneCount++ }
                        else -> { highlightSum += dEv; highlightCount++ }
                    }
                    val dl = ld - lv
                    val da = ad - av
                    val db = bdd - bvv
                    sumCastA += da
                    sumCastB += db
                    sumDe76 += sqrt(dl * dl + da * da + db * db)
                    sumDe00 += ciede2000(lv, av, bvv, ld, ad, bdd)
                    sumCv += hypot(av, bvv)
                    sumCd += hypot(ad, bdd)
                    sumLv += lv
                    sumLv2 += lv * lv
                    sumLd += ld
                    sumLd2 += ld * ld
                    count++
                }
            }
        } else {
            for (i in viewfinder.indices) {
                val pv = viewfinder[i]
                val pd = develop[i]
                val rv = (pv ushr 16) and 0xFF
                val gv = (pv ushr 8) and 0xFF
                val bv = pv and 0xFF
                val rd = (pd ushr 16) and 0xFF
                val gd = (pd ushr 8) and 0xFF
                val bd = pd and 0xFF
                if (maxOf(rv, gv, bv) !in 9..249 || maxOf(rd, gd, bd) !in 9..249) continue

                val yv = rgbToLab(rv, gv, bv, labV)
                val yd = rgbToLab(rd, gd, bd, labD)
                val lv = labV[0]
                val av = labV[1]
                val bvv = labV[2]
                val ld = labD[0]
                val ad = labD[1]
                val bdd = labD[2]

                val dEv = log2((yd + 1e-4) / (yv + 1e-4))
                sumEv += dEv
                when {
                    lv < 35.0 -> { shadowSum += dEv; shadowCount++ }
                    lv <= 70.0 -> { midtoneSum += dEv; midtoneCount++ }
                    else -> { highlightSum += dEv; highlightCount++ }
                }
                val dl = ld - lv
                val da = ad - av
                val db = bdd - bvv
                sumCastA += da
                sumCastB += db
                sumDe76 += sqrt(dl * dl + da * da + db * db)
                sumDe00 += ciede2000(lv, av, bvv, ld, ad, bdd)
                sumCv += hypot(av, bvv)
                sumCd += hypot(ad, bdd)
                sumLv += lv
                sumLv2 += lv * lv
                sumLd += ld
                sumLd2 += ld * ld
                count++
            }
        }

        if (count == 0) return null

        val meanCv = sumCv / count
        val meanCd = sumCd / count
        val varLv = maxOf(0.0, sumLv2 / count - (sumLv / count).let { it * it })
        val varLd = maxOf(0.0, sumLd2 / count - (sumLd / count).let { it * it })
        val stdLv = sqrt(varLv)
        val stdLd = sqrt(varLd)

        val ssim = if (hasSpatial && (x1 - x0) >= 5 && (y1 - y0) >= 5) {
            meanWindowSsim(viewfinder, develop, width, x0, y0, x1, y1, shiftX, shiftY)
        } else {
            globalSsim(viewfinder, develop)
        }

        return Result(
            ev = (sumEv / count).toFloat(),
            deltaE = (sumDe76 / count).toFloat(),
            castA = (sumCastA / count).toFloat(),
            castB = (sumCastB / count).toFloat(),
            chroma = if (meanCv > 1e-3) (meanCd / meanCv).toFloat() else 1f,
            contrast = if (stdLv > 1e-3) (stdLd / stdLv).toFloat() else 1f,
            pixels = count,
            deltaE00 = (sumDe00 / count).toFloat(),
            ssim = ssim,
            shadowEv = if (shadowCount > 0) (shadowSum / shadowCount).toFloat() else 0f,
            midtoneEv = if (midtoneCount > 0) (midtoneSum / midtoneCount).toFloat() else 0f,
            highlightEv = if (highlightCount > 0) (highlightSum / highlightCount).toFloat() else 0f,
            shiftX = shiftX,
            shiftY = shiftY,
        )
    }

    /**
     * Searches `(-MAX_SHIFT..MAX_SHIFT)` in x and y for the integer offset `(shiftX, shiftY)` where
     * `develop(x + shiftX, y + shiftY)` maximizes zero-mean normalized cross-correlation (ZNCC) with
     * `viewfinder(x, y)` inside `[x0..x1) × [y0..y1)`. Flat ROIs keep `(0, 0)`.
     */
    private fun findAlignment(
        viewfinder: IntArray,
        develop: IntArray,
        width: Int,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
    ): Pair<Int, Int> {
        val n = (x1 - x0) * (y1 - y0)
        if (n <= 0) return 0 to 0

        var bestZncc = Double.NEGATIVE_INFINITY
        var bestDist2 = Int.MAX_VALUE
        var bestDx = 0
        var bestDy = 0

        for (dy in -MAX_SHIFT..MAX_SHIFT) {
            for (dx in -MAX_SHIFT..MAX_SHIFT) {
                var sumV = 0.0
                var sumD = 0.0
                var sumV2 = 0.0
                var sumD2 = 0.0
                var sumVD = 0.0
                for (y in y0 until y1) {
                    val vy = y * width
                    val oy = (y + dy) * width + dx
                    for (x in x0 until x1) {
                        val lv = luma(viewfinder[vy + x])
                        val ld = luma(develop[oy + x])
                        sumV += lv
                        sumD += ld
                        sumV2 += lv * lv
                        sumD2 += ld * ld
                        sumVD += lv * ld
                    }
                }
                val muV = sumV / n
                val muD = sumD / n
                val varV = sumV2 / n - muV * muV
                val varD = sumD2 / n - muD * muD
                if (varV <= 4.0 || varD <= 4.0) continue
                val zncc = (sumVD / n - muV * muD) / sqrt(varV * varD)
                val dist2 = dx * dx + dy * dy
                if (zncc > bestZncc + 1e-5 || (abs(zncc - bestZncc) <= 1e-5 && dist2 < bestDist2)) {
                    bestZncc = zncc
                    bestDist2 = dist2
                    bestDx = dx
                    bestDy = dy
                }
            }
        }
        return bestDx to bestDy
    }

    private fun meanWindowSsim(
        viewfinder: IntArray,
        develop: IntArray,
        width: Int,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
        shiftX: Int,
        shiftY: Int,
    ): Float {
        var total = 0.0
        var windows = 0
        val winN = 25.0
        for (cy in (y0 + 2) until (y1 - 2)) {
            for (cx in (x0 + 2) until (x1 - 2)) {
                var sumV = 0.0
                var sumD = 0.0
                var sumV2 = 0.0
                var sumD2 = 0.0
                var sumVD = 0.0
                for (wy in -2..2) {
                    val vy = (cy + wy) * width
                    val dy = (cy + wy + shiftY) * width + shiftX
                    for (wx in -2..2) {
                        val lv = luma(viewfinder[vy + cx + wx])
                        val ld = luma(develop[dy + cx + wx])
                        sumV += lv
                        sumD += ld
                        sumV2 += lv * lv
                        sumD2 += ld * ld
                        sumVD += lv * ld
                    }
                }
                val muV = sumV / winN
                val muD = sumD / winN
                val varV = maxOf(0.0, sumV2 / winN - muV * muV)
                val varD = maxOf(0.0, sumD2 / winN - muD * muD)
                val cov = sumVD / winN - muV * muD
                total += ssimTerm(muV, muD, varV, varD, cov)
                windows++
            }
        }
        return if (windows > 0) (total / windows).toFloat() else 1f
    }

    private fun globalSsim(viewfinder: IntArray, develop: IntArray): Float {
        val n = viewfinder.size.toDouble()
        if (n <= 0.0) return 1f
        var sumV = 0.0
        var sumD = 0.0
        var sumV2 = 0.0
        var sumD2 = 0.0
        var sumVD = 0.0
        for (i in viewfinder.indices) {
            val lv = luma(viewfinder[i])
            val ld = luma(develop[i])
            sumV += lv
            sumD += ld
            sumV2 += lv * lv
            sumD2 += ld * ld
            sumVD += lv * ld
        }
        val muV = sumV / n
        val muD = sumD / n
        val varV = maxOf(0.0, sumV2 / n - muV * muV)
        val varD = maxOf(0.0, sumD2 / n - muD * muD)
        val cov = sumVD / n - muV * muD
        return ssimTerm(muV, muD, varV, varD, cov).toFloat()
    }

    private fun ssimTerm(muV: Double, muD: Double, varV: Double, varD: Double, cov: Double): Double {
        val num = (2.0 * muV * muD + SSIM_C1) * (2.0 * cov + SSIM_C2)
        val den = (muV * muV + muD * muD + SSIM_C1) * (varV + varD + SSIM_C2)
        return if (den > 0.0) num / den else 1.0
    }

    private fun luma(argb: Int): Double {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return 0.299 * r + 0.587 * g + 0.114 * b
    }

    /** Converts sRGB 8-bit RGB to D65 CIELAB (`out[0..2]`) and returns relative linear luminance Y. */
    private fun rgbToLab(r8: Int, g8: Int, b8: Int, out: DoubleArray): Double {
        val r = srgbToLinear(r8 / 255.0)
        val g = srgbToLinear(g8 / 255.0)
        val b = srgbToLinear(b8 / 255.0)
        val x = 0.4124564 * r + 0.3575761 * g + 0.1804375 * b
        val y = 0.2126729 * r + 0.7151522 * g + 0.0721750 * b
        val z = 0.0193339 * r + 0.1191920 * g + 0.9503041 * b
        val fx = labF(x / D65_XN)
        val fy = labF(y)
        val fz = labF(z / D65_ZN)
        out[0] = 116.0 * fy - 16.0
        out[1] = 500.0 * (fx - fy)
        out[2] = 200.0 * (fy - fz)
        return y
    }

    private fun srgbToLinear(v: Double): Double =
        if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)

    private fun labF(t: Double): Double =
        if (t > LAB_EPSILON) cbrt(t) else (LAB_KAPPA * t + 16.0) / 116.0

    /**
     * Exact CIEDE2000 colour-difference formula (Sharma, Wu, Dalal 2005) with unity parametric
     * weighting factors `(kL = kC = kH = 1)`.
     */
    internal fun ciede2000(
        l1: Double,
        a1: Double,
        b1: Double,
        l2: Double,
        a2: Double,
        b2: Double,
    ): Double {
        val c1 = hypot(a1, b1)
        val c2 = hypot(a2, b2)
        val cBar7 = ((c1 + c2) * 0.5).pow(7)
        val g = 0.5 * (1.0 - sqrt(cBar7 / (cBar7 + POW_25_7)))

        val a1p = (1.0 + g) * a1
        val a2p = (1.0 + g) * a2
        val c1p = hypot(a1p, b1)
        val c2p = hypot(a2p, b2)

        val h1p = hueAngleDeg(a1p, b1, c1p)
        val h2p = hueAngleDeg(a2p, b2, c2p)

        val dLp = l2 - l1
        val dCp = c2p - c1p

        val cProd = c1p * c2p
        val dhp = when {
            cProd == 0.0 -> 0.0
            abs(h2p - h1p) <= 180.0 -> h2p - h1p
            h2p - h1p > 180.0 -> h2p - h1p - 360.0
            else -> h2p - h1p + 360.0
        }
        val dHp = 2.0 * sqrt(cProd) * sin(Math.toRadians(dhp * 0.5))

        val lBarp = (l1 + l2) * 0.5
        val cBarp = (c1p + c2p) * 0.5
        val hBarp = when {
            cProd == 0.0 -> h1p + h2p
            abs(h1p - h2p) <= 180.0 -> (h1p + h2p) * 0.5
            h1p + h2p < 360.0 -> (h1p + h2p + 360.0) * 0.5
            else -> (h1p + h2p - 360.0) * 0.5
        }

        val t = 1.0 -
            0.17 * cos(Math.toRadians(hBarp - 30.0)) +
            0.24 * cos(Math.toRadians(2.0 * hBarp)) +
            0.32 * cos(Math.toRadians(3.0 * hBarp + 6.0)) -
            0.20 * cos(Math.toRadians(4.0 * hBarp - 63.0))

        val dTheta = 30.0 * exp(-((hBarp - 275.0) / 25.0).pow(2))
        val cBarp7 = cBarp.pow(7)
        val rC = 2.0 * sqrt(cBarp7 / (cBarp7 + POW_25_7))
        val lTerm = (lBarp - 50.0).pow(2)
        val sL = 1.0 + (0.015 * lTerm) / sqrt(20.0 + lTerm)
        val sC = 1.0 + 0.045 * cBarp
        val sH = 1.0 + 0.015 * cBarp * t
        val rT = -sin(Math.toRadians(2.0 * dTheta)) * rC

        val lRatio = dLp / sL
        val cRatio = dCp / sC
        val hRatio = dHp / sH
        return sqrt(lRatio * lRatio + cRatio * cRatio + hRatio * hRatio + rT * cRatio * hRatio)
    }

    private fun hueAngleDeg(ap: Double, b: Double, cp: Double): Double {
        if (cp == 0.0) return 0.0
        val deg = atan2(b, ap) * (180.0 / PI)
        return if (deg < 0.0) deg + 360.0 else deg
    }

    private const val D65_XN = 0.95047
    private const val D65_ZN = 1.08883
    private const val LAB_EPSILON = 216.0 / 24389.0
    private const val LAB_KAPPA = 24389.0 / 27.0
    private const val POW_25_7 = 6103515625.0
    private const val SSIM_C1 = (0.01 * 255.0) * (0.01 * 255.0)
    private const val SSIM_C2 = (0.03 * 255.0) * (0.03 * 255.0)
    private const val MAX_SHIFT = 3
    private const val ROI_MARGIN = 0.05f
}
