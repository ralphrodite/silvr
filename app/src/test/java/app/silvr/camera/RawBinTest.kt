package app.silvr.camera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The RAW recording test bins Bayer frames 2×2 keeping the CFA pattern, and packs 10 bits losslessly. */
class RawBinTest {
    @Test
    fun eachOutputPixelIsTheMeanOfItsFourSameColourPixels() {
        // An 8-wide, 4-tall RGGB mosaic: R at even/even, G at odd/even and even/odd, B at odd/odd.
        // Values encode colour (R 100, Gr 200, Gb 300, B 400) plus a position offset.
        val rows = Array(4) { y -> ShortArray(8) { x -> (base(x, y) + x + 10 * y).toShort() } }
        val out0 = ShortArray(4)
        val out1 = ShortArray(4)
        RawBin.binRows(rows[0], rows[1], rows[2], rows[3], 8, out0, out1)
        // Output (0,0) is R: inputs (0,0) (2,0) (0,2) (2,2) → 100+0, 100+2, 100+20, 100+22 → mean 111.
        assertEquals(111, out0[0].toInt())
        // Output (1,0) is Gr: inputs (1,0) (3,0) (1,2) (3,2) → 201, 203, 221, 223 → 212.
        assertEquals(212, out0[1].toInt())
        // Output (0,1) is Gb: inputs (0,1) (2,1) (0,3) (2,3) → 310, 312, 330, 332 → 321.
        assertEquals(321, out1[0].toInt())
        // Output (1,1) is B: inputs (1,1) (3,1) (1,3) (3,3) → 411, 413, 431, 433 → 422.
        assertEquals(422, out1[1].toInt())
        // The next 4×4 block starts at x = 4: R inputs 104, 106, 124, 126 → 115.
        assertEquals(115, out0[2].toInt())
    }

    @Test
    fun binningRoundsToNearest() {
        val a = shortArrayOf(1, 0, 0, 0)
        val z = ShortArray(4)
        val out0 = ShortArray(2)
        val out1 = ShortArray(2)
        // R: 1 + 0 + 1 + 0 = 2 → (2 + 2) >> 2 = 1, the mean 0.5 rounded up.
        RawBin.binRows(a, z, a, z, 4, out0, out1)
        assertEquals(1, out0[0].toInt())
        assertEquals(0, out1[0].toInt())
    }

    @Test
    fun tenBitPackingIsLosslessAndFiveBytesPerFour() {
        val src = ShortArray(16) { listOf(0, 1, 512, 1023, 64, 1000, 3, 777)[it % 8].toShort() }
        assertEquals(20, RawBin.packedBytes(src.size))
        val packed = ByteArray(2 + RawBin.packedBytes(src.size))
        RawBin.pack10(src, src.size, packed, 2)
        val back = ShortArray(src.size)
        RawBin.unpack10(packed, 2, src.size, back)
        assertArrayEquals(src, back)
    }

    @Test
    fun packingUsesLittleEndianBitOrder() {
        // Sample k occupies bits 10k..10k+9: 1023, 0, 0, 0 sets bits 0-9 only.
        val packed = ByteArray(5)
        RawBin.pack10(shortArrayOf(1023, 0, 0, 0), 4, packed, 0)
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0x03, 0, 0, 0), packed)
        RawBin.pack10(shortArrayOf(0, 0, 0, 1023), 4, packed, 0)
        assertArrayEquals(byteArrayOf(0, 0, 0, 0xC0.toByte(), 0xFF.toByte()), packed)
    }

    @Test
    fun pack10ClampsHotPixelsInsteadOfWrappingToBlack() {
        val packed = ByteArray(5)
        val back = ShortArray(4)
        RawBin.pack10(shortArrayOf(1024, 4095, 0, 1023), 4, packed, 0)
        RawBin.unpack10(packed, 0, 4, back)
        assertArrayEquals(shortArrayOf(1023, 1023, 0, 1023), back)
    }

    @Test
    fun higherBitDepthSensorsScaleCleanlyInto10Bit() {
        assertEquals(0, RawBin.shiftTo10Bit(1023))
        assertEquals(2, RawBin.shiftTo10Bit(4095))
        assertEquals(4, RawBin.shiftTo10Bit(16383))
        assertEquals(6, RawBin.shiftTo10Bit(65535))
        assertEquals(64, RawBin.scaleTo10Bit(256, 2))
        assertEquals(1023, RawBin.scaleTo10Bit(4095, 2))
        assertEquals(1000, RawBin.scaleTo10Bit(4000, 2))

        // 12-bit sensor (shift = 2): 4 pixels of 256 (black) average to 64; 4 pixels of 4095 clamp to 1023.
        val r0 = shortArrayOf(256, 4095, 256, 4095, 2000, 1000, 2000, 1000)
        val r1 = shortArrayOf(400, 800, 400, 800, 4095, 0, 4095, 0)
        val out0 = ShortArray(4)
        val out1 = ShortArray(4)
        RawBin.binRows(r0, r1, r0, r1, 8, out0, out1, shift = 2)
        assertArrayEquals(shortArrayOf(64, 1023, 500, 250), out0)
        assertArrayEquals(shortArrayOf(100, 200, 1023, 0), out1)
    }

    @Test
    fun binnedDimensionsAlignTo10BitGroupsAndCfaPhase() {
        assertEquals(2048, RawBin.binnedWidth(4096))
        assertEquals(1536, RawBin.binnedHeight(3072))
        // Non-multiple-of-8 width / non-multiple-of-4 height trims at most 6 cols / 2 rows.
        assertEquals(2044, RawBin.binnedWidth(4092))
        assertEquals(1534, RawBin.binnedHeight(3070))
        assertEquals(0, RawBin.binnedWidth(4092) % 4)
        assertEquals(0, RawBin.binnedHeight(3070) % 2)
    }

    @Test
    fun theClipHeaderRoundTrips() {
        val colour = RawClip.Colour(
            colorMatrix1 = IntArray(18) { if (it % 2 == 0) it * 37 - 200 else 1024 },
            colorMatrix2 = IntArray(18) { if (it % 2 == 0) 500 - it * 11 else 1024 },
            forwardMatrix1 = IntArray(18) { if (it % 2 == 0) it else 10000 },
            forwardMatrix2 = IntArray(18),
            calibration1 = IntArray(18) { if (it % 2 == 0) (if (it % 8 == 0) 1 else 0) else 1 },
            calibration2 = IntArray(18),
            illuminant1 = 21, illuminant2 = 17, orientation = 6, make = "Xiaomi", model = "2412DPC0AG",
        )
        val h = RawClip.Header(2048, 1536, cfa = 3, black = intArrayOf(64, 64, 64, 64), white = 1023, bin = 2, fps = 30, isoCeiling = 6400, colour = colour)
        val bytes = RawClip.header(h)
        assertEquals(RawClip.HEADER_BYTES, bytes.size)
        assertEquals("SLVRAW03", String(bytes, 0, 8, Charsets.US_ASCII))
        assertEquals(h, RawClip.readHeader(bytes))
        // Make and model are cut to 31 ASCII characters.
        val long = RawClip.Header(8, 4, 0, IntArray(4), 1023, 2, 24, 0, RawClip.Colour.NONE.let {
            RawClip.Colour(it.colorMatrix1, it.colorMatrix2, it.forwardMatrix1, it.forwardMatrix2, it.calibration1, it.calibration2, 0, 0, 1, "M".repeat(40), "é")
        })
        val read = RawClip.readHeader(RawClip.header(long)).colour
        assertEquals("M".repeat(31), read.make)
        assertEquals("?", read.model)
        assertEquals(RawClip.FRAME_HEADER_BYTES, RawClip.frameHeader(123L, 7, 3_932_160, 3_576).size)
    }

    @Test
    fun frameMetadataRoundTrips() {
        // A 17 × 13 lens-shading map of four gains a point, as a camera reports it.
        val lsm = FloatArray(17 * 13 * 4) { 1f + it / 1000f }
        val m = RawClip.FrameMeta(
            exposureNs = 33_000_000L, frameDurationNs = 33_333_333L, iso = 3200, boost = 100,
            neutral = floatArrayOf(0.45f, 1f, 0.71f), lsmWidth = 17, lsmHeight = 13, lsm = lsm,
        )
        val bytes = RawClip.meta(m)
        assertEquals(44 + 4 * lsm.size, bytes.size)
        assertEquals(m, RawClip.readMeta(bytes))
        // Without a lens-shading map it's the 44-byte core.
        val bare = RawClip.FrameMeta(1L, 2L, 100, 0, FloatArray(3), 0, 0, FloatArray(0))
        assertEquals(RawClip.META_CORE_BYTES, RawClip.meta(bare).size)
        assertEquals(bare, RawClip.readMeta(RawClip.meta(bare)))
    }

    @Test
    fun rawModesParse() {
        assertEquals(30, VideoTest.parseRaw("raw30"))
        assertEquals(24, VideoTest.parseRaw(" RAW24 "))
        assertNull(VideoTest.parseRaw("raw60"))
        assertNull(VideoTest.parseRaw("1080p30"))
    }

    private fun base(x: Int, y: Int): Int = when {
        y % 2 == 0 && x % 2 == 0 -> 100
        y % 2 == 0 -> 200
        x % 2 == 0 -> 300
        else -> 400
    }
}
