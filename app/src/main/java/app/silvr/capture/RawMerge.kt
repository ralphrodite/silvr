package app.silvr.capture

import kotlin.math.pow
import kotlin.math.log2
import kotlin.math.ln
import kotlin.math.floor
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt
import kotlin.math.abs
import kotlin.math.cbrt
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Lightroom-style RAW HDR: bracketed DNGs of one scene merged into one DNG with less noise and
 * more highlight range. The frames are aligned (hand shake), merged per Bayer pixel in units of
 * the reference frame (brighter frames weigh more, near-clipped pixels are dropped), and
 * deghosted (a pixel that differs from the reference by more than its noise allows is left
 * out). The result replaces the reference DNG's pixels; every other tag stays, so negs reads it
 * as the same camera. Tone-mapping is left to negs' film curves.
 *
 * Handles what Android's DngCreator writes: uncompressed, one strip, 16-bit samples. Each frame
 * is decoded once into 16-bit samples and its file bytes dropped; the hot loops index arrays.
 */
object RawMerge {
    private const val TAG = "RawMerge"

    /** Stops of headroom over the reference frame's white in the merged file (from the −2 EV frame). */
    const val HEADROOM_EV = 2f
    private const val HEADROOM = 4f
    /** Nonzero black-level pedestal preserved in merged 16-bit DNGs (matching negs `raw_merge::MERGED_BLACK`). */
    internal const val MERGED_BLACK = 4096

    /**
     * Deghosting, per 2×2 quad: the mean over the quad's four sites of (difference / noise)². Pure
     * noise averages 1; up to [GHOST_LO] a frame counts fully, from [GHOST_HI] not at all, linear
     * between. One weight for all four colours, so a misaligned or moving edge is left out (or
     * blended) whole, never kept in some colours and not others (the coloured fringes of
     * SILVR_20261106_161710_145.jpg).
     */
    private const val GHOST_LO = 3f
    private const val GHOST_HI = 9f
    /**
     * A brighter bracket counts by its exposure (it gathered that much more light: less noise) only
     * in the shadows, below [SHADOW_LO] of the reference's clip level; from [SHADOW_HI] up it counts
     * like the reference, linear between. It is also the longest exposure, so the most blurred and
     * the furthest moved: weighted 3.8× everywhere, its edges a pixel or two off (too little for the
     * ghost test to tell from noise) outlined a foot and a blanket with dark specks
     * (SILVR_20261107_205733_522.jpg). Where the reference is well exposed it needs no help.
     */
    private const val SHADOW_LO = 0.02f
    private const val SHADOW_HI = 0.08f
    /**
     * Frames are lined up in whole quads (two pixels, to keep the colour filter's pattern), so up to a
     * pixel of misalignment remains, and across a strong edge that alternates light and dark quads: a
     * zipper of specks along a blanket's edge (SILVR_20261107_205733_522.jpg). Where the reference
     * shows an edge clearly above its noise (a difference of [EDGE_LO] noise widths, fully from
     * [EDGE_HI]), the other frames count down to [EDGE_MIN] and the reference's own edge stands; flat
     * areas, where noise shows, merge fully.
     */
    private const val EDGE_LO = 3f
    private const val EDGE_HI = 8f
    private const val EDGE_MIN = 0.2f
    /** Ghost scores are stored in steps of 1/this. */
    internal const val SCORE_STEPS = 16f

    /** Local alignment: tiles of this many quads (64 px), refined around the global shift. */
    internal const val TILE = 32
    /** Pyramid levels the tiles are searched over, and the search radius on the coarsest. */
    private const val TILE_LEVELS = 3
    private const val TILE_SEARCH = 4
    /** A tile moves off its starting shift only if that lowers its difference by this much. */
    private const val TILE_MARGIN = 0.04f

    /**
     * The merge's threads: two cores left for the viewfinder and the UI, and a lower priority
     * (nice 4, still in the foreground group) so they give way to them. The merge used every core
     * at normal priority, and the camera stuttered while it ran.
     */
    private val THREADS = (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 6)
    private val workers = java.util.concurrent.Executors.newFixedThreadPool(THREADS) { task ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT + 2)
            task.run()
        }, "merge").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    /**
     * For Gaussian noise of variance 1 at three sites a, b, c: the 25th percentile of
     * min((a − c)², (a − b)²), by numerical integration (the two differences share a).
     */
    private const val MIN_SQUARE_Q25 = 0.05831

    /** Pixels this close to white are treated as clipped. */
    private const val CLIP = 0.92f

    /**
     * How far a measured exposure ratio may be from the one the camera was asked for and still
     * stand ([alignTo]): measured quad by quad, brackets came within about 1% of what was asked.
     */
    private const val RATIO_TRUST = 0.1f
    /** Interquartile spread (stops) below which an aligned [quadRatio] histogram is tight enough to trust wider hardware exposure deviations. */
    private const val RATIO_TIGHT_IQR_STOPS = 0.25f
    /** Maximum deviation from asked (stops) trusted when [quadRatio] has a tight aligned histogram. */
    private const val RATIO_TRUST_TIGHT_STOPS = 1.05f
    /** Re-run alignment when the trusted exposure ratio differs from the initial guess by more than this. */
    private const val REALIGN_RATIO_DIFF = 0.08f
    /**
     * The quads a ratio is measured from ([quadRatio]): those both frames hold between these
     * fractions of their range, out of their noise and away from their clip.
     */
    private const val RATIO_LO = 0.01f
    private const val RATIO_HI = 0.5f
    /** The ratio histogram: ±1.5 stops around the guess, in 1/256-stop bins. */
    private const val RATIO_BINS_PER_STOP = 256f
    private const val RATIO_BINS = 768
    private const val RATIO_MIN_QUADS = 2000
    /** What a merge did, as one line for the log and the last burst's notes. */
    class Report(val text: String, private val reference: Dng, val gainEv: Float = 0f) {
        /** Writes the reference frame as it was captured (the merge rewrote its file), from memory. */
        fun writeReference(file: File) = reference.writeOriginal(file)

        override fun toString() = text
    }

    /**
     * A frame's exposure as the camera was set for it. The DNGs' own exposure tags can't tell the
     * brackets apart (on the POCO all three read the same), so the capture passes these along.
     */
    class Exposure(val timeNs: Long, val iso: Int) {
        internal val product: Double get() = timeNs.toDouble() * iso
    }

    /**
     * Merges [others] into [reference] (rewritten in place). [asked]: each other frame's exposure
     * against the reference's as the camera was set, when known. Returns null if it couldn't.
     */
    suspend fun merge(reference: File, others: List<File>, asked: List<Float>? = null): Report? {
        val session = Session(reference)
        others.forEachIndexed { i, frame ->
            val a = asked?.getOrNull(i)
            if (a != null) session.add(frame, a) else session.add(frame)
        }
        return session.finish()
    }

    /**
     * A merge fed frame by frame while the burst is still coming in. Each frame is read, its
     * noise measured and its shift against the reference found as soon as it's written, while
     * the camera takes the next; after the last frame only that frame's turn and the merge
     * itself are left. [finish] merges into [reference] (rewritten in place); [cancel] drops it
     * all and leaves the files alone. [exposure]: the reference's, as the camera was set.
     */
    class Session(private val reference: File, private val exposure: Exposure? = null) {
        private val scope = CoroutineScope(SupervisorJob() + workers)
        private val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        private val started = System.nanoTime()
        private val ref: Deferred<Prepared?> = scope.async { prepare(reference) }
        private val frames = mutableListOf<Deferred<Aligned?>>()

        /** Frames added so far, the reference not counted. */
        val size: Int
            @Synchronized get() = frames.size

        /** Reads, measures and aligns [frame] (taken at [exposure], when known) in the background. */
        fun add(frame: File, exposure: Exposure? = null) {
            val reference = this.exposure
            start(frame, if (reference != null && exposure != null) (exposure.product / reference.product).toFloat() else null)
        }

        /** [add] with the frame's exposure against the reference's, as the camera was set ([asked]). */
        internal fun add(frame: File, asked: Float) = start(frame, asked)

        @Synchronized
        private fun start(frame: File, asked: Float?) {
            if (cancelled.get()) return
            frames += scope.async {
                val r = ref.await() ?: return@async null
                val f = prepare(frame) ?: return@async null
                if (f.dng.width != r.dng.width || f.dng.height != r.dng.height || !f.dng.cfa.contentEquals(r.dng.cfa)) return@async null
                alignTo(r, f, asked?.takeIf { it > 0f && it.isFinite() })
            }
        }

        fun cancel() {
            cancelled.set(true)
            scope.cancel()
        }

        /** Waits for every frame, then merges. Returns null if cancelled or if there was nothing to merge. */
        suspend fun finish(): Report? {
            if (cancelled.get()) return null
            return try {
                withContext(workers) { mergeAll() }
            } finally {
                scope.cancel()
            }
        }

        private suspend fun mergeAll(): Report? {
            if (cancelled.get()) return null
            val waiting = System.nanoTime()
            val r = runCatching { ref.await() }.getOrNull() ?: return null
            val pending = synchronized(this) { frames.toList() }
            val aligned = pending.mapNotNull { runCatching { it.await() }.getOrNull() }
            if (cancelled.get() || aligned.isEmpty()) return null
            val ready = System.nanoTime()

            val all = listOf(r.dng) + aligned.map { it.dng }
            val ratios = FloatArray(all.size) { if (it == 0) 1f else aligned[it - 1].ratio }
            // Brighter brackets gathered more light: less noise, more weight.
            val weights = ratios.copyOf()
            val shifts = aligned.map { it.shifts }
            val ref = r.dng
            val out = ShortArray(ref.width * ref.height)
            val range = ref.white - ref.black.average().toFloat()
            // Only underexposed brackets (~0.5 EV+ darker than reference) capture highlights above
            // 1x reference. Keep headroom tight (1x on 0 EV stacks, 4x when -2 EV ran) so dim stacks
            // keep full 16-bit precision, while ensuring headroom >= 1 / minRatio avoids channel clips.
            val minRatio = ratios.min()
            val headroom = if (minRatio < 0.75f) max(HEADROOM, 1f / minRatio) else max(1f, 1f / minRatio)
            val gainEv = log2(headroom)
            val scale = (65535f - MERGED_BLACK) / (range * headroom)
            val quadRows = ref.height / 2
            val bands = THREADS
            // Every quad's ghost score for every frame first: the merge judges each quad with its
            // neighbours' scores, which the next band's rows hold.
            val scores = Array(all.size) { f -> if (f == 0) ByteArray(0) else ByteArray((ref.width / 2) * quadRows) }
            coroutineScope {
                (0 until bands).map { b ->
                    async { ghostScores(all, ratios, shifts, quadRows * b / bands, quadRows * (b + 1) / bands, scores) }
                }.awaitAll()
            }
            // How many of the other frames' samples were merged in (the rest were clipped or ghosts).
            val workersCount = bands.coerceIn(1, quadRows.coerceAtLeast(1))
            val stripRows = (quadRows / (workersCount * 4)).coerceIn(32, 64)
            val nextRow = java.util.concurrent.atomic.AtomicInteger(0)
            val kept = coroutineScope {
                (0 until workersCount).map {
                    async {
                        var sum = 0L
                        while (true) {
                            val r0 = nextRow.getAndAdd(stripRows)
                            if (r0 >= quadRows) break
                            val r1 = minOf(r0 + stripRows, quadRows)
                            sum += mergeQuads(all, ratios, weights, shifts, scores, r.luma.data, r0, r1, scale, out)
                        }
                        sum
                    }
                }.awaitAll()
            }.sum()
            val merged = System.nanoTime()
            if (cancelled.get()) return null
            ref.writeMerged(reference, out)
            val written = System.nanoTime()
            fun ms(a: Long, b: Long) = (b - a) / 1_000_000
            fun list(values: List<Float?>) = (listOf(1f) + values).map { if (it == null) "–" else "%.2f".format(it) }
            val report = Report(
                "merged ${all.size} frames ${ref.width}×${ref.height}: ratios ${ratios.map { "%.2f".format(it) }} " +
                    "(asked ${list(aligned.map { it.asked })}, measured ${list(aligned.map { it.measured })}), headroom ${"%.2f".format(gainEv)} EV, noise ${ref.noiseSummary}, " +
                    "offsets ${listOf(0 to 0) + shifts.map { it.globalX * 2 to it.globalY * 2 }}, " +
                    "tiles moved ${shifts.map { "${it.moved}/${it.dx.size}" }}, " +
                    "kept ${"%.1f".format(100.0 * kept / (out.size.toLong() * aligned.size))}% of the other frames' samples; " +
                    "reference read ${r.ms} ms, frames read+aligned ${aligned.map { it.ms }} ms (last: ${aligned.last().parts}), " +
                    "waited ${ms(waiting, ready)} ms for them, merge ${ms(ready, merged)} ms, write ${ms(merged, written)} ms: " +
                    "${ms(waiting, written)} ms after the last frame (${ms(started, written)} ms in all)",
                ref,
                gainEv,
            )
            Log.i(TAG, report.text)
            return report
        }
    }

    /** A frame read and measured: its samples and noise model, quarter-size luma at its own exposure. */
    private class Prepared(val dng: Dng, val luma: Plane, val small: Plane, val readMs: Long, val measureMs: Long) {
        val ms: Long get() = readMs + measureMs
    }

    /**
     * A frame lined up against the reference: its exposure ratio (from what the camera was [asked]
     * for and what the pixels [measured]) and per-tile shifts.
     */
    private class Aligned(
        val dng: Dng, val ratio: Float, val asked: Float?, val measured: Float?, val shifts: TileShifts, val ms: Long, val parts: String,
    )

    private fun prepare(file: File): Prepared? {
        val t0 = System.nanoTime()
        val dng = Dng.read(file) ?: return null
        val t1 = System.nanoTime()
        dng.measureNoise()
        val luma = Plane.quarterLuma(dng)
        val small = luma.half().half()
        return Prepared(dng, luma, small, (t1 - t0) / 1_000_000, (System.nanoTime() - t1) / 1_000_000)
    }

    /**
     * The frame's exposure against the reference, and its shift. The DNGs' exposure tags can't be
     * trusted to describe each bracket (on the POCO all three read the same), so the ratio comes
     * from what the camera was [asked] for, checked against the pixels. First, both lumas are
     * brought to the reference's exposure at the asked ratio (or, unknown, one measured from
     * mid-tones at 1/16 size), clipped where either frame stops recording, for a global shift and
     * each tile refined around it (hand rotation and lens distortion move the corners more than the
     * middle). Then the ratio is measured quad by quad with the frame lined up ([quadRatio]):
     * unaligned, two frames show different parts of the scene once the camera moves far (two shots
     * of a keyboard 220 px apart, at the same exposure, read 1.37). The measurement stands when
     * it's within [RATIO_TRUST] of the asked ratio, as sensor gains aren't exactly what's asked;
     * further off, the asked ratio does.
     */
    internal class QuadRatio(val ratio: Float, val iqrStops: Float)

    internal fun selectRatio(asked: Float?, measured: QuadRatio?, rough: Float): Float = when {
        asked == null -> measured?.ratio ?: rough
        measured != null && abs(ln(measured.ratio / asked)) <= ln(1f + RATIO_TRUST) -> measured.ratio
        measured != null && measured.iqrStops <= RATIO_TIGHT_IQR_STOPS && abs(log2(measured.ratio / asked)) <= RATIO_TRUST_TIGHT_STOPS -> measured.ratio
        else -> asked
    }

    private suspend fun alignTo(ref: Prepared, frame: Prepared, asked: Float?): Aligned {
        val t0 = System.nanoTime()
        val tagged = (frame.dng.exposureTime * frame.dng.iso / (ref.dng.exposureTime * ref.dng.iso)).toFloat()
        val rough = asked ?: measuredRatio(ref.small, frame.small, ref.dng, frame.dng) ?: tagged
        suspend fun alignWith(luma: Plane, r: Float): Pair<TileShifts, Triple<Long, Long, Long>> {
            val s0 = System.nanoTime()
            val clip = min(recordable(ref.dng, 1f), recordable(frame.dng, r))
            val refPyramid = Plane.pyramid(ref.luma.scaled(1f, clip))
            val pyramid = Plane.pyramid(luma.scaleInPlace(r, clip))
            val s1 = System.nanoTime()
            val global = align(refPyramid, pyramid)
            val s2 = System.nanoTime()
            val shifts = alignTiles(refPyramid, pyramid, global.first / 2, global.second / 2)
            val s3 = System.nanoTime()
            return shifts to Triple(s1 - s0, s2 - s1, s3 - s2)
        }
        // In place: the frame's luma isn't needed at its own exposure any more.
        var (shifts, timings) = alignWith(frame.luma, rough)
        val t3 = System.nanoTime()
        var measured = quadRatio(ref.dng, frame.dng, shifts, rough)
        var ratio = selectRatio(asked, measured, rough)
        if (abs(ln(ratio / rough)) > ln(1f + REALIGN_RATIO_DIFF)) {
            val (refinedShifts, _) = alignWith(Plane.quarterLuma(frame.dng), ratio)
            val refinedMeasured = quadRatio(ref.dng, frame.dng, refinedShifts, ratio)
            shifts = refinedShifts
            if (refinedMeasured != null) {
                measured = refinedMeasured
                ratio = selectRatio(asked, measured, ratio)
            }
        }
        val t4 = System.nanoTime()
        fun ms(ns: Long) = ns / 1_000_000
        return Aligned(
            frame.dng, ratio, asked, measured?.ratio, shifts, frame.ms + ms(t4 - t0),
            "read ${frame.readMs}, noise+luma ${frame.measureMs}, pyramids ${ms(timings.first)}, global ${ms(timings.second)}, tiles ${ms(timings.third)}, ratio ${ms(t4 - t3)} ms",
        )
    }

    /**
     * How much brighter [frame] is than [ref], measured at full resolution: the median ratio over
     * every other quad (each way) at its tile's shift, where neither frame clips a site and the
     * reference's level keeps both frames, at about [guess], clear of their noise and their clip.
     * Null if too few quads qualify. Measured at 1/16 size, blocks the brighter bracket clipped in
     * part went into the averages and the ratio came out low: a +2 EV bracket read 3.82 where its
     * quads say 3.95–3.99, and in bright light 2.99 (SILVR_20261107_211323_455.jpg), which merged
     * its shadows a third too bright, in tile-shaped patches where the bracket dropped out (a
     * moving knee) and in steps along its clip line.
     */
    private fun quadRatio(ref: Dng, frame: Dng, shifts: TileShifts, guess: Float): QuadRatio? {
        val w = ref.width
        val h = ref.height
        val rpx = ref.pixels
        val fpx = frame.pixels
        val rb = ref.black
        val fb = frame.black
        val satR = FloatArray(4) { (ref.white - rb[it]) * CLIP }
        val satF = FloatArray(4) { (frame.white - fb[it]) * CLIP }
        val range = (ref.white - rb.average().toFloat()) * 4f
        val lo = range * max(RATIO_LO, RATIO_LO / guess)
        val hi = range * min(RATIO_HI, RATIO_HI / guess)
        if (lo >= hi) return null
        val centre = log2(guess)
        val counts = IntArray(RATIO_BINS)
        var n = 0
        for (qy in 0 until h / 2 step 2) {
            val y = 2 * qy
            val tileRow = min(qy / TILE, shifts.tilesY - 1) * shifts.tilesX
            for (qx in 0 until w / 2 step 2) {
                val x = 2 * qx
                val tile = tileRow + min(qx / TILE, shifts.tilesX - 1)
                val xx = x + 2 * shifts.dx[tile]
                val yy = y + 2 * shifts.dy[tile]
                if (xx < 0 || yy < 0 || xx + 1 >= w || yy + 1 >= h) continue
                var a = 0f
                var b = 0f
                var clipped = false
                for (k in 0 until 4) {
                    val va = (rpx[(y + (k shr 1)) * w + x + (k and 1)].toInt() and 0xFFFF) - rb[k]
                    val vb = (fpx[(yy + (k shr 1)) * w + xx + (k and 1)].toInt() and 0xFFFF) - fb[k]
                    if (va >= satR[k] || vb >= satF[k]) clipped = true
                    a += va
                    b += vb
                }
                if (clipped || a < lo || a > hi || b <= 0f) continue
                val bin = floor((log2(b / a) - centre) * RATIO_BINS_PER_STOP).toInt() + RATIO_BINS / 2
                if (bin < 0 || bin >= RATIO_BINS) continue
                counts[bin]++
                n++
            }
        }
        if (n < RATIO_MIN_QUADS) return null
        var seen = 0
        var p25 = -1
        var p50 = -1
        var p75 = -1
        for (bin in counts.indices) {
            seen += counts[bin]
            if (p25 < 0 && 4 * seen >= n) p25 = bin
            if (p50 < 0 && 2 * seen >= n) p50 = bin
            if (p75 < 0 && 4 * seen >= 3 * n) {
                p75 = bin
                break
            }
        }
        if (p25 < 0 || p50 < 0 || p75 < 0) return null
        val ratio = 2f.pow(centre + (p50 - RATIO_BINS / 2 + 0.5f) / RATIO_BINS_PER_STOP)
        val iqrStops = max(0, p75 - p25) / RATIO_BINS_PER_STOP
        return QuadRatio(ratio, iqrStops)
    }

    /** The brightest quad sum [d] still records detail at, in reference units. */
    private fun recordable(d: Dng, ratio: Float) = (d.white - d.black.average().toFloat()) * 4f * CLIP / ratio

    /**
     * Merges quad rows [qy0, qy1): each 2×2 quad of the reference with the same quad of the other
     * frames at their tile's shift, in reference units, weighted by exposure and by one ghost
     * weight per quad (where the reference clipped, a frame darker than its clip level counts as
     * a ghost). A frame with any site clipped in the quad sits it out. A site no frame
     * could give (clipped everywhere) makes the quad a highlight: neutral white under the shot's
     * white balance, at least as bright as the brightest frame's clip level, so it renders white
     * rather than magenta (SILVR_20261106_170739_043.jpg).
     */
    private fun mergeQuads(
        frames: List<Dng>, ratios: FloatArray, weights: FloatArray, shifts: List<TileShifts>, scores: Array<ByteArray>,
        refLuma: FloatArray, qy0: Int, qy1: Int, scale: Float, out: ShortArray,
    ): Long {
        var kept = 0L
        val n = frames.size
        val w = frames[0].width
        val h = frames[0].height
        val px = Array(n) { frames[it].pixels }
        val black = Array(n) { frames[it].black }
        val sat = Array(n) { f -> FloatArray(4) { c -> (frames[f].white - frames[f].black[c]) * CLIP } }
        val slope = FloatArray(n) { frames[it].noiseSlope }
        val floor = FloatArray(n) { frames[it].noiseFloor }
        val inverse = FloatArray(n) { 1f / ratios[it] }
        // Neutral white per CFA site: R and B at the share white balance gives them back.
        val neutral = frames[0].neutral
        val gNeutral = neutral[1].takeIf { it > 0f } ?: 1f
        val whiteShare = FloatArray(4) { k -> (neutral[frames[0].cfa[k].toInt().coerceIn(0, 2)] / gNeutral).takeIf { it > 0f } ?: 1f }
        // The brightest level any frame could still record, in reference units.
        val brightest = (0 until n).maxOf { f -> (frames[f].white - frames[f].black.average().toFloat()) * inverse[f] }
        val tilesX = shifts.firstOrNull()?.tilesX ?: 1
        val tilesY = shifts.firstOrNull()?.tilesY ?: 1
        val sdx = Array(n) { f -> if (f == 0) IntArray(0) else shifts[f - 1].dx }
        val sdy = Array(n) { f -> if (f == 0) IntArray(0) else shifts[f - 1].dy }

        val v0 = FloatArray(4)
        val ok0 = BooleanArray(4)
        val vf = FloatArray(4)
        val sum = FloatArray(4)
        val invSat0 = FloatArray(4) { 1f / sat[0][it] }
        // The ghost weight for every stored score, looked up rather than worked out per quad.
        val ghost = FloatArray(256) { ghostWeight(it / SCORE_STEPS) }
        val wsum = FloatArray(4)
        val refPx = px[0]
        val qw = w / 2
        val qy1Limit = h / 2
        val cfa = frames[0].cfa
        val radius = 4
        val ringRows = 16 // >= 2 * radius + 1 so neighbors in [outQy - 4, outQy + 4] stay resident
        val ringMask = ringRows - 1
        val qEst = FloatArray(ringRows * qw * 4)
        val qMask = ByteArray(ringRows * qw)
        val rowUnionMask = IntArray(ringRows)
        val frameW = FloatArray(n)
        val clipFloor = FloatArray(4)

        fun reconstructSite(outQy: Int, qx: Int, base: Int, mask: Int, k: Int): Float {
            for (k2 in 0 until 4) {
                if (k2 != k && cfa[k2] == cfa[k] && (mask and (1 shl k2)) != 0) {
                    return max(qEst[base + k], qEst[base + k2])
                }
            }
            var guideSumHere = 0f
            for (g in 0 until 4) if ((mask and (1 shl g)) != 0) guideSumHere += max(0f, qEst[base + g])
            if (guideSumHere <= 0f) return Float.NaN

            val minY = max(0, outQy - radius)
            val maxY = min(qy1Limit - 1, outQy + radius)
            val minX = max(0, qx - radius)
            val maxX = min(qw - 1, qx + radius)
            val minTarget = qEst[base + k] * 0.25f
            val needBit = 1 shl k
            val multiGuide = Integer.bitCount(mask) > 1
            val invGuideSumHere = 1f / guideSumHere
            val g0 = if ((mask and 1) != 0) max(0f, qEst[base]) * invGuideSumHere else 0f
            val g1 = if ((mask and 2) != 0) max(0f, qEst[base + 1]) * invGuideSumHere else 0f
            val g2 = if ((mask and 4) != 0) max(0f, qEst[base + 2]) * invGuideSumHere else 0f
            val g3 = if ((mask and 8) != 0) max(0f, qEst[base + 3]) * invGuideSumHere else 0f
            val nGuideThresh = guideSumHere * 0.20f
            var weightSum = 0f
            var ratioSum = 0f

            for (ny in minY..maxY) {
                val nRingRow = ny and ringMask
                if ((rowUnionMask[nRingRow] and needBit) == 0) continue
                val dy = ny - outQy
                val dy2 = dy * dy
                val nRow = nRingRow * qw
                for (nx in minX..maxX) {
                    if (nx == qx && ny == outQy) continue
                    val nQi = nRow + nx
                    val nMask = qMask[nQi].toInt() and 0xF
                    if ((nMask and mask) != mask || (nMask and needBit) == 0) continue
                    val nBase = nQi * 4
                    val nK = qEst[nBase + k]
                    if (nK < minTarget) continue
                    val ng0 = if ((mask and 1) != 0) max(0f, qEst[nBase]) else 0f
                    val ng1 = if ((mask and 2) != 0) max(0f, qEst[nBase + 1]) else 0f
                    val ng2 = if ((mask and 4) != 0) max(0f, qEst[nBase + 2]) else 0f
                    val ng3 = if ((mask and 8) != 0) max(0f, qEst[nBase + 3]) else 0f
                    val nGuideSum = ng0 + ng1 + ng2 + ng3
                    if (nGuideSum < nGuideThresh) continue
                    val invNGuideSum = 1f / nGuideSum
                    var chromaDiff = 0f
                    if (multiGuide) {
                        if ((mask and 1) != 0) chromaDiff += kotlin.math.abs(g0 - ng0 * invNGuideSum)
                        if ((mask and 2) != 0) chromaDiff += kotlin.math.abs(g1 - ng1 * invNGuideSum)
                        if ((mask and 4) != 0) chromaDiff += kotlin.math.abs(g2 - ng2 * invNGuideSum)
                        if ((mask and 8) != 0) chromaDiff += kotlin.math.abs(g3 - ng3 * invNGuideSum)
                        if (chromaDiff > 0.25f) continue
                    }
                    val dx = nx - qx
                    val wDist = nK / ((dx * dx + dy2).toFloat() * (1f + chromaDiff * chromaDiff * 16f))
                    ratioSum += wDist * (nK * invNGuideSum)
                    weightSum += wDist
                }
            }
            if (weightSum <= 0f) return Float.NaN
            val floorVal = qEst[base + k]
            return (guideSumHere * (ratioSum / weightSum)).coerceIn(floorVal, max(floorVal, brightest * whiteShare[k]) * 8f)
        }

        val maxWhiteShare = max(1f, max(max(whiteShare[0], whiteShare[1]), max(whiteShare[2], whiteShare[3])))
        val maxNeutralLevel = (65535f - MERGED_BLACK) / (scale * maxWhiteShare)
        val cLevel = FloatArray(3)

        fun emitRow(outQy: Int) {
            val y = 2 * outQy
            val rowOff = (outQy and ringMask) * qw
            for (qx in 0 until qw) {
                val x = 2 * qx
                val qi = rowOff + qx
                val base = qi * 4
                val mask = qMask[qi].toInt() and 0xF
                if (mask == 15) {
                    for (k in 0 until 4) {
                        out[(y + (k shr 1)) * w + x + (k and 1)] =
                            (MERGED_BLACK + qEst[base + k] * scale).roundToInt().coerceIn(0, 65535).toShort()
                    }
                    continue
                }
                if (mask == 0) {
                    // All four sites clipped in every participating frame: keep neutral under the
                    // shot's white balance at the participating frames' clip level, capped to the
                    // container's neutral ceiling so no channel clamps early and shifts hue.
                    var level = 0f
                    for (k in 0 until 4) level = max(level, qEst[base + k] / whiteShare[k])
                    level = min(level, maxNeutralLevel)
                    for (k in 0 until 4) {
                        out[(y + (k shr 1)) * w + x + (k and 1)] =
                            (MERGED_BLACK + level * whiteShare[k] * scale).roundToInt().coerceIn(0, 65535).toShort()
                    }
                    continue
                }
                var fallbackReady = false
                var unclippedColors = 0
                var singleUnclipped = 0f
                for (k in 0 until 4) {
                    val v = if ((mask and (1 shl k)) != 0) {
                        qEst[base + k]
                    } else {
                        val rSite = reconstructSite(outQy, qx, base, mask, k)
                        if (!rSite.isNaN()) {
                            rSite
                        } else {
                            if (!fallbackReady) {
                                fallbackReady = true
                                unclippedColors = 0
                                singleUnclipped = 0f
                                for (c in 0 until 3) {
                                    var s = 0f
                                    var cnt = 0
                                    var hasUnclipped = false
                                    for (j in 0 until 4) {
                                        if (cfa[j].toInt().coerceIn(0, 2) == c) {
                                            val value = max(0f, qEst[base + j] / whiteShare[j])
                                            if ((mask and (1 shl j)) != 0) {
                                                if (!hasUnclipped) {
                                                    s = 0f
                                                    cnt = 0
                                                    hasUnclipped = true
                                                }
                                                s += value
                                                cnt++
                                            } else if (!hasUnclipped) {
                                                s += value
                                                cnt++
                                            }
                                        }
                                    }
                                    if (cnt > 0) {
                                        cLevel[c] = s / cnt
                                        if (hasUnclipped) {
                                            unclippedColors++
                                            singleUnclipped = cLevel[c]
                                        }
                                    } else {
                                        cLevel[c] = 0f
                                    }
                                }
                            }
                            val targetC = cfa[k].toInt().coerceIn(0, 2)
                            val m = 0.5f * (
                                cbrt(cLevel[(targetC + 1) % 3].toDouble()).toFloat() +
                                    cbrt(cLevel[(targetC + 2) % 3].toDouble()).toFloat()
                                )
                            var est = m * m * m
                            if (unclippedColors == 1) est = max(est, singleUnclipped)
                            max(qEst[base + k], est * whiteShare[k])
                        }
                    }
                    out[(y + (k shr 1)) * w + x + (k and 1)] = (MERGED_BLACK + v * scale).roundToInt().coerceIn(0, 65535).toShort()
                }
            }
        }

        val warm0 = max(0, qy0 - radius)
        val warm1 = min(qy1Limit, qy1 + radius)
        for (qy in warm0 until warm1) {
            val countHere = qy in qy0 until qy1
            val y = 2 * qy
            val tileRow = min(qy / TILE, tilesY - 1) * tilesX
            val qyRingRow = qy and ringMask
            val ringRowOff = qyRingRow * qw
            var rowOrMask = 0
            for (qx in 0 until qw) {
                val x = 2 * qx
                val tile = tileRow + min(qx / TILE, tilesX - 1)
                var refQuad = true
                for (k in 0 until 4) {
                    val v = (refPx[(y + (k shr 1)) * w + x + (k and 1)].toInt() and 0xFFFF) - black[0][k]
                    v0[k] = v
                    ok0[k] = v < sat[0][k]
                    if (!ok0[k]) refQuad = false
                    clipFloor[k] = if (!ok0[k]) v else 0f
                }
                // The reference gives all four sites or none in the primary pass: with one site clipped
                // (often green first), full-quad other frames recover all four sites; only if no full
                // quad exists do ghost-clean frames fill remaining unclipped sites for ratio recovery.
                // Its unclipped sites still judge the other frames for ghosts.
                for (k in 0 until 4) {
                    sum[k] = if (refQuad) v0[k] * weights[0] else 0f
                    wsum[k] = if (refQuad) weights[0] else 0f
                }
                // How much of a shadow this quad is: brighter brackets count by their exposure only
                // there (see [SHADOW_LO]).
                var peak = 0f
                for (k in 0 until 4) peak = max(peak, v0[k] * invSat0[k])
                val shadow = ((SHADOW_HI - peak) / (SHADOW_HI - SHADOW_LO)).coerceIn(0f, 1f)
                // How strong an edge the reference shows here, against its noise (see [EDGE_LO]).
                val edge = edgeFactor(refLuma, qw, qy1Limit, qx, qy, slope[0], floor[0])
                frameW[0] = weights[0]
                for (f in 1 until n) {
                    frameW[f] = 0f
                    val xx = x + 2 * sdx[f][tile]
                    val yy = y + 2 * sdy[f][tile]
                    if (xx < 0 || yy < 0 || xx + 1 >= w || yy + 1 >= h) continue
                    var usable = true
                    for (k in 0 until 4) {
                        val v = (px[f][(yy + (k shr 1)) * w + xx + (k and 1)].toInt() and 0xFFFF) - black[f][k]
                        vf[k] = v
                        if (v >= sat[f][k]) usable = false
                    }
                    val inv = inverse[f]
                    val base = if (weights[f] > 1f) 1f + (weights[f] - 1f) * shadow else weights[f]
                    val wf = base * edge * ghost[neighbourhoodScore(scores[f], qw, qy1Limit, qx, qy)]
                    if (wf <= 0f) continue
                    frameW[f] = wf
                    for (k in 0 until 4) if (vf[k] >= sat[f][k]) clipFloor[k] = max(clipFloor[k], vf[k] * inv)
                    if (!usable) continue
                    for (k in 0 until 4) {
                        sum[k] += vf[k] * inv * wf
                        wsum[k] += wf
                    }
                    if (countHere) kept += 4
                }
                var anyMissing = false
                for (k in 0 until 4) if (wsum[k] <= 0f) anyMissing = true
                if (anyMissing) {
                    for (k in 0 until 4) {
                        if (ok0[k]) {
                            sum[k] += v0[k] * weights[0]
                            wsum[k] += weights[0]
                        }
                    }
                    for (f in 1 until n) {
                        val wf = frameW[f]
                        if (wf <= 0f) continue
                        val xx = x + 2 * sdx[f][tile]
                        val yy = y + 2 * sdy[f][tile]
                        val inv = inverse[f]
                        for (k in 0 until 4) {
                            val v = (px[f][(yy + (k shr 1)) * w + xx + (k and 1)].toInt() and 0xFFFF) - black[f][k]
                            if (v < sat[f][k]) {
                                sum[k] += v * inv * wf
                                wsum[k] += wf
                                if (countHere) kept++
                            }
                        }
                    }
                }
                val qi = ringRowOff + qx
                val qBase = qi * 4
                var mask = 0
                for (k in 0 until 4) {
                    if (wsum[k] > 0f) {
                        qEst[qBase + k] = sum[k] / wsum[k]
                        mask = mask or (1 shl k)
                    } else {
                        qEst[qBase + k] = clipFloor[k]
                    }
                }
                rowOrMask = rowOrMask or mask
                qMask[qi] = mask.toByte()
            }
            rowUnionMask[qyRingRow] = rowOrMask
            val outQy = qy - radius
            if (outQy in qy0 until qy1) emitRow(outQy)
        }
        for (outQy in max(qy0, warm1 - radius) until qy1) emitRow(outQy)
        return kept
    }

    /**
     * Each quad's ghost score for each other frame, over quad rows [qy0, qy1): the mean over its four
     * sites of (difference / noise)², in 1/[SCORE_STEPS] steps up to 255 (well past [GHOST_HI]); 0
     * where the frame has nothing to give (clipped, or shifted off the picture).
     */
    private fun ghostScores(frames: List<Dng>, ratios: FloatArray, shifts: List<TileShifts>, qy0: Int, qy1: Int, scores: Array<ByteArray>) {
        val n = frames.size
        val w = frames[0].width
        val h = frames[0].height
        val qw = w / 2
        val px = Array(n) { frames[it].pixels }
        val black = Array(n) { frames[it].black }
        val sat = Array(n) { f -> FloatArray(4) { c -> (frames[f].white - frames[f].black[c]) * CLIP } }
        val slope = FloatArray(n) { frames[it].noiseSlope }
        val floor = FloatArray(n) { frames[it].noiseFloor }
        val inverse = FloatArray(n) { 1f / ratios[it] }
        val tilesX = shifts.firstOrNull()?.tilesX ?: 1
        val tilesY = shifts.firstOrNull()?.tilesY ?: 1
        val v0 = FloatArray(4)
        val ok0 = BooleanArray(4)
        val var0 = FloatArray(4)
        val vf = FloatArray(4)
        for (qy in qy0 until qy1) {
            val y = 2 * qy
            val tileRow = min(qy / TILE, tilesY - 1) * tilesX
            for (qx in 0 until qw) {
                val x = 2 * qx
                val tile = tileRow + min(qx / TILE, tilesX - 1)
                for (k in 0 until 4) {
                    val v = (px[0][(y + (k shr 1)) * w + x + (k and 1)].toInt() and 0xFFFF) - black[0][k]
                    v0[k] = v
                    ok0[k] = v < sat[0][k]
                    var0[k] = max(0.25f, slope[0] * max(0f, v) + floor[0])
                }
                for (f in 1 until n) {
                    val xx = x + 2 * shifts[f - 1].dx[tile]
                    val yy = y + 2 * shifts[f - 1].dy[tile]
                    val at = qy * qw + qx
                    if (xx < 0 || yy < 0 || xx + 1 >= w || yy + 1 >= h) { scores[f][at] = 0; continue }
                    var okMask = 0
                    var okCount = 0
                    for (k in 0 until 4) {
                        val v = (px[f][(yy + (k shr 1)) * w + xx + (k and 1)].toInt() and 0xFFFF) - black[f][k]
                        vf[k] = v
                        if (v < sat[f][k]) {
                            okMask = okMask or (1 shl k)
                            okCount++
                        }
                    }
                    if (okCount == 0) { scores[f][at] = 0; continue }
                    val inv = inverse[f]
                    var d = 0f
                    for (k in 0 until 4) {
                        if ((okMask and (1 shl k)) == 0) continue
                        val varF = max(0.25f, slope[f] * max(0f, vf[k]) + floor[f])
                        // Where the reference clipped, the frame has to be at least as bright to
                        // show the same thing (a darker bracket recovering the highlight is); below
                        // that it sees something else. Taken untested, a frame a pixel off filled
                        // clipped white text with the background beside it: hollow letters
                        // (SILVR_20261106_233039_753.jpg).
                        val diff = if (ok0[k]) vf[k] * inv - v0[k] else min(0f, vf[k] * inv - sat[0][k])
                        d += diff * diff / (var0[k] + varF * inv * inv)
                    }
                    scores[f][at] = min(255, (d / okCount * SCORE_STEPS).roundToInt()).toByte()
                }
            }
        }
    }

    /**
     * A quad's ghost score judged with its neighbours: the larger of its own and the second highest
     * in its 3×3 neighbourhood. Alone, each quad decided for itself, and along an edge a frame didn't
     * quite line up with (a foot that moved, a spinning fan) the quads that happened to pass kept the
     * frame's background: dark specks outlined the edge (SILVR_20261107_205733_522.jpg, where the
     * brightest bracket, weighted 3.8×, moved most). A misaligned edge raises several neighbours, so
     * the whole edge leaves the frame out; one stray neighbour in plain noise doesn't.
     */
    internal fun neighbourhoodScore(s: ByteArray, qw: Int, qh: Int, qx: Int, qy: Int): Int {
        val centre = s[qy * qw + qx].toInt() and 0xFF
        var first = 0
        var second = 0
        for (j in max(0, qy - 1)..min(qh - 1, qy + 1)) for (i in max(0, qx - 1)..min(qw - 1, qx + 1)) {
            val v = s[j * qw + i].toInt() and 0xFF
            if (v > first) { second = first; first = v } else if (v > second) second = v
        }
        return max(centre, second)
    }

    /**
     * How much the other frames count at quad ([qx], [qy]): 1 where the reference is flat, down to
     * [EDGE_MIN] across a strong edge, from the reference's quad sums ([luma], its quarter-size
     * plane) to the left and right and above and below, against the noise of such a difference.
     * Compared squared, so the square root is only taken on the ramp between [EDGE_LO] and [EDGE_HI].
     */
    private fun edgeFactor(luma: FloatArray, qw: Int, qh: Int, qx: Int, qy: Int, slope: Float, floor: Float): Float {
        if (qx < 1 || qy < 1 || qx + 1 >= qw || qy + 1 >= qh) return 1f
        val at = qy * qw + qx
        val g = max(abs(luma[at + 1] - luma[at - 1]), abs(luma[at + qw] - luma[at - qw]))
        // The noise of a difference of two quad sums: 2 × 4 sites at about this level.
        val variance = 8f * max(0.25f, slope * luma[at] / 4f + floor)
        val g2 = g * g
        if (g2 <= EDGE_LO * EDGE_LO * variance) return 1f
        if (g2 >= EDGE_HI * EDGE_HI * variance) return EDGE_MIN
        val snr = g / sqrt(variance)
        return 1f - (1f - EDGE_MIN) * (snr - EDGE_LO) / (EDGE_HI - EDGE_LO)
    }

    /** The ghost weight for a quad's mean (difference / noise)²: see [GHOST_LO]. */
    internal fun ghostWeight(meanSquared: Float): Float = when {
        meanSquared <= GHOST_LO -> 1f
        meanSquared >= GHOST_HI -> 0f
        else -> (GHOST_HI - meanSquared) / (GHOST_HI - GHOST_LO)
    }

    /** A frame's shift per tile, in quads, row-major over [tilesX]×[tilesY] tiles of [TILE] quads. */
    internal class TileShifts(
        val tilesX: Int, val tilesY: Int, val dx: IntArray, val dy: IntArray,
        val globalX: Int, val globalY: Int,
    ) {
        /** Tiles that moved off the global shift. */
        val moved: Int get() = dx.indices.count { dx[it] != globalX || dy[it] != globalY }
    }

    /**
     * Each tile's shift, in quads: on the pyramid's coarsest searched level, the best within
     * ±[TILE_SEARCH] of the global shift ([gx], [gy], quads) or of no shift at all, whichever
     * matches clearly better; then ±1 per finer level. A tile only moves off where it starts when
     * that clearly lowers its difference, and a 3×3 median keeps lone tiles from straying in flat
     * or noisy areas.
     *
     * No shift is the other start because the global search can be fooled while the camera stays
     * put: a laptop screen's flicker bands each frame differently, and lining the bands up slid
     * two frames of SILVR_20261106_204516_851.jpg 45 quads; around that the tiles never reached
     * the keys' true place, and every key came out three times.
     *
     * Each level's tiles are shared out over the merge's threads: one thread took most of the time
     * between a burst's last frame and its merge.
     */
    internal suspend fun alignTiles(ref: List<Plane>, frame: List<Plane>, gx: Int, gy: Int): TileShifts = coroutineScope {
        val base = ref[0]
        val tilesX = max(1, base.width / TILE)
        val tilesY = max(1, base.height / TILE)
        val count = tilesX * tilesY
        val top = min(TILE_LEVELS - 1, min(ref.lastIndex, frame.lastIndex))
        val initX = roundShiftToLevel(gx, top)
        val initY = roundShiftToLevel(gy, top)
        val dx = IntArray(count) { initX }
        val dy = IntArray(count) { initY }
        for (level in top downTo 0) {
            val a = ref[level]
            val b = frame[level]
            val size = max(2, TILE shr level)
            val radius = if (level == top) TILE_SEARCH else 1
            // Each part writes only its own tiles.
            (0 until THREADS).map { part ->
                async(workers) {
                    val found = IntArray(2)
                    for (t in count * part / THREADS until count * (part + 1) / THREADS) {
                        val tx = t % tilesX
                        val ty = t / tilesX
                        val x0 = tx * size
                        val y0 = ty * size
                        val x1 = if (tx == tilesX - 1) a.width else min(a.width, x0 + size)
                        val y1 = if (ty == tilesY - 1) a.height else min(a.height, y0 + size)
                        var best = searchTile(a, b, x0, y0, x1, y1, dx[t], dy[t], radius, found)
                        var bx = found[0]
                        var by = found[1]
                        // Within reach of the global start's window already: nothing new to look at.
                        if (level == top && (abs(dx[t]) > radius || abs(dy[t]) > radius)) {
                            val still = searchTile(a, b, x0, y0, x1, y1, 0, 0, radius, found)
                            if (still < best * (1f - TILE_MARGIN)) { best = still; bx = found[0]; by = found[1] }
                        }
                        dx[t] = bx
                        dy[t] = by
                    }
                }
            }.awaitAll()
            median3(dx, tilesX, tilesY)
            median3(dy, tilesX, tilesY)
            if (level > 0) for (t in 0 until count) { dx[t] *= 2; dy[t] *= 2 }
        }
        TileShifts(tilesX, tilesY, dx, dy, gx, gy)
    }

    /**
     * The best shift for one tile within ±[radius] of ([cx], [cy]), into [found]; it leaves the
     * start only for a clearly lower difference ([TILE_MARGIN]). Returns that shift's difference.
     */
    private fun searchTile(a: Plane, b: Plane, x0: Int, y0: Int, x1: Int, y1: Int, cx: Int, cy: Int, radius: Int, found: IntArray): Float {
        val here = a.tileSad(b, x0, y0, x1, y1, cx, cy)
        var best = here
        var bx = cx
        var by = cy
        for (oy in cy - radius..cy + radius) for (ox in cx - radius..cx + radius) {
            if (ox == cx && oy == cy) continue
            val cost = a.tileSad(b, x0, y0, x1, y1, ox, oy)
            if (cost < best) { best = cost; bx = ox; by = oy }
        }
        if (best < here * (1f - TILE_MARGIN)) {
            found[0] = bx; found[1] = by
            return best
        }
        found[0] = cx; found[1] = cy
        return here
    }

    /** Symmetrically rounds a quad-level shift down [level] pyramid halvings so negative offsets never bias toward -infinity. */
    internal fun roundShiftToLevel(shift: Int, level: Int): Int {
        if (level <= 0) return shift
        return (shift / (1 shl level).toFloat()).roundToInt()
    }

    /** A 3×3 median over a grid, in place (fewer neighbours at the edges). */
    private fun median3(values: IntArray, width: Int, height: Int) {
        val source = values.copyOf()
        val window = IntArray(9)
        for (y in 0 until height) for (x in 0 until width) {
            var m = 0
            for (j in max(0, y - 1)..min(height - 1, y + 1)) for (i in max(0, x - 1)..min(width - 1, x + 1)) window[m++] = source[j * width + i]
            window.sort(0, m)
            values[y * width + x] = window[m / 2]
        }
    }

    /**
     * How much brighter [frame] is than [ref], from pixels both hold in their mid-tones, or null
     * if too few do. The frame is read ([ox], [oy]) pixels on, where it lines up with [ref].
     */
    private fun measuredRatio(ref: Plane, frame: Plane, refDng: Dng, frameDng: Dng, ox: Int = 0, oy: Int = 0): Float? {
        val refMax = (refDng.white - refDng.black.average().toFloat()) * 4f
        val frameMax = (frameDng.white - frameDng.black.average().toFloat()) * 4f
        var sumRef = 0.0
        var sumFrame = 0.0
        var n = 0
        for (y in max(0, -oy) until min(ref.height, frame.height - oy)) {
            for (x in max(0, -ox) until min(ref.width, frame.width - ox)) {
                val a = ref.data[y * ref.width + x]
                val b = frame.data[(y + oy) * frame.width + x + ox]
                if (a > 0.03f * refMax && a < 0.8f * refMax && b > 0.03f * frameMax && b < 0.8f * frameMax) {
                    sumRef += a
                    sumFrame += b
                    n++
                }
            }
        }
        val minSamples = min(500, max(16, ref.width * ref.height / 10))
        if (n < minSamples || sumRef <= 0.0) return null
        return (sumFrame / sumRef).toFloat()
    }

    /**
     * A frame's shift against the reference, in Bayer pixels (even, so the colour pattern stays
     * in phase): a coarse-to-fine search on quarter-size luma pyramids, both scaled to the
     * reference's exposure and clipped to the same level.
     */
    internal fun align(ref: List<Plane>, frame: List<Plane>): Pair<Int, Int> {
        var dx = 0
        var dy = 0
        var best = 0f
        var step = 1
        for (level in ref.indices.reversed()) {
            val pa = ref[level]
            val pb = frame[level]
            // The wide search on the smallest level (±6 there is ±96 quads); then ±1 per level.
            val radius = if (level == ref.lastIndex) 6 else 1
            // Every pixel counts in dim, noisy frames: sampling the finest levels more sparsely
            // than every other quad put dim stacks a quad off (AlignTest.noisyDimFrames).
            step = if (level == 0) 2 else 1
            best = Float.MAX_VALUE
            var bx = dx
            var by = dy
            for (oy in dy - radius..dy + radius) for (ox in dx - radius..dx + radius) {
                val cost = pa.sad(pb, ox, oy, step)
                if (cost < best) { best = cost; bx = ox; by = oy }
            }
            dx = bx; dy = by
            if (level > 0) { dx *= 2; dy *= 2 }
        }
        Log.i(TAG, "aligned by ($dx, $dy) quads: difference ${"%.1f".format(best)}, unshifted ${"%.1f".format(ref[0].sad(frame[0], 0, 0, step))}")
        return dx * 2 to dy * 2
    }

    /** A single-channel float image. */
    internal class Plane(val width: Int, val height: Int, val data: FloatArray) {
        /** A copy divided by [ratio] and clipped at [clip]. */
        fun scaled(ratio: Float, clip: Float): Plane = Plane(width, height, data.copyOf()).scaleInPlace(ratio, clip)

        /** Divides by [ratio] and clips at [clip], in place. */
        fun scaleInPlace(ratio: Float, clip: Float): Plane {
            val inv = 1f / ratio
            for (i in data.indices) data[i] = min(clip, data[i] * inv)
            return this
        }

        fun half(): Plane {
            val w = width / 2
            val h = height / 2
            val out = FloatArray(w * h)
            for (y in 0 until h) {
                val src = 2 * y * width
                val dst = y * w
                for (x in 0 until w) {
                    val i = src + 2 * x
                    out[dst + x] = (data[i] + data[i + 1] + data[i + width] + data[i + width + 1]) * 0.25f
                }
            }
            return Plane(w, h, out)
        }

        /** Mean absolute difference over a tile [x0, x1)×[y0, y1) with [other] shifted by (ox, oy). */
        fun tileSad(other: Plane, x0: Int, y0: Int, x1: Int, y1: Int, ox: Int, oy: Int): Float {
            val ya = max(y0, -oy)
            val yb = min(y1, other.height - oy)
            val xa = max(x0, -ox)
            val xb = min(x1, other.width - ox)
            if (xb <= xa || yb <= ya || (xb - xa) * (yb - ya) * 4 < (x1 - x0) * (y1 - y0)) return Float.MAX_VALUE
            var total = 0f
            for (y in ya until yb) {
                val row = y * width
                val orow = (y + oy) * width + ox
                for (x in xa until xb) total += abs(data[row + x] - other.data[orow + x])
            }
            return total / ((xb - xa) * (yb - ya))
        }

        /** Mean absolute difference with [other] shifted by (ox, oy), over the overlap. */
        fun sad(other: Plane, ox: Int, oy: Int, step: Int): Float {
            val margin = 8
            val x0 = max(margin, margin - ox)
            val y0 = max(margin, margin - oy)
            val x1 = min(width - margin, width - margin - ox)
            val y1 = min(height - margin, height - margin - oy)
            if (x1 <= x0 || y1 <= y0) return Float.MAX_VALUE
            val a = data
            val b = other.data
            var sum = 0.0
            var n = 0
            var y = y0
            while (y < y1) {
                var x = x0
                val row = y * width
                val orow = (y + oy) * width + ox
                var rowSum = 0f
                while (x < x1) {
                    rowSum += abs(a[row + x] - b[orow + x])
                    n++
                    x += step
                }
                sum += rowSum
                y += step
            }
            return (sum / n).toFloat()
        }

        companion object {
            /** [base] and its halvings down to about 128 pixels wide. */
            fun pyramid(base: Plane): List<Plane> {
                val levels = mutableListOf(base)
                while (levels.last().width > 128) levels += levels.last().half()
                return levels
            }

            /** Each 2×2 Bayer quad summed, black removed, at the frame's own exposure. */
            fun quarterLuma(d: Dng): Plane {
                val w = d.width / 2
                val h = d.height / 2
                val black = d.black.sum()
                val px = d.pixels
                val stride = d.width
                val out = FloatArray(w * h)
                for (y in 0 until h) {
                    val top = 2 * y * stride
                    val bottom = top + stride
                    val dst = y * w
                    for (x in 0 until w) {
                        val i = 2 * x
                        val sum = (px[top + i].toInt() and 0xFFFF) + (px[top + i + 1].toInt() and 0xFFFF) +
                            (px[bottom + i].toInt() and 0xFFFF) + (px[bottom + i + 1].toInt() and 0xFFFF)
                        out[dst + x] = max(0f, sum - black)
                    }
                }
                return Plane(w, h, out)
            }
        }
    }

    /** The parts of a DNG the merge needs: its 16-bit samples, and the bytes around them to rewrite. */
    class Dng private constructor(
        /** The file before the pixel strip (header, IFDs, tag data). */
        private val head: ByteArray,
        /** The file after the pixel strip. */
        private val tail: ByteArray,
        val width: Int,
        val height: Int,
        /** Raw samples, row-major; read as unsigned. */
        val pixels: ShortArray,
        /** Per 2×2 CFA position (row-major). */
        val black: FloatArray,
        val white: Float,
        val cfa: ByteArray,
        private val stripOffset: Int,
        private val blackLevelAt: Int,
        private val blackLevelCount: Int,
        private val blackLevelType: Int = 5,
        private val whiteLevelAt: Int,
        private val whiteLevelType: Int,
        val exposureTime: Double,
        val iso: Double,
        /** AsShotNeutral: the camera's white balance as the neutral colour in camera RGB (R, G, B). */
        val neutral: FloatArray = floatArrayOf(1f, 1f, 1f),
    ) {
        private fun sample(x: Int, y: Int): Float = (pixels[y * width + x].toInt() and 0xFFFF).toFloat()

        // Noise variance ≈ slope·signal + floor, in DN, measured from this frame's own pixels: the
        // POCO's NoiseProfile tag predicts about a sixth of the real noise, which made deghosting
        // throw away nearly every merged pixel.
        var noiseSlope = 1f
            private set
        var noiseFloor = 1f
            private set

        /**
         * Fits the noise model from green pixels: each sampled site against the same colour two
         * columns on and two rows down. Pure noise makes both differences carry twice the variance;
         * an edge running one way spoils only one of them, so each site keeps the smaller square.
         * Binned by level; each bin takes a low quantile (the 25th percentile), so detail in both
         * directions (text, a screen's pixel grid) only adds large values it skips over. Then a line,
         * each bin weighted by how sure its estimate is (samples over variance²).
         *
         * Before: one difference, a smoothness test against the row below (which a vertical stroke
         * passes), and a plain fit. On keys and text the few samples at the strokes' levels were all
         * edges, those bins read up to 70× the noise and set the line (σ² ≈ 95·v), and deghosting
         * kept two frames laid 90 px off: SILVR_20261106_204516_851.jpg showed every key three times.
         */
        fun measureNoise() {
            val g = cfa.indexOfFirst { it.toInt() == 1 }.takeIf { it >= 0 } ?: 1
            val range = white - black[g]
            val bins = 12
            val cap = 4096
            val samples = Array(bins) { FloatArray(cap) }
            val seen = IntArray(bins)
            val sumLevel = DoubleArray(bins)
            var random = 0x2545F491
            var y = 64 + (g shr 1)
            while (y < height - 64) {
                var x = 64 + (g and 1)
                while (x < width - 68) {
                    val a = sample(x, y) - black[g]
                    val c = sample(x + 2, y) - black[g]
                    val b = sample(x, y + 2) - black[g]
                    val m = (a + b + c) / 3f
                    if (m > 0.01f * range && m < 0.6f * range) {
                        val bin = ((m / (0.6f * range)) * bins).toInt().coerceIn(0, bins - 1)
                        val u = min((a - c) * (a - c), (a - b) * (a - b))
                        val n = ++seen[bin]
                        sumLevel[bin] += m.toDouble()
                        // A fair sample of each bin (reservoir), whatever the scene's layout.
                        if (n <= cap) {
                            samples[bin][n - 1] = u
                        } else {
                            random = random * 1664525 + 1013904223
                            val j = (random ushr 1) % n
                            if (j < cap) samples[bin][j] = u
                        }
                    }
                    x += 6
                }
                y += 6
            }
            // Weighted least squares over bins with enough samples: variance = slope·level + floor.
            var used = 0
            var sw = 0.0
            var lowest = Double.MAX_VALUE
            var highest = 0.0
            var sx = 0.0
            var sy = 0.0
            var sxx = 0.0
            var sxy = 0.0
            for (b in 0 until bins) {
                if (seen[b] < 150) continue
                val kept = min(seen[b], cap)
                val sorted = samples[b].copyOf(kept).also { it.sort() }
                val lx = sumLevel[b] / seen[b]
                val vy = max(0.25, sorted[kept / 4] / MIN_SQUARE_Q25)
                val wt = kept / (vy * vy)
                lowest = min(lowest, lx)
                highest = max(highest, lx)
                used++
                sw += wt
                sx += wt * lx
                sy += wt * vy
                sxx += wt * lx * lx
                sxy += wt * lx * vy
            }
            if (used >= 3 && highest - lowest > 0.15 * range && sw * sxx - sx * sx > 0) {
                // Noise never falls as the signal rises: a negative fit is held flat before the floor
                // is fitted; a floor below zero means the line goes through the origin instead.
                var slope = max(0.01, (sw * sxy - sx * sy) / (sw * sxx - sx * sx))
                var floor = (sy - slope * sx) / sw
                if (floor < 0.25) {
                    slope = max(0.01, sxy / sxx)
                    floor = 0.25
                }
                noiseSlope = slope.toFloat()
                noiseFloor = floor.toFloat()
            } else if (used > 0) {
                // Too few levels to fit a line through: one variance for all.
                noiseSlope = 0.01f
                noiseFloor = max(0.25, sy / sw - 0.01 * sx / sw).toFloat()
            } else {
                // Not enough smooth area to measure: assume generous noise.
                noiseSlope = 2f
                noiseFloor = 4f
            }
        }

        val noiseSummary: String get() = "σ² ≈ ${"%.2f".format(noiseSlope)}·v + ${"%.1f".format(noiseFloor)}"

        /** Writes this DNG to [file] as it was read. */
        fun writeOriginal(file: File) {
            val strip = ByteBuffer.allocateDirect(pixels.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            strip.asShortBuffer().put(pixels)
            FileOutputStream(file).use { out ->
                out.write(head)
                while (strip.hasRemaining()) out.channel.write(strip)
                out.write(tail)
            }
        }

        /** Writes this DNG to [file] with [samples] (black [MERGED_BLACK], white 65535) in place of its own. */
        fun writeMerged(file: File, samples: ShortArray) {
            val head = head.copyOf()
            val tail = tail.copyOf()
            // BlackLevel → MERGED_BLACK per CFA position, WhiteLevel → 65535.
            for (k in 0 until blackLevelCount) {
                when (blackLevelType) {
                    3, 8 -> putShort(head, tail, blackLevelAt + 2 * k, MERGED_BLACK)
                    4, 9 -> putInt(head, tail, blackLevelAt + 4 * k, MERGED_BLACK)
                    else -> {
                        putInt(head, tail, blackLevelAt + 8 * k, MERGED_BLACK)
                        putInt(head, tail, blackLevelAt + 8 * k + 4, 1)
                    }
                }
            }
            if (whiteLevelType == 3) putShort(head, tail, whiteLevelAt, 65535) else putInt(head, tail, whiteLevelAt, 65535)
            val strip = ByteBuffer.allocateDirect(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            strip.asShortBuffer().put(samples)
            val temp = File(file.parentFile, file.name + ".merging")
            try {
                FileOutputStream(temp).use { out ->
                    out.write(head)
                    while (strip.hasRemaining()) out.channel.write(strip)
                    out.write(tail)
                }
                if (!temp.renameTo(file)) {
                    file.delete()
                    check(temp.renameTo(file)) { "Couldn't replace ${file.name} with merged DNG" }
                }
            } catch (e: Exception) {
                temp.delete()
                throw e
            }
        }

        /** Little-endian writes at a file offset, landing in [head] or [tail] (never the strip). */
        private fun putInt(head: ByteArray, tail: ByteArray, at: Int, value: Int) {
            for (k in 0 until 4) putByte(head, tail, at + k, (value ushr (8 * k)).toByte())
        }

        private fun putShort(head: ByteArray, tail: ByteArray, at: Int, value: Int) {
            for (k in 0 until 2) putByte(head, tail, at + k, (value ushr (8 * k)).toByte())
        }

        private fun putByte(head: ByteArray, tail: ByteArray, at: Int, value: Byte) {
            val stripEnd = stripOffset + pixels.size * 2
            when {
                at < stripOffset -> head[at] = value
                at >= stripEnd -> tail[at - stripEnd] = value
                else -> error("Tag data inside the pixel strip")
            }
        }

        companion object {
            fun read(file: File): Dng? = runCatching { parse(file) }.onFailure { Log.w(TAG, "can't read ${file.name}", it) }.getOrNull()

            private fun parse(file: File): Dng {
                val bytes = file.readBytes()
                val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                require(bytes[0] == 'I'.code.toByte() && bytes[1] == 'I'.code.toByte()) { "Only little-endian DNGs" }
                val ifd = buf.getInt(4)
                val count = buf.getShort(ifd).toInt() and 0xFFFF
                val sizes = mapOf(1 to 1, 2 to 1, 3 to 2, 4 to 4, 5 to 8, 7 to 1, 8 to 2, 9 to 4, 10 to 8, 11 to 4, 12 to 8)

                class Entry(val type: Int, val count: Int, val at: Int)
                val entries = HashMap<Int, Entry>()
                for (i in 0 until count) {
                    val e = ifd + 2 + 12 * i
                    val tag = buf.getShort(e).toInt() and 0xFFFF
                    val type = buf.getShort(e + 2).toInt() and 0xFFFF
                    val n = buf.getInt(e + 4)
                    val size = (sizes[type] ?: 1) * n
                    entries[tag] = Entry(type, n, if (size <= 4) e + 8 else buf.getInt(e + 8))
                }
                fun int(tag: Int, k: Int = 0): Int {
                    val e = entries[tag] ?: error("Missing tag $tag")
                    return when (e.type) {
                        3 -> buf.getShort(e.at + 2 * k).toInt() and 0xFFFF
                        4 -> buf.getInt(e.at + 4 * k)
                        else -> error("Tag $tag has type ${e.type}")
                    }
                }
                fun number(e: Entry, k: Int): Float = when (e.type) {
                    3 -> (buf.getShort(e.at + 2 * k).toInt() and 0xFFFF).toFloat()
                    4 -> (buf.getInt(e.at + 4 * k).toLong() and 0xFFFF_FFFFL).toFloat()
                    5 -> {
                        val num = (buf.getInt(e.at + 8 * k).toLong() and 0xFFFF_FFFFL).toFloat()
                        val den = (buf.getInt(e.at + 8 * k + 4).toLong() and 0xFFFF_FFFFL).toFloat()
                        if (den != 0f) num / den else 0f
                    }
                    8 -> buf.getShort(e.at + 2 * k).toFloat()
                    9 -> buf.getInt(e.at + 4 * k).toFloat()
                    10 -> {
                        val num = buf.getInt(e.at + 8 * k).toFloat()
                        val den = buf.getInt(e.at + 8 * k + 4).toFloat()
                        if (den != 0f) num / den else 0f
                    }
                    11 -> buf.getFloat(e.at + 4 * k)
                    12 -> buf.getDouble(e.at + 8 * k).toFloat()
                    else -> error("Unsupported number type ${e.type}")
                }

                require(int(259) == 1) { "Compressed DNG" }
                require(int(258) == 16) { "Not 16-bit" }
                require((entries[273]?.count ?: 0) == 1) { "More than one strip" }
                val width = int(256)
                val height = int(257)
                val strip = int(273)
                val stripBytes = 2 * width * height
                require(strip.toLong() + stripBytes <= bytes.size) { "Strip past the end of the file" }

                val blackEntry = entries[50714] ?: error("No BlackLevel")
                require(blackEntry.type in intArrayOf(3, 4, 5, 8, 9, 10)) { "BlackLevel type ${blackEntry.type}" }
                val blacks = FloatArray(4) { number(blackEntry, if (blackEntry.count >= 4) it else 0) }
                val whiteEntry = entries[50717] ?: error("No WhiteLevel")
                require(whiteEntry.count == 1 && (whiteEntry.type == 3 || whiteEntry.type == 4)) { "WhiteLevel not inline" }
                val cfaEntry = entries[33422] ?: error("No CFAPattern")
                val cfa = ByteArray(4) { bytes[cfaEntry.at + it] }

                // DngCreator puts ExposureTime and ISOSpeedRatings in IFD0 (TIFF/EP style), where
                // ExifInterface doesn't look; fall back to it for other writers.
                val exif by lazy { ExifInterface(file) }
                val exposure = entries[33434]?.let { number(it, 0).toDouble() }
                    ?: exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)
                val iso = entries[34855]?.let { number(it, 0).toDouble() }
                    ?: exif.getAttributeDouble(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0.0)
                require(exposure > 0 && iso > 0) { "No exposure time or ISO in the DNG" }

                // Decode the strip once, in bulk; keep only the bytes around it.
                val pixels = ShortArray(width * height)
                ByteBuffer.wrap(bytes, strip, stripBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pixels)
                return Dng(
                    head = bytes.copyOfRange(0, strip),
                    tail = bytes.copyOfRange(strip + stripBytes, bytes.size),
                    width = width, height = height, pixels = pixels, black = blacks, white = number(whiteEntry, 0), cfa = cfa,
                    stripOffset = strip, blackLevelAt = blackEntry.at, blackLevelCount = blackEntry.count, blackLevelType = blackEntry.type,
                    whiteLevelAt = whiteEntry.at, whiteLevelType = whiteEntry.type, exposureTime = exposure, iso = iso,
                    neutral = entries[50728]?.takeIf { it.count >= 3 }?.let { e -> FloatArray(3) { number(e, it) } } ?: floatArrayOf(1f, 1f, 1f),
                )
            }
        }
    }
}
