package app.silvr.gl

import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** Live exposure meter display options for the camera viewfinder. */
enum class LumaMeterMode(val label: String, val showGraph: Boolean, val showZebra: Boolean) {
    Off("Off", false, false),
    Graph("Graph", true, false),
    GraphAndZebra("Graph + Warning", true, true);

    fun next(): LumaMeterMode = entries[(ordinal + 1) % entries.size]
}

data class LumaStats(
    val bins: FloatArray,
    val clippedFraction: Float,
) {
    val clippingAlert: Boolean get() = clippedFraction >= LumaAnalyzer.CLIP_ALERT_FRACTION
}

/** Pre-film scene tonal and chromaticity metrics sampled from the live camera feed. */
data class SceneToneStats(
    val dynamicRangeEv: Float = 4f,
    val highlightFraction: Float = 0f,
    val shadowFraction: Float = 0f,
    val meanChroma: Float = 0f,
)

/** Computes a compact luminance histogram and highlight-clipping metric from viewfinder frames. */
object LumaAnalyzer {
    const val BIN_COUNT = 32
    const val CLIP_THRESHOLD_BYTE = 245
    const val CLIP_ALERT_FRACTION = 0.015f

    /** Analyzes tightly packed RGBA8 pixels (e.g. direct OpenGL readback). */
    fun analyzeRgbaBytes(rgba: ByteArray, pixelCount: Int): LumaStats {
        if (pixelCount <= 0 || rgba.size < pixelCount * 4) return emptyStats()
        return accumulate(pixelCount) { index ->
            val base = index * 4
            val r = rgba[base].toInt() and 0xFF
            val g = rgba[base + 1].toInt() and 0xFF
            val b = rgba[base + 2].toInt() and 0xFF
            rec709Luma(r, g, b)
        }
    }

    /** Analyzes packed ARGB ints (e.g. Android bitmaps and JVM tests). */
    fun analyzeArgbPixels(pixels: IntArray): LumaStats {
        if (pixels.isEmpty()) return emptyStats()
        return accumulate(pixels.size) { index ->
            val p = pixels[index]
            val r = (p ushr 16) and 0xFF
            val g = (p ushr 8) and 0xFF
            val b = p and 0xFF
            rec709Luma(r, g, b)
        }
    }

    private inline fun accumulate(count: Int, lumaAt: (Int) -> Int): LumaStats {
        val raw = IntArray(BIN_COUNT)
        var clipped = 0
        for (i in 0 until count) {
            val y = lumaAt(i)
            val bin = ((y * BIN_COUNT) / 256).coerceIn(0, BIN_COUNT - 1)
            raw[bin]++
            if (y >= CLIP_THRESHOLD_BYTE) clipped++
        }
        val peak = raw.maxOrNull()?.coerceAtLeast(1) ?: 1
        val normalized = FloatArray(BIN_COUNT) { i -> (raw[i].toFloat() / peak).coerceIn(0f, 1f) }
        return LumaStats(bins = normalized, clippedFraction = clipped.toFloat() / count)
    }

    private fun rec709Luma(r: Int, g: Int, b: Int): Int =
        (0.2126f * r + 0.7152f * g + 0.0722f * b).roundToInt().coerceIn(0, 255)

    private fun emptyStats() = LumaStats(FloatArray(BIN_COUNT), 0f)

    /**
     * Summarizes pre-film contrast spread (p95/p10 stops), highlight/shadow extremes, and mean
     * saturation from tightly packed RGBA8 pixels.
     */
    fun analyzeSceneRgbaBytes(rgba: ByteArray, pixelCount: Int): SceneToneStats {
        if (pixelCount <= 0 || rgba.size < pixelCount * 4) return SceneToneStats()
        return accumulateScene(pixelCount) { index, consume ->
            val base = index * 4
            consume(
                rgba[base].toInt() and 0xFF,
                rgba[base + 1].toInt() and 0xFF,
                rgba[base + 2].toInt() and 0xFF,
            )
        }
    }

    /**
     * Summarizes pre-film contrast spread (p95/p10 stops), highlight/shadow extremes, and mean
     * saturation from packed ARGB ints (e.g. Android bitmaps in Editor scene analysis and JVM tests).
     */
    fun analyzeSceneArgbPixels(pixels: IntArray): SceneToneStats {
        if (pixels.isEmpty()) return SceneToneStats()
        return accumulateScene(pixels.size) { index, consume ->
            val p = pixels[index]
            consume((p ushr 16) and 0xFF, (p ushr 8) and 0xFF, p and 0xFF)
        }
    }

    private inline fun accumulateScene(
        pixelCount: Int,
        rgbAt: (Int, (r: Int, g: Int, b: Int) -> Unit) -> Unit,
    ): SceneToneStats {
        val hist = IntArray(256)
        var clipped = 0
        var shadows = 0
        var chromaSum = 0f
        for (index in 0 until pixelCount) {
            rgbAt(index) { r, g, b ->
                val y = rec709Luma(r, g, b)
                hist[y]++
                if (y >= CLIP_THRESHOLD_BYTE) clipped++
                if (y <= SHADOW_THRESHOLD_BYTE) shadows++
                val maxC = max(r, max(g, b))
                val minC = min(r, min(g, b))
                chromaSum += (maxC - minC) / 255f
            }
        }
        val p10Byte = percentileByte(hist, (pixelCount * 0.10f).roundToInt().coerceIn(0, pixelCount - 1))
        val p95Byte = percentileByte(hist, (pixelCount * 0.95f).roundToInt().coerceIn(0, pixelCount - 1))
        val p10Lin = srgbByteToLinear(p10Byte)
        val p95Lin = srgbByteToLinear(p95Byte)
        val drEv = log2(max(p95Lin, 1e-4f) / max(p10Lin, 1e-4f)).coerceIn(0f, 12f)
        return SceneToneStats(
            dynamicRangeEv = drEv,
            highlightFraction = clipped.toFloat() / pixelCount,
            shadowFraction = shadows.toFloat() / pixelCount,
            meanChroma = (chromaSum / pixelCount).coerceIn(0f, 1f),
        )
    }

    private fun percentileByte(hist: IntArray, targetIndex: Int): Int {
        var acc = 0
        for (i in 0 until hist.size) {
            acc += hist[i]
            if (acc > targetIndex) return i
        }
        return 255
    }

    private fun srgbByteToLinear(v: Int): Float {
        val x = v / 255f
        return if (x <= 0.04045f) x / 12.92f else ((x + 0.055f) / 1.055f).pow(2.4f)
    }

    private const val SHADOW_THRESHOLD_BYTE = 28
}
