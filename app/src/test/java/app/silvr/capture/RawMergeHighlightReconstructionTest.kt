package app.silvr.capture

import app.silvr.camera.CameraController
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
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

class RawMergeHighlightReconstructionTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val width = 384
    private val height = 288
    private val black = 64
    private val white = 1023

    @Test
    fun partialChannelHighlightClipRecoversColorRatioFromNeighbors() = runBlocking {
        // Warm highlight with 2:1 R:G ratio: core (r <= 4 px) clips Red in 0 EV while G & B stay unclipped,
        // and the -2 EV frame is locally ghosted over the core while supplying burst headroom (gainEv = 2).
        // Pass 2 must reject the ghosted -2 EV core and reconstruct Red (~1500) from the unclipped halo.
        val neutral = doubleArrayOf(0.55, 1.0, 0.72)
        fun warmGlow(exposure: Double, ghostCore: Boolean): File {
            val f = temp.newFile("warm-$exposure-${System.nanoTime()}.dng")
            return writeBayerDng(f, neutral = neutral) { x, y, c ->
                val dx = (x - 192).toDouble()
                val dy = (y - 144).toDouble()
                val r2 = dx * dx + dy * dy
                val falloff = exp(-r2 / 32.0)
                val peak = when (c) {
                    0 -> 1500.0
                    1 -> 750.0
                    else -> 225.0
                }
                when {
                    ghostCore && r2 <= 20.0 -> 30.0
                    r2 <= 256.0 -> (40.0 + peak * falloff) * exposure
                    else -> (160.0 + 30.0 * sin(x / 17.0) * cos(y / 13.0)) * exposure
                }
            }
        }

        val ref = warmGlow(1.0, ghostCore = false)
        val m2 = warmGlow(0.25, ghostCore = true)
        val report = Developer.createFallbackMergeSession(
            reference = ref,
            brackets = listOf(m2),
            exposures = mapOf(
                ref.name to RawMerge.Exposure(16_000_000L, 100),
                m2.name to RawMerge.Exposure(4_000_000L, 100),
            ),
        ).finish()
        assertNotNull(report)

        val img = readRawSignal(ref)
        val coreR = img[144 * width + 192]
        val coreG = (img[144 * width + 193] + img[145 * width + 192]) * 0.5
        assertTrue("Reconstructed Red ($coreR) should preserve ~2:1 R:G ratio vs Green ($coreG)", coreR / coreG in 1.65..2.35)
    }

    @Test
    fun isolatedSingleChannelClipWithDarkSurroundDoesNotTurnMagenta() = runBlocking {
        // Sharp neutral lamp where only Green clips while R & B remain near saturation against a dark surround.
        // Spatial search finds no compatible bright surround, so neutral highlight protection prevents magenta cast.
        val neutral = doubleArrayOf(0.55, 1.0, 0.72)
        fun isolatedDot(file: File): File = writeBayerDng(file, neutral = neutral) { x, y, c ->
            if (x in 188..195 && y in 140..147) {
                when (c) {
                    0 -> 520.0
                    1 -> 1150.0 // G clipped (> 959)
                    else -> 680.0
                }
            } else {
                90.0
            }
        }

        val ref = isolatedDot(temp.newFile("dot-0.dng"))
        val f2 = isolatedDot(temp.newFile("dot-1.dng"))
        val report = Developer.createFallbackMergeSession(
            reference = ref,
            brackets = listOf(f2),
            exposures = mapOf(
                ref.name to RawMerge.Exposure(8_000_000L, 100),
                f2.name to RawMerge.Exposure(8_000_000L, 100),
            ),
        ).finish()
        assertNotNull(report)

        val img = readRawSignal(ref)
        val r = img[144 * width + 192]
        val g = img[144 * width + 193]
        val b = img[145 * width + 193]
        assertTrue("Green ($g) must remain >= neutral share relative to Red ($r) and Blue ($b)", g / 1.0 >= (r / 0.55) * 0.98 && g / 1.0 >= (b / 0.72) * 0.98)
    }

    @Test
    fun nightStackMixesThreeZeroEvAndOneMinusTwoEvHighlightFrame() = runBlocking {
        val plan = CameraController.hdrBurstPlan(t0 = 40_000_000L, iso0 = 1600, forceNightStack = false)
        assertEquals(listOf(0, 0, 0, -2), plan.map { it.first })

        val neutral = doubleArrayOf(1.0, 1.0, 1.0)
        fun makeNightFrame(idx: Int, ev: Int): Pair<File, Pair<Long, Int>> {
            val gain = if (ev == -2) 0.25 else 1.0
            val ns = if (ev == -2) 10_000_000L else 40_000_000L
            val file = temp.newFile("night-$idx.dng")
            writeBayerDng(file, neutral = neutral) { x, y, _ ->
                val base = if (x in 176 until 208 && y in 128 until 160) 2400.0 else 120.0
                val dither = ((x * 7 + y * 13 + idx * 5) % 5 - 2).toDouble()
                base * gain + dither
            }
            return file to (ns to 1600)
        }

        val frames = plan.mapIndexed { idx, (ev, _) -> makeNightFrame(idx, ev) }
        val exposures = frames.associate { it.first.name to RawMerge.Exposure(it.second.first, it.second.second) }
        val ref = frames.first().first
        val report = Developer.createFallbackMergeSession(
            reference = ref,
            brackets = frames.drop(1).map { it.first },
            exposures = exposures,
        ).finish()

        assertNotNull(report)
        assertTrue("Expected -2 EV highlight headroom gain (> 1.5 EV), got ${report!!.gainEv}", report.gainEv > 1.5f)

        val img = readRawSignal(ref)
        val shadow = img[40 * width + 40]
        val highlight = img[144 * width + 192]
        assertTrue("Shadow ($shadow) should be positive", shadow > 0.0)
        val ratio = highlight / shadow
        assertTrue("Recovered highlight/shadow ratio ($ratio) should reflect unclipped 2400:120 (~20x), not clipped (~8x)", ratio in 16.0..24.0)
    }

    @Test
    fun ghostedDarkBracketInBrightSkyDoesNotSpikeClippedChannels() = runBlocking {
        // Reproduces the bright-sky yellow-band + 9x9-quad cutout bug: a 3-frame [0, 0, -2] EV
        // burst has 4x headroom while the -2 EV bracket is ghost-rejected over a wide bright sky
        // gradient crossing 0 EV Green/Red clip. Clipped sky quads past RADIUS = 4 quads must stay
        // neutral at local participating levels instead of spiking 4x to global brightest.
        val neutral = doubleArrayOf(0.65, 1.0, 0.50)
        val range = (white - black).toDouble()
        fun skyFrame(name: String, gain: Double, ghostSky: Boolean, seed: Int): File {
            val rng = java.util.Random(seed.toLong())
            return writeBayerDng(temp.newFile("$name.dng"), neutral = neutral) { x, y, c ->
                val sig = if (y < 144) {
                    val l = 0.65 + 1.85 * (x.toDouble() / (width - 1))
                    val mul = if (ghostSky) 0.10 else 1.0
                    l * neutral[c] * range * gain * mul
                } else {
                    val fg = 0.18 + 0.10 * sin(x / 11.0) * cos(y / 9.0) + 0.08 * (x.toDouble() / width)
                    fg * neutral[c] * range * gain
                }
                sig + rng.nextGaussian() * 4.0
            }
        }

        val ref = skyFrame("sky-ref", 1.0, ghostSky = false, seed = 101)
        val zero = skyFrame("sky-zero", 1.0, ghostSky = false, seed = 102)
        val m2 = skyFrame("sky-m2", 0.25, ghostSky = true, seed = 103)
        val report = Developer.createFallbackMergeSession(
            reference = ref,
            brackets = listOf(zero, m2),
            exposures = mapOf(
                ref.name to RawMerge.Exposure(1_000_000L, 100),
                zero.name to RawMerge.Exposure(1_000_000L, 100),
                m2.name to RawMerge.Exposure(250_000L, 100),
            ),
        ).finish()
        assertNotNull(report)
        assertTrue("Expected -2 EV headroom, got ${report!!.gainEv}", report.gainEv >= 1.9f)

        val dng = RawMerge.Dng.read(ref)!!
        val scale = (65535.0 - RawMerge.MERGED_BLACK) / (range * Math.pow(2.0, report.gainEv.toDouble()))
        val sig = DoubleArray(dng.pixels.size) { ((dng.pixels[it].toInt() and 0xFFFF) - RawMerge.MERGED_BLACK) / scale }

        for (y in 16 until 112 step 2) {
            var prevGWb = Double.NaN
            for (x in 16 until width - 16 step 2) {
                val rWb = sig[y * width + x] / neutral[0]
                val gWb = (sig[y * width + x + 1] + sig[(y + 1) * width + x]) * 0.5 / neutral[1]
                val bWb = sig[(y + 1) * width + x + 1] / neutral[2]
                val hi = maxOf(rWb, gWb, bWb)
                val lo = minOf(rWb, gWb, bWb)
                assertTrue("Chroma spike at ($x,$y): WB=[$rWb, $gWb, $bWb]", hi / maxOf(lo, 1.0) <= 1.15)
                assertTrue("Ghosted sky jumped toward global brightest at ($x,$y): $gWb", gWb <= 2.25 * range)
                if (!prevGWb.isNaN()) {
                    assertTrue("Sharp highlight jump at ($x,$y): $prevGWb -> $gWb", kotlin.math.abs(gWb - prevGWb) <= 0.20 * range)
                }
                prevGWb = gWb
            }
        }
    }

    @Test
    fun tightAlignedQuadRatioAcceptsHardwareExposureDeviationBeyondTenPercent() = runBlocking {
        val neutral = doubleArrayOf(0.65, 1.0, 0.50)
        val range = (white - black).toDouble()
        fun sceneFrame(name: String, gain: Double, seed: Int): File {
            val rng = java.util.Random(seed.toLong())
            return writeBayerDng(temp.newFile("$name.dng"), neutral = neutral) { x, y, c ->
                val sig = if (y < 120) {
                    2.2 * neutral[c] * range * gain
                } else {
                    val fg = 0.22 + 0.12 * sin(x / 11.0) * cos(y / 9.0) + 0.08 * (x.toDouble() / width)
                    fg * neutral[c] * range * gain
                }
                sig + rng.nextGaussian() * 3.0
            }
        }

        val ref = sceneFrame("qratio-ref", 1.0, seed = 201)
        val m2 = sceneFrame("qratio-m2", 0.22, seed = 202)
        val report = Developer.createFallbackMergeSession(
            reference = ref,
            brackets = listOf(m2),
            exposures = mapOf(
                ref.name to RawMerge.Exposure(1_000_000L, 100),
                m2.name to RawMerge.Exposure(250_000L, 100),
            ),
        ).finish()
        assertNotNull(report)
        assertTrue("Expected report to adopt measured ~0.22 ratio: ${report!!.text}", "ratios [1.00, 0.22]" in report.text)

        val dng = RawMerge.Dng.read(ref)!!
        val scale = (65535.0 - RawMerge.MERGED_BLACK) / (range * Math.pow(2.0, report.gainEv.toDouble()))
        val sig = DoubleArray(dng.pixels.size) { ((dng.pixels[it].toInt() and 0xFFFF) - RawMerge.MERGED_BLACK) / scale }
        val y = 60
        val x = 192
        val rWb = sig[y * width + x] / neutral[0]
        val gWb = (sig[y * width + x + 1] + sig[(y + 1) * width + x]) * 0.5 / neutral[1]
        val bWb = sig[(y + 1) * width + x + 1] / neutral[2]
        assertTrue("Recovered sky G ($gWb) should match ~2.2x range (${2.2 * range})", kotlin.math.abs(gWb / (2.2 * range) - 1.0) < 0.08)
        assertTrue("Recovered sky should remain neutral: WB=[$rWb, $gWb, $bWb]", kotlin.math.abs(rWb / gWb - 1.0) < 0.08 && kotlin.math.abs(bWb / gWb - 1.0) < 0.08)
    }

    @Test
    fun selectRatioRejectsWideSpreadOrExtremeMeasuredDeviations() {
        assertEquals(0.26f, RawMerge.selectRatio(0.25f, RawMerge.QuadRatio(0.26f, 0.50f), 0.25f), 1e-6f)
        assertEquals(0.22f, RawMerge.selectRatio(0.25f, RawMerge.QuadRatio(0.22f, 0.08f), 0.25f), 1e-6f)
        assertEquals(0.35f, RawMerge.selectRatio(0.25f, RawMerge.QuadRatio(0.35f, 0.12f), 0.25f), 1e-6f)
        assertEquals(0.25f, RawMerge.selectRatio(0.25f, RawMerge.QuadRatio(0.35f, 0.60f), 0.25f), 1e-6f)
        assertEquals(0.25f, RawMerge.selectRatio(0.25f, RawMerge.QuadRatio(0.60f, 0.05f), 0.25f), 1e-6f)
    }

    private fun writeBayerDng(
        file: File,
        neutral: DoubleArray = doubleArrayOf(1.0, 1.0, 1.0),
        signalAt: (x: Int, y: Int, c: Int) -> Double,
    ): File {
        val pixels = ShortArray(width * height) { idx ->
            val x = idx % width
            val y = idx / width
            val c = when {
                (y and 1) == 0 && (x and 1) == 0 -> 0
                (y and 1) == 1 && (x and 1) == 1 -> 2
                else -> 1
            }
            (black + signalAt(x, y, c)).toInt().coerceIn(0, white).toShort()
        }
        val entries = 12
        val ifdSize = 2 + entries * 12 + 4
        val blackAt = 8 + ifdSize
        val exposureAt = blackAt + 32
        val neutralAt = exposureAt + 8
        val stripAt = neutralAt + 24
        val buf = ByteBuffer.allocate(stripAt + pixels.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        buf.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(8)
        buf.putShort(entries.toShort())
        fun entry(tag: Int, type: Int, count: Int, value: Int) {
            buf.putShort(tag.toShort()).putShort(type.toShort()).putInt(count).putInt(value)
        }
        entry(0x0100, 4, 1, width)
        entry(0x0101, 4, 1, height)
        entry(0x0102, 3, 1, 16)
        entry(0x0103, 3, 1, 1)
        entry(0x0111, 4, 1, stripAt)
        entry(0x0112, 3, 1, 1)
        entry(0x828E, 1, 4, 0x02010100) // RGGB
        entry(0x829A, 5, 1, exposureAt)
        entry(0x8827, 3, 1, 200)
        entry(0xC61A, 5, 4, blackAt)
        entry(0xC61D, 4, 1, white)
        entry(0xC628, 5, 3, neutralAt)
        buf.putInt(0)
        repeat(4) { buf.putInt(black).putInt(1) }
        buf.putInt(1).putInt(125)
        for (n in neutral) {
            buf.putInt((n * 10000.0).toInt()).putInt(10000)
        }
        buf.position(stripAt)
        buf.asShortBuffer().put(pixels)
        file.writeBytes(buf.array())
        return file
    }

    private fun readRawSignal(file: File): DoubleArray {
        val bytes = file.readBytes()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val ifd = buf.getInt(4)
        val n = buf.getShort(ifd).toInt() and 0xFFFF
        var stripOffset = 0
        var blackOffset = -1
        var blackType = 5
        var blackCount = 0
        var blackInline = 0
        for (i in 0 until n) {
            val e = ifd + 2 + i * 12
            val tag = buf.getShort(e).toInt() and 0xFFFF
            val type = buf.getShort(e + 2).toInt() and 0xFFFF
            val count = buf.getInt(e + 4)
            val valOrOff = buf.getInt(e + 8)
            when (tag) {
                0x0111 -> stripOffset = valOrOff
                0xC61A -> {
                    blackType = type
                    blackCount = count
                    blackOffset = valOrOff
                    blackInline = valOrOff
                }
            }
        }
        val blackLevel = when {
            blackCount <= 0 -> 0.0
            blackType == 5 -> buf.getInt(blackOffset).toDouble() / buf.getInt(blackOffset + 4).toDouble().coerceAtLeast(1.0)
            blackType == 3 && blackCount == 1 -> (blackInline and 0xFFFF).toDouble()
            blackType == 3 && blackCount == 2 -> (blackInline and 0xFFFF).toDouble()
            blackType == 3 && blackCount >= 4 -> (buf.getShort(blackOffset).toInt() and 0xFFFF).toDouble()
            blackType == 4 && blackCount == 1 -> blackInline.toDouble()
            blackType == 4 && blackCount >= 2 -> buf.getInt(blackOffset).toDouble()
            else -> 0.0
        }
        buf.position(stripOffset)
        val shorts = ShortArray(width * height)
        buf.asShortBuffer().get(shorts)
        return DoubleArray(shorts.size) { ((shorts[it].toInt() and 0xFFFF) - blackLevel).coerceAtLeast(0.0) }
    }
}
