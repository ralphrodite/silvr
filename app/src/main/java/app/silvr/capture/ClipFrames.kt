package app.silvr.capture

import app.silvr.camera.AudioSync
import app.silvr.engine.NegsCatalog
import app.silvr.film.DngFacts
import app.silvr.film.Recipe
import app.silvr.film.VideoStocks
import org.json.JSONObject
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** The pure parts of a clip's develop ([ClipDeveloper]): what each frame renders with and how it's framed. */
internal object ClipFrames {
    /**
     * negs' settings for one frame of a clip, the way a still on the same [recipe] develops
     * ([Recipe.params]): the clip's stock and white balance (Lab's cast from this frame's
     * [facts], or the locked Kelvin), slides scanned (`scan_film`), lens correction and chroma
     * denoise, the RAW calibration plus [sensorGainEv] (the frame's gain past the RAW's ISO
     * range), the video gate's grain and halation scale ([gateMm], [VideoGate.mm]), sRGB for SDR
     * BT.709, and the frame's own grain [seed] so the grain moves.
     */
    fun params(recipe: Recipe, catalog: NegsCatalog, facts: DngFacts?, sensorGainEv: Float, gateMm: Float, seed: Int): JSONObject {
        val params = recipe.params(
            catalog,
            raw = true,
            rawGainEv = 0f,
            baselineExposureEv = sensorGainEv,
            outputColorSpace = "sRGB",
            rawFacts = facts,
        )
        params.getJSONObject("camera").put("film_format_mm", gateMm.toDouble())
        val filmRender = params.optJSONObject("film_render") ?: JSONObject().also { params.put("film_render", it) }
        val grain = filmRender.optJSONObject("grain") ?: JSONObject().also { filmRender.put("grain", it) }
        grain.put("seed", seed)
        val io = params.optJSONObject("io") ?: JSONObject().also { params.put("io", it) }
        io.put("output_color_space", "sRGB")
        return params
    }

    /** The paper a clip on [recipe] prints on: its own if set, otherwise video mode's ([VideoStocks.paperForVideo]). */
    fun paper(recipe: Recipe, catalog: NegsCatalog): String = recipe.paper ?: VideoStocks.paperForVideo(recipe.film, catalog)

    /**
     * The GL `uUvMatrix` (column-major) that draws the centred crop [crop] (`[uMin, vMin, uMax,
     * vMax]` from [app.silvr.film.VideoAspect.uvCropBounds], v down from the top row) of an RGBA
     * frame uploaded top row first into an output whose v runs up: the frame is flipped
     * vertically as well as cropped.
     */
    fun uvMatrix(crop: FloatArray): FloatArray {
        require(crop.size == 4)
        val (u0, v0, u1, v1) = crop.toList()
        return FloatArray(16).also {
            it[0] = u1 - u0
            it[5] = -(v1 - v0)
            it[10] = 1f
            it[12] = u0
            it[13] = v1
            it[15] = 1f
        }
    }

    /**
     * The largest size at most [width] x [height] with the same shape that the encoder takes:
     * aligned down to [widthAlign] and [heightAlign] (even at least), and shrunk in 2 % steps
     * while [supported] refuses it (a portrait frame past an encoder's height limit, say).
     * Falls back to the aligned size when nothing smaller is accepted either.
     */
    fun fitEncoderSize(width: Int, height: Int, widthAlign: Int, heightAlign: Int, supported: (Int, Int) -> Boolean): Pair<Int, Int> {
        val wa = evenStep(widthAlign)
        val ha = evenStep(heightAlign)
        fun aligned(scale: Double): Pair<Int, Int> =
            (((width * scale).toInt() / wa) * wa).coerceAtLeast(wa) to (((height * scale).toInt() / ha) * ha).coerceAtLeast(ha)
        val full = aligned(1.0)
        var scale = 1.0
        repeat(MAX_SHRINK_STEPS) {
            val size = aligned(scale)
            if (supported(size.first, size.second)) return size
            scale *= 0.98
        }
        return full
    }

    /**
     * The presentation time of each frame relative to frame 0 (ns), or null for a frame that
     * doesn't move time forward (an out-of-order or repeated sensor timestamp), which the encoder
     * would refuse. Gaps from dropped sensor frames stay: the MP4 keeps the real timing.
     */
    fun presentationTimes(timestampsNs: List<Long>): List<Long?> {
        if (timestampsNs.isEmpty()) return emptyList()
        val first = timestampsNs.first()
        var last = Long.MIN_VALUE
        return timestampsNs.map { ts ->
            val pts = ts - first
            if (pts > last) pts.also { last = it } else null
        }
    }

    /** How long the clip's [frames] last on screen: first to last timestamp plus one frame at [fps]. */
    fun durationNs(timestampsNs: List<Long>, fps: Int): Long {
        if (timestampsNs.isEmpty()) return 0L
        val frameNs = 1_000_000_000L / fps.coerceAtLeast(1)
        return (timestampsNs.max() - timestampsNs.first()).coerceAtLeast(0L) + frameNs
    }

    /** PCM frames covering [durationNs] at the track's rate. */
    fun audioFrames(durationNs: Long, sampleRate: Int = AudioSync.SAMPLE_RATE): Long =
        (durationNs.coerceAtLeast(0L).toDouble() * sampleRate / 1_000_000_000.0).roundToLong()

    /** [done] of [total] frames as a whole percentage, 0..100. */
    fun percent(done: Int, total: Int): Int =
        if (total <= 0) 0 else (100.0 * done.coerceIn(0, total) / total).roundToInt()

    private fun evenStep(step: Int): Int = step.coerceAtLeast(2).let { if (it % 2 == 0) it else it + 1 }

    private const val MAX_SHRINK_STEPS = 40
}
