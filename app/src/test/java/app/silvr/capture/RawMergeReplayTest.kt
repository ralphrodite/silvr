package app.silvr.capture

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Deterministic golden-frame RAW merge regression suite and real-burst replay harness.
 *
 * [replay] runs `RawMerge.merge` on a real burst and renders half-resolution linear previews
 * (`reference.png`, `merged.png`) into its `replay/` folder. The burst is, in order:
 * - `SILVR_BURST`, a `last-burst/` folder pulled from the phone;
 * - the sample checked in under `src/test/resources/burst-sample/`, a crop of one such burst
 *   (`tools/dev/make_burst_sample.py`), replayed from a copy in a temporary folder;
 * - without either, an equivalent synthetic 3-frame bracket, so no test is skipped.
 */
class RawMergeReplayTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun replay() = runBlocking {
        val envDir = System.getenv("SILVR_BURST")?.let(::File)?.takeIf { it.isDirectory }
        val dir = envDir
            ?: checkedInSample(temp.newFolder("burst-sample"))
            ?: buildSyntheticBurstDir(temp.newFolder("synthetic-burst"))
        val frames = dir.listFiles { f -> FRAME.matches(f.name) }.orEmpty()
            .sortedBy { FRAME.find(it.name)!!.groupValues[1].toInt() }
        assertTrue("Expected at least 2 frame-N.dng files in $dir", frames.size >= 2)

        val out = File(dir, "replay").apply { mkdirs() }
        val merged = File(out, "merged.dng")
        frames[0].copyTo(merged, overwrite = true)
        val report = RawMerge.merge(merged, frames.drop(1), asked(dir))
        println("replayed $dir: $report")
        assertNotNull("couldn't merge $dir", report)
        assertTrue("left frames out: $report", report!!.text.startsWith("merged ${frames.size} frames"))

        val reference = RawMerge.Dng.read(frames[0])!!
        val gain = exposureGain(reference)
        val refPng = File(out, "reference.png")
        val mergedPng = File(out, "merged.png")
        preview(reference, 0.0, gain, refPng)
        val mergedDng = RawMerge.Dng.read(merged)!!
        preview(mergedDng, report.gainEv.toDouble(), gain, mergedPng)
        assertTrue("reference preview empty", refPng.exists() && refPng.length() > 128L)
        assertTrue("merged preview empty", mergedPng.exists() && mergedPng.length() > 128L)
        println("previews in $out")

        // With a darker frame in the burst (headroom above the reference's white), what the
        // reference clipped comes back from it.
        val refClipped = clippedFraction(reference)
        val mergedClipped = clippedFraction(mergedDng)
        println("clipped: reference ${"%.2f".format(refClipped * 100)}%, merged ${"%.2f".format(mergedClipped * 100)}%")
        if (report.gainEv > 0f && refClipped > 0.001) {
            assertTrue("merge kept $mergedClipped of the reference's $refClipped clipped", mergedClipped < refClipped / 4)
        }
    }

    private fun clippedFraction(d: RawMerge.Dng): Double =
        d.pixels.count { (it.toInt() and 0xFFFF) >= d.white * 0.98f }.toDouble() / d.pixels.size

    @Test
    fun goldenColorCheckerBracketAndStackRegression() = runBlocking {
        // 1. 4-frame dim-light stack (0 EV asked): cuts noise ~2x while preserving chromaticity.
        val neutral = doubleArrayOf(0.5, 1.0, 0.625)
        val dimFrames = (0 until 4).map { idx ->
            val shift = if (idx == 2) 4 else 0
            writeGoldenFrame(
                file = File(temp.root, "dim-$idx.dng"),
                seed = 100 + idx,
                gain = 1.0,
                sigma = 10.0,
                neutral = neutral,
                shiftX = shift,
            )
        }
        val dimRefCopy = File(temp.root, "dim-single.dng").also { dimFrames[0].copyTo(it, overwrite = true) }
        val singleNoise = patchStd(readRawAboveBlack(dimRefCopy), 96, 192, 48, 48)
        val dimReport = RawMerge.merge(dimFrames[0], dimFrames.drop(1), asked = listOf(1f, 1f, 1f))
        assertNotNull(dimReport)
        assertTrue("0 EV stack gained ${dimReport!!.gainEv} EV", dimReport.gainEv < 0.15f)
        val dimMerged = mergedSignal(dimFrames[0], dimReport.gainEv)
        val dimMergedNoise = patchStd(dimMerged, 96, 192, 48, 48)
        assertTrue(
            "dim stack noise ratio ${dimMergedNoise / singleNoise} did not drop cleanly",
            dimMergedNoise < singleNoise * 0.65,
        )

        // 2. 3-frame HDR bracket (0 EV reference, -2 EV highlight saver, +2 EV shadow lifter).
        val hdrRef = writeGoldenFrame(File(temp.root, "hdr-0.dng"), seed = 201, gain = 1.0, sigma = 8.0, neutral = neutral)
        val hdrUnder = writeGoldenFrame(
            file = File(temp.root, "hdr-1.dng"),
            seed = 202,
            gain = 0.25,
            sigma = 5.0,
            neutral = neutral,
            ghost = true,
        )
        val hdrOver = writeGoldenFrame(File(temp.root, "hdr-2.dng"), seed = 203, gain = 4.0, sigma = 10.0, neutral = neutral)

        val hdrReport = RawMerge.merge(hdrRef, listOf(hdrUnder, hdrOver), asked = listOf(0.25f, 4.0f))
        assertNotNull(hdrReport)
        assertEquals(RawMerge.HEADROOM_EV, hdrReport!!.gainEv, 0.1f)
        val merged = mergedSignal(hdrRef, hdrReport.gainEv)

        // Clipped lamp (R=750, G=1500, B=937.5 DN before 0 EV clip) must recover above single-frame ceiling (959 DN).
        val (lampB, lampG, lampR) = patchRgbMeans(merged, x0 = 280, y0 = 190, w = 48, h = 48)
        assertTrue("expected recovered lamp green > 1300 DN, got $lampG", lampG > 1300.0)
        assertEquals("lamp red white-balance ratio", lampG, lampR / neutral[0], lampG * 0.05)
        assertEquals("lamp blue white-balance ratio", lampG, lampB / neutral[2], lampG * 0.05)

        // Clean midtone chromatic tile (x: 192..240, y: 192..240) preserves target channel ratios.
        val (tileB, tileG, tileR) = patchRgbMeans(merged, x0 = 192, y0 = 192, w = 48, h = 48)
        val (expectedB, expectedG, expectedR) = goldenChannelScales(x = 216, y = 216, neutral = neutral)
        assertEquals("terracotta R/G ratio", expectedR / expectedG, tileR / tileG, 0.03)
        assertEquals("terracotta B/G ratio", expectedB / expectedG, tileB / tileG, 0.03)

        // Ghost injected only in -2 EV frame (x: 24..72, y: 24..72) must be rejected.
        val (ghostB, ghostG, ghostR) = patchRgbMeans(merged, x0 = 24, y0 = 24, w = 48, h = 48)
        val baseG = goldenBaseSignal(48, 48) * neutral[1]
        assertTrue(
            "ghost polluted merged green: got $ghostG vs expected $baseG",
            abs(ghostG - baseG) < 25.0 && abs(ghostR / neutral[0] - baseG) < 35.0 && abs(ghostB / neutral[2] - baseG) < 35.0,
        )

        // Deep shadow tile (x: 24..72, y: 192..240) benefits from +2 EV over-bracket SNR boost.
        val refShadowNoise = patchStd(readRawAboveBlack(hdrRef), 24, 192, 48, 48)
        val mergedShadowNoise = patchStd(merged, 24, 192, 48, 48)
        assertTrue(
            "shadow noise $mergedShadowNoise did not improve over single ref $refShadowNoise",
            mergedShadowNoise < refShadowNoise * 0.75,
        )
    }

    @Test
    fun mergesShortBlackLevelAndGrbgCfaWithoutAskedRatios() = runBlocking {
        val neutral = doubleArrayOf(0.5, 1.0, 0.625)
        fun grbgFrame(file: File, seed: Int, gain: Double, sigma: Double): File {
            val rng = Random(seed.toLong())
            val pixels = ShortArray(WIDTH * HEIGHT) { idx ->
                val x = idx % WIDTH
                val y = idx / WIDTH
                val signal = goldenBaseSignal(x, y)
                val (bMul, gMul, rMul) = goldenChannelScales(x, y, neutral)
                // GRBG: (0,0)=G, (1,0)=R, (0,1)=B, (1,1)=G
                val cMul = when (((y and 1) shl 1) or (x and 1)) {
                    0, 3 -> gMul
                    1 -> rMul
                    else -> bMul
                }
                val value = BLACK + signal * cMul * gain + rng.nextGaussian() * sigma
                value.toInt().coerceIn(0, WHITE).toShort()
            }
            val entries = 11
            val ifdSize = 2 + entries * 12 + 4
            val blackAt = 8 + ifdSize
            val exposureAt = blackAt + 8 // 4x SHORT (2 bytes each)
            val neutralAt = exposureAt + 8
            val stripAt = neutralAt + 24
            val buffer = ByteBuffer.allocate(stripAt + pixels.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            buffer.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(8)
            buffer.putShort(entries.toShort())
            fun entry(tag: Int, type: Int, count: Int, value: Int) {
                buffer.putShort(tag.toShort()).putShort(type.toShort()).putInt(count).putInt(value)
            }
            entry(256, 4, 1, WIDTH)
            entry(257, 4, 1, HEIGHT)
            entry(258, 3, 1, 16)
            entry(259, 3, 1, 1)
            entry(273, 4, 1, stripAt)
            entry(33422, 1, 4, 0x01020001) // GRBG: [1, 0, 2, 1]
            entry(33434, 5, 1, exposureAt)
            entry(34855, 3, 1, 800)
            entry(50714, 3, 4, blackAt) // TIFF_TYPE_SHORT BlackLevel
            entry(50717, 4, 1, WHITE)
            entry(50728, 5, 3, neutralAt)
            buffer.putInt(0)
            repeat(4) { buffer.putShort(BLACK.toShort()) }
            buffer.putInt(1).putInt(30)
            neutral.forEach { buffer.putInt((it * 10000).toInt()).putInt(10000) }
            buffer.position(stripAt)
            buffer.asShortBuffer().put(pixels)
            file.writeBytes(buffer.array())
            return file
        }

        val refFile = grbgFrame(File(temp.root, "grbg-ref.dng"), seed = 301, gain = 1.0, sigma = 4.0)
        val underFile = grbgFrame(File(temp.root, "grbg-under.dng"), seed = 302, gain = 0.25, sigma = 2.0)

        val report = RawMerge.merge(refFile, listOf(underFile), asked = null)
        assertNotNull(report)
        assertEquals(RawMerge.HEADROOM_EV, report!!.gainEv, 0.15f)

        val mergedDng = RawMerge.Dng.read(refFile)!!
        for (k in 0 until 4) assertEquals(RawMerge.MERGED_BLACK.toFloat(), mergedDng.black[k], 1e-4f)
        assertEquals(65535f, mergedDng.white, 1e-4f)

        val scale = (mergedDng.white - mergedDng.black[0]) / (WHITE - BLACK).toDouble() * 2.0.pow(-report.gainEv.toDouble())
        var gSum = 0.0
        var gCount = 0
        for (y in 190 until 238) for (x in 280 until 328) {
            if (((x xor y) and 1) == 0) { // GRBG greens sit on even parity (x ^ y) == 0
                gSum += ((mergedDng.pixels[y * WIDTH + x].toInt() and 0xFFFF) - mergedDng.black[0]) / scale
                gCount++
            }
        }
        val lampG = gSum / gCount
        assertTrue("expected recovered GRBG lamp green > 1300 DN, got $lampG", lampG > 1300.0)
    }

    @Test
    fun deepShadowMergePreservesZeroMeanWithoutRectificationBias() = runBlocking {
        val neutral = doubleArrayOf(0.5, 1.0, 0.625)
        val refFile = writeGoldenFrame(File(temp.root, "shadow-ref.dng"), seed = 401, gain = 0.0, sigma = 24.0, neutral = neutral)
        val otherFile = writeGoldenFrame(File(temp.root, "shadow-other.dng"), seed = 402, gain = 0.0, sigma = 24.0, neutral = neutral)

        val report = RawMerge.merge(refFile, listOf(otherFile), asked = listOf(1f))
        assertNotNull(report)
        val mergedDng = RawMerge.Dng.read(refFile)!!
        for (k in 0 until 4) assertEquals(RawMerge.MERGED_BLACK.toFloat(), mergedDng.black[k], 1e-4f)
        assertEquals(65535f, mergedDng.white, 1e-4f)

        val belowBlack = mergedDng.pixels.count { (it.toInt() and 0xFFFF) < RawMerge.MERGED_BLACK }
        assertTrue(
            "expected >= 35% of zero-signal pixels below pedestal ${RawMerge.MERGED_BLACK}, got $belowBlack/${mergedDng.pixels.size}",
            belowBlack * 100 >= mergedDng.pixels.size * 35,
        )
        val sig = mergedSignal(refFile, report!!.gainEv)
        val mean = sig.average()
        assertTrue("zero-signal mean biased to $mean DN", abs(mean) < 1.5)
    }

    /** A copy of the checked-in `burst-sample/` in [dir] (the replay writes beside its frames), or null if there's none. */
    private fun checkedInSample(dir: File): File? {
        val notes = javaClass.classLoader?.getResource("burst-sample/notes.txt") ?: return null
        val sample = File(notes.toURI()).parentFile
        sample?.listFiles { f -> f.isFile }.orEmpty().forEach { it.copyTo(File(dir, it.name)) }
        return dir
    }

    private fun buildSyntheticBurstDir(dir: File): File {
        val neutral = doubleArrayOf(0.5, 1.0, 0.625)
        File(dir, "notes.txt").writeText("synthetic replay asked [1.00, 0.25, 4.00]\n")
        writeGoldenFrame(File(dir, "frame-0.dng"), seed = 11, gain = 1.0, sigma = 8.0, neutral = neutral)
        writeGoldenFrame(File(dir, "frame-1.dng"), seed = 12, gain = 0.25, sigma = 5.0, neutral = neutral, ghost = true)
        writeGoldenFrame(File(dir, "frame-2.dng"), seed = 13, gain = 4.0, sigma = 10.0, neutral = neutral)
        return dir
    }

    private fun goldenBaseSignal(x: Int, y: Int): Double = when {
        x in 272 until 336 && y in 182 until 246 -> 1500.0 // bright neutral lamp (clips in 0 EV G)
        x in 184 until 248 && y in 184 until 248 -> 300.0  // terracotta chromatic tile
        x in 88 until 152 && y in 184 until 248 -> 260.0   // neutral mid-grey tile
        x in 16 until 80 && y in 184 until 248 -> 28.0     // deep shadow tile
        else -> 180.0 + 40.0 * sin(x / 17.0) * cos(y / 13.0)
    }

    private fun goldenChannelScales(x: Int, y: Int, neutral: DoubleArray): Triple<Double, Double, Double> {
        // In terracotta tile, bias R upward and B downward relative to neutral white balance.
        val rMul = if (x in 184 until 248 && y in 184 until 248) 1.45 else 1.0
        val gMul = 1.0
        val bMul = if (x in 184 until 248 && y in 184 until 248) 0.55 else 1.0
        return Triple(neutral[2] * bMul, neutral[1] * gMul, neutral[0] * rMul)
    }

    private fun writeGoldenFrame(
        file: File,
        seed: Int,
        gain: Double,
        sigma: Double,
        neutral: DoubleArray,
        shiftX: Int = 0,
        ghost: Boolean = false,
    ): File {
        val rng = Random(seed.toLong())
        val pixels = ShortArray(WIDTH * HEIGHT) { idx ->
            val x = idx % WIDTH
            val y = idx / WIDTH
            val sx = (x - shiftX).coerceIn(0, WIDTH - 1)
            var signal = goldenBaseSignal(sx, y)
            if (ghost && x in 16 until 84 && y in 16 until 84) signal += 360.0
            val (bMul, gMul, rMul) = goldenChannelScales(sx, y, neutral)
            val cMul = when (((y and 1) shl 1) or (x and 1)) {
                0 -> bMul
                3 -> rMul
                else -> gMul
            }
            val value = BLACK + signal * cMul * gain + rng.nextGaussian() * sigma
            value.toInt().coerceIn(0, WHITE).toShort()
        }
        return writeDng(file, pixels, neutral)
    }

    private fun writeDng(file: File, pixels: ShortArray, neutral: DoubleArray): File {
        val entries = 11
        val ifdSize = 2 + entries * 12 + 4
        val dataAt = 8 + ifdSize
        val blackAt = dataAt
        val exposureAt = blackAt + 32
        val neutralAt = exposureAt + 8
        val stripAt = neutralAt + 24
        val buffer = ByteBuffer.allocate(stripAt + pixels.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(8)
        buffer.putShort(entries.toShort())
        fun entry(tag: Int, type: Int, count: Int, value: Int) {
            buffer.putShort(tag.toShort()).putShort(type.toShort()).putInt(count).putInt(value)
        }
        entry(256, 4, 1, WIDTH)
        entry(257, 4, 1, HEIGHT)
        entry(258, 3, 1, 16)
        entry(259, 3, 1, 1)
        entry(273, 4, 1, stripAt)
        entry(33422, 1, 4, 0x00010102)
        entry(33434, 5, 1, exposureAt)
        entry(34855, 3, 1, 800)
        entry(50714, 5, 4, blackAt)
        entry(50717, 4, 1, WHITE)
        entry(50728, 5, 3, neutralAt)
        buffer.putInt(0)
        repeat(4) { buffer.putInt(BLACK).putInt(1) }
        buffer.putInt(1).putInt(30)
        neutral.forEach { buffer.putInt((it * 10000).toInt()).putInt(10000) }
        buffer.position(stripAt)
        buffer.asShortBuffer().put(pixels)
        file.writeBytes(buffer.array())
        return file
    }

    private fun readRawAboveBlack(file: File): DoubleArray {
        val dng = RawMerge.Dng.read(file)!!
        return DoubleArray(dng.pixels.size) { (dng.pixels[it].toInt() and 0xFFFF) - dng.black[0].toDouble() }
    }

    private fun mergedSignal(file: File, headroomEv: Float): DoubleArray {
        val dng = RawMerge.Dng.read(file)!!
        val scale = (dng.white - dng.black[0]) / (WHITE - BLACK).toDouble() * 2.0.pow(-headroomEv.toDouble())
        return DoubleArray(dng.pixels.size) { ((dng.pixels[it].toInt() and 0xFFFF) - dng.black[0]) / scale }
    }

    private fun patchRgbMeans(signal: DoubleArray, x0: Int, y0: Int, w: Int, h: Int): Triple<Double, Double, Double> {
        var bSum = 0.0
        var bCount = 0
        var gSum = 0.0
        var gCount = 0
        var rSum = 0.0
        var rCount = 0
        for (y in y0 until (y0 + h)) for (x in x0 until (x0 + w)) {
            val v = signal[y * WIDTH + x]
            when (((y and 1) shl 1) or (x and 1)) {
                0 -> { bSum += v; bCount++ }
                3 -> { rSum += v; rCount++ }
                else -> { gSum += v; gCount++ }
            }
        }
        return Triple(bSum / bCount, gSum / gCount, rSum / rCount)
    }

    private fun patchStd(signal: DoubleArray, x0: Int, y0: Int, w: Int, h: Int): Double {
        val greens = ArrayList<Double>()
        for (y in y0 until (y0 + h)) for (x in x0 until (x0 + w)) {
            if (((x xor y) and 1) == 1) greens += signal[y * WIDTH + x]
        }
        val mean = greens.average()
        val varSum = greens.sumOf { (it - mean) * (it - mean) }
        return sqrt(varSum / greens.size)
    }

    /**
     * The other frames' exposures against the reference's as the camera was set: SILVR_ASKED
     * ("0.25,4"), or the merge's report in notes.txt ("asked [1.00, 0.25, 4.00]"); null if neither.
     */
    private fun asked(dir: File): List<Float>? {
        System.getenv("SILVR_ASKED")?.let { env -> return env.split(',').map { it.trim().toFloat() } }
        val notes = File(dir, "notes.txt").takeIf { it.exists() }?.readText() ?: return null
        val list = Regex("""asked \[([^\]]*)]""").find(notes)?.groupValues?.get(1) ?: return null
        return list.split(',').drop(1).map { it.trim().toFloatOrNull() ?: return null }
    }

    /**
     * The gain that puts the reference's brightest greens (99.5th percentile) at 90%: highlights
     * readable, where ghosts of bright detail show (a median-based exposure blew out a lit screen).
     */
    private fun exposureGain(d: RawMerge.Dng): Double {
        val greens = ArrayList<Double>()
        for (y in 0 until d.height step 16) for (x in 1 until d.width step 16) {
            greens += normalized(d, x, y, 0.0)
        }
        greens.sort()
        return 0.9 / greens[greens.size * 995 / 1000].coerceAtLeast(1e-4)
    }

    /** A sample as a fraction of the reference's white (a merged file has [headroomEv] above it). */
    private fun normalized(d: RawMerge.Dng, x: Int, y: Int, headroomEv: Double): Double {
        val k = (y and 1) * 2 + (x and 1)
        val v = (d.pixels[y * d.width + x].toInt() and 0xFFFF) - d.black[k]
        return v / (d.white - d.black[k]) * 2.0.pow(headroomEv)
    }

    /** One pixel per 2×2 quad: camera RGB under the shot's white balance, then the sRGB curve. */
    private fun preview(d: RawMerge.Dng, headroomEv: Double, gain: Double, file: File) {
        val w = d.width / 2
        val h = d.height / 2
        val image = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val rgb = DoubleArray(3)
        val count = IntArray(3)
        for (qy in 0 until h) for (qx in 0 until w) {
            rgb.fill(0.0)
            count.fill(0)
            for (k in 0 until 4) {
                val c = d.cfa[k].toInt().coerceIn(0, 2)
                rgb[c] += normalized(d, 2 * qx + (k and 1), 2 * qy + (k shr 1), headroomEv)
                count[c]++
            }
            var packed = 0
            for (c in 0 until 3) {
                val linear = (rgb[c] / count[c].coerceAtLeast(1) / d.neutral[c] * d.neutral[1] * gain).coerceIn(0.0, 1.0)
                val encoded = if (linear <= 0.0031308) 12.92 * linear else 1.055 * linear.pow(1 / 2.4) - 0.055
                packed = (packed shl 8) or (encoded * 255 + 0.5).toInt()
            }
            image.setRGB(qx, qy, packed)
        }
        ImageIO.write(image, "png", file)
    }

    private companion object {
        val FRAME = Regex("""frame-(\d+)\.dng""")
        const val WIDTH = 384
        const val HEIGHT = 288
        const val BLACK = 64
        const val WHITE = 1023
    }
}
