package app.silvr.capture

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * The merge on synthetic DNGs laid out like Android's DngCreator writes them: little-endian, one
 * uncompressed 16-bit strip, BlackLevel as four rationals, WhiteLevel inline, exposure in IFD0.
 */
class RawMergeTest {
    @get:Rule val temp = TemporaryFolder()

    private val width = 384
    private val height = 288
    private val black = 64
    private val white = 1023

    /** A smooth scene with some texture, in DN above black, at the reference exposure. */
    private fun scene(x: Int, y: Int): Double = 220.0 + 120.0 * (x.toDouble() / width) + 40.0 * kotlin.math.sin(y / 9.0) * kotlin.math.cos(x / 13.0)

    private fun frame(
        name: String, seed: Int, gain: Double = 1.0, sigma: Double = 12.0, neutral: DoubleArray? = null,
        /** The camera moved this many pixels left: the scene shows this much further right. */
        shift: Int = 0,
        edit: (Int, Int, Double) -> Double = { _, _, v -> v },
    ): File {
        val random = Random(seed)
        val pixels = ShortArray(width * height) { i ->
            val x = i % width - shift
            val y = i / width
            val signal = edit(x, y, scene(x, y) * gain)
            // Gaussian noise (Box-Muller).
            val noise = sqrt(-2.0 * kotlin.math.ln(1.0 - random.nextDouble())) * kotlin.math.cos(2 * Math.PI * random.nextDouble()) * sigma
            (black + signal + noise).toInt().coerceIn(0, white).toShort()
        }
        return writeDng(File(temp.root, "$name.dng"), pixels, neutral)
    }

    private fun writeDng(file: File, pixels: ShortArray, neutral: DoubleArray? = null): File {
        // IFD0 at 8: 10 entries (11 with AsShotNeutral); tag data after it; the strip after that.
        val entries = if (neutral != null) 11 else 10
        val ifdSize = 2 + entries * 12 + 4
        val dataAt = 8 + ifdSize
        val blackAt = dataAt // 4 rationals = 32 bytes
        val exposureAt = blackAt + 32 // 1 rational
        val neutralAt = exposureAt + 8 // 3 rationals
        val stripAt = neutralAt + 24
        val buffer = ByteBuffer.allocate(stripAt + pixels.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(8)
        buffer.putShort(entries.toShort())
        fun entry(tag: Int, type: Int, count: Int, value: Int) {
            buffer.putShort(tag.toShort()).putShort(type.toShort()).putInt(count).putInt(value)
        }
        entry(256, 4, 1, width)
        entry(257, 4, 1, height)
        entry(258, 3, 1, 16)
        entry(259, 3, 1, 1)
        entry(273, 4, 1, stripAt)
        entry(33422, 1, 4, 0x00010102) // CFA BGGR: bytes 2,1,1,0
        entry(33434, 5, 1, exposureAt) // ExposureTime
        entry(34855, 3, 1, 800) // ISO
        entry(50714, 5, 4, blackAt) // BlackLevel
        entry(50717, 4, 1, white) // WhiteLevel
        if (neutral != null) entry(50728, 5, 3, neutralAt) // AsShotNeutral
        buffer.putInt(0)
        repeat(4) { buffer.putInt(black).putInt(1) }
        buffer.putInt(1).putInt(30) // 1/30 s: the same in every frame, as the POCO's DNGs claim
        neutral?.forEach { buffer.putInt((it * 10000).toInt()).putInt(10000) }
        buffer.position(stripAt)
        buffer.asShortBuffer().put(pixels)
        file.writeBytes(buffer.array())
        return file
    }

    /** Merged samples back in reference-exposure DN (black MERGED_BLACK, scaled by [headroomEv] stops). */
    private fun mergedSignal(file: File, headroomEv: Float): DoubleArray {
        val dng = RawMerge.Dng.read(file)!!
        assertEquals(RawMerge.MERGED_BLACK.toFloat(), dng.black[0], 0f)
        assertEquals(65535f, dng.white, 0f)
        val scale = (65535.0 - RawMerge.MERGED_BLACK) / ((white - black) * 2.0.pow(headroomEv.toDouble()))
        return DoubleArray(dng.pixels.size) { ((dng.pixels[it].toInt() and 0xFFFF) - RawMerge.MERGED_BLACK) / scale }
    }

    private fun noise(values: DoubleArray): Double {
        // Neighbouring same-colour samples (two columns apart) in the smooth middle of the frame.
        var sum = 0.0
        var n = 0
        for (y in 40 until height - 40 step 2) for (x in 40 until width - 42 step 2) {
            val d = values[y * width + x] - values[y * width + x + 2]
            sum += d * d / 2
            n++
        }
        return sqrt(sum / n)
    }

    @Test
    fun mergingTwoFramesKeepsTheSignalAndCutsTheNoise() = runBlocking {
        val single = frame("single", 1)
        val singleNoise = noise(readRaw(single))
        val ref = frame("ref", 1)
        val other = frame("other", 2)
        val report = RawMerge.merge(ref, listOf(other))
        assertNotNull(report)
        assertTrue("expected ~0 EV headroom on 0 EV stack, got ${report!!.gainEv}", report.gainEv < 0.1f)
        val merged = mergedSignal(ref, report.gainEv)
        // The signal is the scene's, unshifted and at the reference exposure.
        val mid = (height / 2) * width + width / 2
        assertEquals(scene(width / 2, height / 2), (merged[mid - 2] + merged[mid] + merged[mid + 2]) / 3, 12.0)
        // Two independent frames: noise falls by about √2.
        val ratio = noise(merged) / singleNoise
        assertTrue("noise ratio $ratio", ratio in 0.6..0.8)
    }

    @Test
    fun somethingMovingInOneFrameIsNotBlended() = runBlocking {
        val ref = frame("ref", 3)
        // A bright object in the second frame only, where the reference has the plain scene.
        val other = frame("other", 4) { x, y, v -> if (x in 150..230 && y in 100..180) v + 400.0 else v }
        val report = RawMerge.merge(ref, listOf(other))!!
        val merged = mergedSignal(ref, report.gainEv)
        val inside = (140 * width + 190)
        assertEquals(scene(190, 140), merged[inside], 45.0) // the ghost was left out
    }

    @Test
    fun aDarkerBracketIsMeasuredAndScaledBack() = runBlocking {
        // The tags say both frames had the same exposure; the second is really 2 stops darker.
        val ref = frame("ref", 5)
        val dark = frame("dark", 6, gain = 0.25, sigma = 6.0)
        val report = RawMerge.merge(ref, listOf(dark))!!
        assertEquals(RawMerge.HEADROOM_EV, report.gainEv, 0.1f)
        val merged = mergedSignal(ref, report.gainEv)
        val mid = (height / 2) * width + width / 2
        assertEquals(scene(width / 2, height / 2), (merged[mid - 2] + merged[mid] + merged[mid + 2]) / 3, 15.0)
    }

    @Test
    fun highlightsClippedInEveryFrameStayNeutral() = runBlocking {
        // A lamp clipped in every colour in both frames of a dim-light stack: written at the clipped
        // level it turned magenta under white balance. Camera white balance: R 0.5, G 1, B 0.625.
        val neutral = doubleArrayOf(0.5, 1.0, 0.625)
        val lamp = { x: Int, y: Int, v: Double -> if (x in 100..180 && y in 100..160) 5000.0 else v }
        val ref = frame("ref", 7, neutral = neutral, edit = lamp)
        val other = frame("other", 8, neutral = neutral, edit = lamp)
        val report = RawMerge.merge(ref, listOf(other))!!
        val merged = mergedSignal(ref, report.gainEv)
        // CFA BGGR: B at (0, 0), G at (1, 0) and (0, 1), R at (1, 1) of each quad.
        val x = 140
        val y = 130
        val b = merged[y * width + x]
        val g = merged[y * width + x + 1]
        val r = merged[(y + 1) * width + x + 1]
        // White balance divides each by its neutral: all three come out the same, white.
        assertEquals(g, r / 0.5, g * 0.01)
        assertEquals(g, b / 0.625, g * 0.01)
        assertTrue("g $g", g >= (white - black) * 0.99)
    }

    @Test
    fun aGhostIsLeftOutInEveryColour() = runBlocking {
        // Something faint moved into the second frame: 80 DN against noise of 12 per frame. Judged
        // site by site about one site in ten took it in (coloured speckle and fringes); judged per
        // quad, it's left out everywhere.
        val ref = frame("ref", 9)
        val original = readRaw(frame("ref-copy", 9))
        val other = frame("other", 10) { x, y, v -> if (x in 120..260 && y in 80..200) v + 80.0 else v }
        val report = RawMerge.merge(ref, listOf(other))!!
        val merged = mergedSignal(ref, report.gainEv)
        var blended = 0
        var n = 0
        for (y in 90 until 190) for (x in 130 until 250) {
            n++
            if (merged[y * width + x] - original[y * width + x] > 25) blended++
        }
        assertTrue("$blended of $n sites took the ghost in", blended < n / 100)
    }

    @Test
    fun theExposureRatioIsMeasuredWhereTheFramesLineUp() = runBlocking {
        // The same exposure, the camera moved 24 px, and a bright block at the left edge that the
        // second frame shows more of. Compared where they lay, the frames read about 6% apart, and
        // the merge came out darker wherever the second frame went in.
        val block = { x: Int, _: Int, v: Double -> if (x < 40) v + 300.0 else v }
        val ref = frame("ref", 18, edit = block)
        val moved = frame("moved", 19, shift = 24, edit = block)
        val report = RawMerge.merge(ref, listOf(moved))!!
        val merged = mergedSignal(ref, report.gainEv)
        var sum = 0.0
        var expected = 0.0
        for (y in 100 until 200) for (x in 200 until 320) {
            sum += merged[y * width + x]
            expected += scene(x, y)
        }
        val n = 100 * 120
        assertEquals("mean level", expected / n, sum / n, 3.0)
    }

    @Test
    fun aSessionTakesFramesAsTheyArrive() = runBlocking {
        // The burst hands over each frame once it's written, the merge waits for the last.
        val ref = frame("ref", 13)
        val session = RawMerge.Session(ref)
        session.add(frame("second", 14))
        kotlinx.coroutines.delay(50)
        session.add(frame("third", 15))
        val report = session.finish()
        assertNotNull(report)
        assertTrue(report!!.text, report.text.startsWith("merged 3 frames"))
        // Three independent frames: noise falls by about √3.
        val ratio = noise(mergedSignal(ref, report.gainEv)) / noise(readRaw(frame("single", 13)))
        assertTrue("noise ratio $ratio", ratio in 0.5..0.68)
    }

    @Test
    fun clippedStrokesStaySolidWhenAnotherFrameIsAPixelOff() = runBlocking {
        // SILVR_20261106_233039_753.jpg: white text on a screen clips in every frame of a dim stack.
        // Where the reference clipped, any frame that didn't was taken without a ghost test, and a
        // frame a few pixels off saw the dark background beside the stroke there: hollow letters.
        val ref = frame("ref", 22) { x, y, v -> if (x in 100 until 108 && y in 60..220) 5000.0 else v }
        val off = frame("off", 23) { x, y, v -> if (x in 104 until 112 && y in 60..220) 5000.0 else v }
        val report = RawMerge.merge(ref, listOf(off))!!
        val merged = mergedSignal(ref, report.gainEv)
        for (y in 80..200) for (x in 100 until 104) {
            assertTrue("($x, $y): ${merged[y * width + x]}", merged[y * width + x] >= 0.9 * (white - black))
        }
    }

    @Test
    fun theReferenceAsCapturedComesBackFromTheReport() = runBlocking {
        // Kept for replay after the merge has rewritten the file: byte for byte what the camera wrote.
        val ref = frame("ref", 20)
        val captured = ref.readBytes()
        val report = RawMerge.merge(ref, listOf(frame("other", 21)))!!
        assertTrue(!captured.contentEquals(ref.readBytes()))
        val kept = File(temp.root, "kept.dng")
        report.writeReference(kept)
        assertTrue(captured.contentEquals(kept.readBytes()))
    }

    @Test
    fun aCancelledSessionLeavesTheReferenceAlone() = runBlocking {
        val ref = frame("ref", 16)
        val before = ref.readBytes()
        val session = RawMerge.Session(ref)
        session.add(frame("other", 17))
        session.cancel()
        assertTrue(before.contentEquals(ref.readBytes()))
        // Finishing after a cancel merges nothing.
        assertEquals(null, session.finish())
        assertTrue(before.contentEquals(ref.readBytes()))
    }

    @Test
    fun aCancelledSessionAfterFramesFinishStillLeavesTheReferenceAlone() = runBlocking {
        val ref = frame("ref", 18)
        val before = ref.readBytes()
        val session = RawMerge.Session(ref)
        session.add(frame("other", 19))
        // Let the background alignment finish before cancelling; finish() must still drop it.
        kotlinx.coroutines.delay(200)
        session.cancel()
        assertEquals(null, session.finish())
        assertTrue(before.contentEquals(ref.readBytes()))
    }

    @Test
    fun fineDetailDoesNotInflateTheNoiseEstimate() {
        // Noise of 12 DN (variance 144) everywhere; a quarter of the frame carries fine random detail,
        // as text on a screen does, small enough to pass the smoothness test. The estimate stays within
        // 1.5× of the noise (the mean of the squared differences, as before, read several times it).
        val random = Random(42)
        val detail = DoubleArray((width / 3 + 1) * (height / 3 + 1)) { random.nextDouble(-35.0, 35.0) }
        val textured = frame("textured", 11) { x, y, v -> if (x < width / 4) v + detail[(y / 3) * (width / 3 + 1) + x / 3] else v }
        val dng = RawMerge.Dng.read(textured)!!
        dng.measureNoise()
        val atMid = dng.noiseSlope * 280f + dng.noiseFloor
        assertTrue("estimated variance $atMid (σ² ≈ ${dng.noiseSlope}·v + ${dng.noiseFloor})", atMid in 100f..216f)
    }

    @Test
    fun sparseBrightEdgesDoNotInflateTheNoiseEstimate() {
        // SILVR_20261106_204516_851.jpg: keys and text, bright strokes on a dim background. Pairs
        // across a vertical stroke passed the smoothness test (the row below matched), and the few
        // samples at the strokes' levels were all edges: those bins read up to 70× the noise, the
        // line fit followed them (σ² ≈ 95·v), and deghosting kept frames laid 90 px off.
        val strokes = { x: Int, y: Int, v: Double -> if (x % 8 < 3 && (y / 24) % 2 == 0) 560.0 else v * 0.4 - 30.0 }
        val dng = RawMerge.Dng.read(frame("strokes", 12, edit = strokes))!!
        dng.measureNoise()
        for (level in listOf(60f, 300f, 500f)) {
            val estimate = dng.noiseSlope * level + dng.noiseFloor
            assertTrue("variance $estimate at $level (σ² ≈ ${dng.noiseSlope}·v + ${dng.noiseFloor}), true 144", estimate in 100f..230f)
        }
    }

    /** A DNG's samples above black, as DN. */
    /** One stray neighbour in plain noise doesn't reject a quad; a misaligned edge (two or more) does. */
    @Test
    fun ghostScoreLooksAtTheNeighbourhood() {
        val qw = 5
        val qh = 5
        fun grid(vararg high: Pair<Int, Int>) = ByteArray(qw * qh) { 16 }.also { g -> high.forEach { (x, y) -> g[y * qw + x] = 200.toByte() } }
        // Plain noise everywhere (score 1): the centre stays at 1.
        assertEquals(16, RawMerge.neighbourhoodScore(grid(), qw, qh, 2, 2))
        // One stray neighbour: ignored.
        assertEquals(16, RawMerge.neighbourhoodScore(grid(1 to 1), qw, qh, 2, 2))
        // Two neighbours along an edge: the centre takes their score.
        assertEquals(200, RawMerge.neighbourhoodScore(grid(1 to 1, 1 to 2), qw, qh, 2, 2))
        // The quad's own high score always counts.
        assertEquals(200, RawMerge.neighbourhoodScore(grid(2 to 2), qw, qh, 2, 2))
        // At a corner, fewer neighbours.
        assertEquals(200, RawMerge.neighbourhoodScore(grid(1 to 0, 0 to 1), qw, qh, 0, 0))
    }

    @Test
    fun fallbackMergeSessionPreservesAskedExposures() = runBlocking {
        val ref = frame("raw", 24)
        val dark = frame("bracket-m2", 25, gain = 0.25, sigma = 6.0)
        val exposures = mapOf(
            ref.name to RawMerge.Exposure(33_333_333L, 400),
            dark.name to RawMerge.Exposure(8_333_333L, 400),
        )
        val session = Developer.createFallbackMergeSession(ref, listOf(dark), exposures)
        val report = session.finish()!!
        assertTrue("expected asked 0.25 in report: ${report.text}", "0.25" in report.text)
        assertEquals(RawMerge.HEADROOM_EV, report.gainEv, 0.05f)
    }

    @Test
    fun roundShiftToLevelIsSymmetricForPositiveAndNegativeOffsets() {
        assertEquals(0, RawMerge.roundShiftToLevel(0, 3))
        assertEquals(0, RawMerge.roundShiftToLevel(-1, 3))
        assertEquals(0, RawMerge.roundShiftToLevel(1, 3))
        assertEquals(-1, RawMerge.roundShiftToLevel(-6, 3))
        assertEquals(1, RawMerge.roundShiftToLevel(6, 3))
        assertEquals(-2, RawMerge.roundShiftToLevel(-13, 3))
        assertEquals(2, RawMerge.roundShiftToLevel(13, 3))
    }

    private fun readRaw(file: File): DoubleArray {
        val dng = RawMerge.Dng.read(file)!!
        return DoubleArray(dng.pixels.size) { (dng.pixels[it].toInt() and 0xFFFF) - dng.black[0].toDouble() }
    }
}
