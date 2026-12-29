package app.silvr.gl

import android.opengl.GLES30
import app.silvr.film.FilmStock
import app.silvr.film.Lut
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** How the developer should treat a frame. Amounts are multipliers on spektrafilm's defaults. */
data class DevelopSettings(
    /** Film exposure offset in stops relative to box speed (phone's metered grey = film's 0.18). */
    val filmEv: Float = 0f,
    val grainAmount: Float = 1f,
    val halationAmount: Float = 1f,
    /** Film gate long side in mm; null uses the stock's default [FilmStock.filmFormatMm]. */
    val filmFormatMm: Float? = null,
)

/**
 * How a camera texture holding 10-bit HLG (the adb `debug.silvr.preview_hdr` test) is read:
 * through the plain external sampler, which converts YUV to R′G′B′ itself, or as raw Y′CbCr through
 * GL_EXT_YUV_target, converted in the shader as BT.2020 limited range.
 */
enum class HlgSource { Sampler, Yuv }

/**
 * The film stage, shared by the live viewfinder (camera texture) and full-resolution
 * development (bitmap texture): spektrafilm halation, grain and the baked film + print LUT.
 * With [hlg] the camera texture is HLG-encoded BT.2020 and the shader turns it back into linear
 * sRGB scene light first ([Hlg]). Must be created and used on a thread with a current GL context.
 */
class FilmPipeline(shaders: ShaderSource, camera: Boolean, private val hlg: HlgSource? = null) {
    private val sourceDefine = if (camera) "CAMERA" else "IMAGE"
    private val sourceTarget = if (camera) android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES30.GL_TEXTURE_2D
    private val hlgDefines: Array<String> = when (hlg.takeIf { camera }) {
        null -> emptyArray()
        HlgSource.Sampler -> arrayOf("HLG")
        HlgSource.Yuv -> arrayOf("HLG", "HLG_YUV")
    }
    private val film = shaders.program("film.frag", sourceDefine, *hlgDefines)
    private val prefilter = shaders.program("film.frag", sourceDefine, "HALO_PREFILTER", *hlgDefines)

    /** Puts HLG's reference white at this linear level ([Hlg.referenceWhiteGain] by default). */
    var hlgGain: Float = app.silvr.film.Hlg.referenceWhiteGain.toFloat()
    private val blur = shaders.program("blur.frag")
    private val quad = FullscreenQuad()

    private val haloSource = TargetSlot(hdr = true)
    private val haloTemp = TargetSlot(hdr = true)
    private val halo = Array(3) { TargetSlot(hdr = true) }

    private var lutTexture = 0
    private var lutKey: String? = null
    private var lutSize = 0

    // Per-pipeline scratch & caches (GL thread only): zero allocations in the 60fps render loop.
    private val cachedHaloWeights = Array(4) { FloatArray(3) }
    private var cachedHaloStockId: String? = null
    private var cachedHaloAmount = Float.NaN

    private val cachedGrainSigma = FloatArray(3)
    private var cachedGrainStockId: String? = null
    private var cachedGrainAmount = Float.NaN
    private var cachedGrainPixelUm = Float.NaN
    private var cachedGrainBlurCenter = 1f
    private var cachedGrainBlurNeighbor = 0f

    /** Which LUT is loaded ([Lut.key]). */
    val loadedLutKey: String? get() = lutKey

    fun setLut(lut: Lut) {
        if (lutTexture != 0 && lut.size == lutSize) {
            updateLutTexture(lutTexture, lut.volume, lut.size)
        } else {
            deleteTexture(lutTexture)
            lutTexture = newLutTexture(lut.volume, lut.size)
            lutSize = lut.size
        }
        lutKey = lut.key
    }

    /**
     * Renders [source] into [target] at its size. [srcMatrix] maps output uv to source uv.
     * [frameSeed] varies the grain; keep it fixed for a still.
     */
    fun render(
        stock: FilmStock,
        source: Int,
        srcMatrix: FloatArray,
        settings: DevelopSettings,
        target: RenderTarget,
        frameSeed: Int,
        compare: Boolean = false,
        camera: FloatArray = app.silvr.film.CameraColor.IDENTITY,
    ) {
        if (compare) {
            target.bind()
            film.use()
            film.texture("uSrc", 0, sourceTarget, source)
            film.setMat4("uSrcMatrix", srcMatrix)
            setHlg(film)
            film.set("uCompare", 1f)
            quad.draw()
            return
        }

        val w = target.width
        val h = target.height
        val pixelUm = pixelPitchUm(settings.filmFormatMm ?: stock.filmFormatMm, w, h)
        val gain = 2f.pow(settings.filmEv) * stock.lutInputScale
        val scatterSpacing = scatterSpacingPx(stock, pixelUm)
        val scatterX = if (scatterSpacing > 0f) scatterSpacing / w else 0f
        val scatterY = if (scatterSpacing > 0f) scatterSpacing / h else 0f

        val haloOn = settings.halationAmount > 0f && hasHalation(stock)
        if (haloOn) renderHalation(stock, source, srcMatrix, gain, scatterX, scatterY, pixelUm, w, h, camera)

        target.bind()
        film.use()
        film.texture("uSrc", 0, sourceTarget, source)
        film.setMat4("uSrcMatrix", srcMatrix)
        film.set("uGain", gain)
        film.setMat3("uCamera", camera)
        setHlg(film)
        film.set("uScatter", scatterX, scatterY)
        film.texture("uLut", 1, GLES30.GL_TEXTURE_3D, lutTexture)
        film.set("uLutSize", lutSize.toFloat())
        film.set("uLutScale", stock.lutInputScale)
        film.set("uCompare", 0f)
        film.set("uPositive", if (stock.reversal) 1f else 0f)
        film.set("uBw", if (stock.bw) 1f else 0f)
        film.set("uHaloOn", if (haloOn) 1f else 0f)
        if (haloOn) {
            val weights = haloWeightsCached(stock, settings.halationAmount)
            film.texture("uHalo1", 2, halo[0].target!!.texture)
            film.set3("uHaloW1", weights[0])
            film.texture("uHalo2", 3, halo[1].target!!.texture)
            film.set3("uHaloW2", weights[1])
            film.texture("uHalo3", 4, halo[2].target!!.texture)
            film.set3("uHaloW3", weights[2])
            film.set3("uHaloNorm", weights[3])
        }
        if (settings.grainAmount > 0f) {
            ensureGrainCache(stock, settings.grainAmount, pixelUm)
            film.set3("uGrainSigma", cachedGrainSigma)
            film.set("uGrainBlur", cachedGrainBlurCenter, cachedGrainBlurNeighbor)
        } else {
            film.set3("uGrainSigma", ZERO3)
        }
        film.set("uGrainSeed", (frameSeed and 0xFFFF).toFloat())
        quad.draw()
    }

    private fun haloWeightsCached(stock: FilmStock, amount: Float): Array<FloatArray> {
        if (cachedHaloStockId != stock.id || cachedHaloAmount != amount) {
            fillHaloWeights(stock, amount, cachedHaloWeights)
            cachedHaloStockId = stock.id
            cachedHaloAmount = amount
        }
        return cachedHaloWeights
    }

    private fun ensureGrainCache(stock: FilmStock, grainAmount: Float, pixelUm: Float) {
        if (cachedGrainStockId == stock.id && cachedGrainAmount == grainAmount && cachedGrainPixelUm == pixelUm) return
        fillGrainSigma(stock, grainAmount, pixelUm, cachedGrainSigma)
        if (cachedGrainStockId != stock.id) {
            val blurPx = stock.grain.blurPx
            val n = exp(-1f / (2f * blurPx * blurPx))
            val norm = 1f + 4f * n
            cachedGrainBlurCenter = 1f / norm
            cachedGrainBlurNeighbor = n / norm
        }
        cachedGrainStockId = stock.id
        cachedGrainAmount = grainAmount
        cachedGrainPixelUm = pixelUm
    }

    private fun renderHalation(
        stock: FilmStock, source: Int, srcMatrix: FloatArray, gain: Float,
        scatterX: Float, scatterY: Float, pixelUm: Float, w: Int, h: Int, camera: FloatArray,
    ) {
        val sigmaPx = stock.halation.firstSigmaUm[0] / pixelUm
        // Blur at a resolution where sigma is 2-4 texels so the 16-tap kernel covers 3 sigma.
        val factor = max(1, ceil(sigmaPx / 4f).toInt())
        val lw = max(1, w / factor)
        val lh = max(1, h / factor)
        val sigma = sigmaPx * lw / w

        val src = haloSource.get(lw, lh)
        src.bind()
        prefilter.use()
        prefilter.texture("uSrc", 0, sourceTarget, source)
        prefilter.setMat4("uSrcMatrix", srcMatrix)
        prefilter.set("uGain", gain)
        prefilter.setMat3("uCamera", camera)
        setHlg(prefilter)
        prefilter.set("uScatter", scatterX, scatterY)
        quad.draw()

        // Three successive blurs of the same sigma give sigma * sqrt(1, 2, 3): spektrafilm's
        // bounce widths. Bind the blur program and kernel uniforms once for all 6 passes.
        val kernel = GaussianKernel.of(sigma)
        val stepX = 1f / lw
        val stepY = 1f / lh
        val temp = haloTemp.get(lw, lh)
        blur.use()
        blur.set("uCenter", kernel.center)
        blur.setInt("uTaps", kernel.taps)
        blur.set1v("uOffsets", kernel.offsets, 8)
        blur.set1v("uWeights", kernel.weights, 8)
        var input = src.texture
        for (k in 0 until 3) {
            temp.bind()
            blur.texture("uTex", 0, input)
            blur.set("uStep", stepX, 0f)
            quad.draw()
            val out = halo[k].get(lw, lh)
            out.bind()
            blur.texture("uTex", 0, temp.texture)
            blur.set("uStep", 0f, stepY)
            quad.draw()
            input = out.texture
        }
    }

    /** The HLG source's curve, primaries and (for [HlgSource.Yuv]) Y′CbCr conversion, from [app.silvr.film.Hlg]. */
    private fun setHlg(program: Program) {
        if (hlgDefines.isEmpty()) return
        val h = app.silvr.film.Hlg
        program.set("uHlg", h.A.toFloat(), h.B.toFloat(), h.C.toFloat())
        program.setMat3("uHlgMatrix", h.BT2020_TO_SRGB)
        program.set("uHlgGain", hlgGain)
        if (hlg == HlgSource.Yuv) {
            program.setMat3("uYuvMatrix", h.YCBCR_TO_RGB)
            program.set3("uYuvOffset", h.YUV_OFFSET)
            program.set3("uYuvScale", h.YUV_SCALE)
        }
    }

    fun release() {
        film.release(); prefilter.release(); blur.release(); quad.release()
        haloSource.release(); haloTemp.release(); halo.forEach { it.release() }
        deleteTexture(lutTexture)
        lutTexture = 0
        lutKey = null
        lutSize = 0
        cachedHaloStockId = null
        cachedGrainStockId = null
    }

    internal companion object {
        const val NEG_DMAX = 2.2f
        private val ZERO3 = floatArrayOf(0f, 0f, 0f)

        private fun hasHalation(stock: FilmStock): Boolean {
            val s = stock.halation.strength
            return s[0] > 0f || s[1] > 0f || s[2] > 0f
        }

        /** Physical size of one pixel on a [filmFormatMm] film gate in microns. */
        fun pixelPitchUm(filmFormatMm: Float, w: Int, h: Int): Float =
            filmFormatMm.coerceAtLeast(1f) * 1000f / max(1, max(w, h))

        /** Physical size of one pixel on [stock]'s default film gate in microns. */
        fun pixelPitchUm(stock: FilmStock, w: Int, h: Int): Float =
            pixelPitchUm(stock.filmFormatMm, w, h)

        internal fun scatterSpacingPx(stock: FilmStock, pixelUm: Float): Float {
            val hal = stock.halation
            val core = hal.scatterCoreUm[1]
            val tail = hal.scatterTailUm[1]
            val weight = hal.scatterTailWeight[1]
            // An exponential tail with decay constant t has variance 2 t^2 along each axis.
            val sigmaUm = sqrt((1f - weight) * core * core + weight * 2f * tail * tail)
            val sigmaPx = sigmaUm / pixelUm
            return if (sigmaPx < 0.45f) 0f else sigmaPx / 0.7071f
        }

        /** spektrafilm's in-emulsion scatter as one Gaussian, approximated by a spaced 3x3 binomial. */
        fun scatterStep(stock: FilmStock, pixelUm: Float, w: Int, h: Int): Pair<Float, Float> {
            val spacing = scatterSpacingPx(stock, pixelUm)
            return if (spacing <= 0f) 0f to 0f else (spacing / w) to (spacing / h)
        }

        /** Fills [out] (4×3) in place with per-bounce, per-channel weights and renormalization factor. */
        fun fillHaloWeights(stock: FilmStock, amount: Float, out: Array<FloatArray>) {
            val hal = stock.halation
            val bounces = min(3, max(1, hal.bounces))
            val d0 = 1f
            val d1 = if (1 < bounces) hal.bounceDecay else 0f
            val d2 = if (2 < bounces) hal.bounceDecay * hal.bounceDecay else 0f
            val total = d0 + d1 + d2
            for (c in 0 until 3) {
                val strength = hal.strength[c] * amount
                out[0][c] = strength * d0 / total
                out[1][c] = strength * d1 / total
                out[2][c] = strength * d2 / total
                out[3][c] = if (hal.renormalize) 1f / (1f + strength) else 1f
            }
        }

        /** Per-bounce, per-channel weights, then the renormalization factor. */
        fun haloWeights(stock: FilmStock, amount: Float): Array<FloatArray> =
            Array(4) { FloatArray(3) }.also { fillHaloWeights(stock, amount, it) }

        /** Fills [out] (3) in place with per-channel dye-cloud density std-dev (`uGrainSigma`). */
        fun fillGrainSigma(stock: FilmStock, grainAmount: Float, pixelUm: Float, out: FloatArray) {
            if (grainAmount <= 0f) {
                out[0] = 0f; out[1] = 0f; out[2] = 0f
                return
            }
            val grain = stock.grain
            val pixelArea = pixelUm * pixelUm
            for (c in 0 until 3) {
                val particles = (pixelArea / (grain.particleAreaUm2 * grain.particleScale[c])).coerceAtLeast(1f)
                out[c] = NEG_DMAX * 0.5f / sqrt(particles) * grainAmount
            }
        }

        /** Per-channel dye-cloud density std-dev (`uGrainSigma`) at the given pixel pitch. */
        fun grainSigma(stock: FilmStock, grainAmount: Float, pixelUm: Float): FloatArray =
            FloatArray(3).also { fillGrainSigma(stock, grainAmount, pixelUm, it) }

        /** Center and 4-neighbor weights (`uGrainBlur`) for the 5-tap cross grain correlation filter. */
        fun grainBlurWeights(stock: FilmStock): Pair<Float, Float> {
            val blurPx = stock.grain.blurPx
            val n = exp(-1f / (2f * blurPx * blurPx))
            val norm = 1f + 4f * n
            return (1f / norm) to (n / norm)
        }
    }
}

/** Gaussian weights folded into bilinear tap pairs (up to 16 texels each side). */
class GaussianKernel(val center: Float, val taps: Int, val offsets: FloatArray, val weights: FloatArray) {
    companion object {
        private val IDENTITY = GaussianKernel(1f, 0, FloatArray(8), FloatArray(8))
        private val cache = java.util.concurrent.ConcurrentHashMap<Int, GaussianKernel>()

        fun of(sigma: Float): GaussianKernel {
            if (!sigma.isFinite() || sigma <= 0f) return IDENTITY
            val key = (sigma * 100f).toInt().coerceAtLeast(1)
            return cache.computeIfAbsent(key) {
                val radius = min(16, ceil(sigma * 3f).toInt().coerceAtLeast(1))
                val w = FloatArray(radius + 1) { i -> exp(-(i * i) / (2f * sigma * sigma)) }
                val norm = w[0] + 2f * (1..radius).sumOf { w[it].toDouble() }.toFloat()
                val offsets = FloatArray(8)
                val weights = FloatArray(8)
                var taps = 0
                var i = 1
                while (i <= radius && taps < 8) {
                    val a = w[i] / norm
                    val b = if (i + 1 <= radius) w[i + 1] / norm else 0f
                    weights[taps] = a + b
                    offsets[taps] = if (a + b > 0f) (i * a + (i + 1) * b) / (a + b) else i.toFloat()
                    taps++
                    i += 2
                }
                GaussianKernel(w[0] / norm, taps, offsets, weights)
            }
        }
    }
}
