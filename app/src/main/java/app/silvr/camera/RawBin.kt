package app.silvr.camera

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The RAW recording test's per-frame work (docs/plan-video-test.md, test 3): a 2×2 Bayer bin and
 * 10-bit packing. Pure functions on arrays, so they're unit tested off the phone.
 */
internal object RawBin {
    /** Binned output width for a RAW frame of [rawWidth] pixels: trims at most 6 edge columns so output is a multiple of 4 (10-bit groups) while preserving 2×2 CFA phase. */
    fun binnedWidth(rawWidth: Int): Int = (rawWidth and 7.inv()) / 2

    /** Binned output height for a RAW frame of [rawHeight] pixels: trims at most 2 edge rows so output is even (2×2 CFA). */
    fun binnedHeight(rawHeight: Int): Int = (rawHeight and 3.inv()) / 2

    /** Right-shift needed to bring a sensor's [whiteLevel] into 10-bit range (0..1023): 0 for 10-bit, 2 for 12-bit, 4 for 14-bit, 6 for 16-bit. */
    fun shiftTo10Bit(whiteLevel: Int): Int {
        var w = whiteLevel.coerceAtLeast(1)
        var shift = 0
        while (w > 1023) {
            w = w ushr 1
            shift++
        }
        return shift
    }

    /** Scales a sensor level (black or white) by [shift] with the same rounding as [binRows], clamped to 0..1023. */
    fun scaleTo10Bit(value: Int, shift: Int): Int =
        if (shift <= 0) value.coerceIn(0, 1023)
        else ((value + (1 shl (shift - 1))) ushr shift).coerceIn(0, 1023)

    /**
     * Bins input Bayer rows 4i..4i+3 ([r0]..[r3], [width] long, a multiple of 4) into output rows
     * 2i and 2i+1 ([out0], [out1], width / 2 long). Each output pixel is the rounded mean of the
     * four same-colour pixels of its 4×4 block, optionally shifted right by [shift] bits for >10-bit
     * sensors (rounding after the 4-pixel sum), so the output keeps the input's CFA pattern.
     */
    fun binRows(
        r0: ShortArray,
        r1: ShortArray,
        r2: ShortArray,
        r3: ShortArray,
        width: Int,
        out0: ShortArray,
        out1: ShortArray,
        shift: Int = 0,
    ) {
        binPair(r0, r2, width, out0, shift)
        binPair(r1, r3, width, out1, shift)
    }

    /** One output row from the two same-phase input rows [a] and [b] two rows apart. */
    private fun binPair(a: ShortArray, b: ShortArray, width: Int, out: ShortArray, shift: Int) {
        var c = 0
        var o = 0
        if (shift <= 0) {
            while (c < width) {
                out[o] = ((u(a[c]) + u(a[c + 2]) + u(b[c]) + u(b[c + 2]) + 2) shr 2).toShort()
                out[o + 1] = ((u(a[c + 1]) + u(a[c + 3]) + u(b[c + 1]) + u(b[c + 3]) + 2) shr 2).toShort()
                c += 4
                o += 2
            }
        } else {
            val totalShift = 2 + shift
            val half = 1 shl (totalShift - 1)
            while (c < width) {
                val v0 = ((u(a[c]) + u(a[c + 2]) + u(b[c]) + u(b[c + 2]) + half) ushr totalShift).coerceAtMost(1023)
                val v1 = ((u(a[c + 1]) + u(a[c + 3]) + u(b[c + 1]) + u(b[c + 3]) + half) ushr totalShift).coerceAtMost(1023)
                out[o] = v0.toShort()
                out[o + 1] = v1.toShort()
                c += 4
                o += 2
            }
        }
    }

    private fun u(s: Short): Int = s.toInt() and 0xFFFF

    /** Bytes [count] 10-bit samples take packed ([count] a multiple of 4). */
    fun packedBytes(count: Int): Int = count / 4 * 5

    /**
     * Packs [count] samples (a multiple of 4, each clamped to 0–1023) from [src] into [dst] at [offset],
     * four to five bytes, little-endian bit order: sample k occupies bits 10k..10k+9.
     */
    fun pack10(src: ShortArray, count: Int, dst: ByteArray, offset: Int) {
        var s = 0
        var d = offset
        while (s < count) {
            val p0 = (src[s].toInt() and 0xFFFF).coerceAtMost(0x3FF)
            val p1 = (src[s + 1].toInt() and 0xFFFF).coerceAtMost(0x3FF)
            val p2 = (src[s + 2].toInt() and 0xFFFF).coerceAtMost(0x3FF)
            val p3 = (src[s + 3].toInt() and 0xFFFF).coerceAtMost(0x3FF)
            dst[d] = p0.toByte()
            dst[d + 1] = ((p0 ushr 8) or (p1 shl 2)).toByte()
            dst[d + 2] = ((p1 ushr 6) or (p2 shl 4)).toByte()
            dst[d + 3] = ((p2 ushr 4) or (p3 shl 6)).toByte()
            dst[d + 4] = (p3 ushr 2).toByte()
            s += 4
            d += 5
        }
    }

    /** [pack10] undone: [count] samples from [src] at [offset] into [dst]. */
    fun unpack10(src: ByteArray, offset: Int, count: Int, dst: ShortArray) {
        var s = offset
        var d = 0
        while (d < count) {
            val b0 = src[s].toInt() and 0xFF
            val b1 = src[s + 1].toInt() and 0xFF
            val b2 = src[s + 2].toInt() and 0xFF
            val b3 = src[s + 3].toInt() and 0xFF
            val b4 = src[s + 4].toInt() and 0xFF
            dst[d] = (b0 or ((b1 and 0x03) shl 8)).toShort()
            dst[d + 1] = ((b1 ushr 2) or ((b2 and 0x0F) shl 6)).toShort()
            dst[d + 2] = ((b2 ushr 4) or ((b3 and 0x3F) shl 4)).toShort()
            dst[d + 3] = ((b3 ushr 6) or (b4 shl 2)).toShort()
            s += 5
            d += 4
        }
    }
}

/**
 * The RAW recording test's file format (`.slvraw`, test-only, little-endian), version 3. A 568-byte
 * header: magic `SLVRAW03`, then u32 width, height (the binned frame), bits (10), packing (1:
 * [RawBin.pack10]), CFA (Camera2's SENSOR_INFO_COLOR_FILTER_ARRANGEMENT), four black levels (the
 * 2×2 CFA block in raster order), white level, bin factor, fps, and the camera's advertised top
 * ISO (SENSOR_INFO_SENSITIVITY_RANGE; gain past it isn't in the RAW). Then the camera's colour data
 * ([Colour]): six 3×3 matrices as i32 numerator/denominator pairs (colour matrix 1 and 2, forward
 * matrix 1 and 2, calibration 1 and 2), u32 illuminant 1 and 2, the TIFF orientation, and make and
 * model as 32-byte zero-padded ASCII. Then per frame: u64 sensor timestamp (ns), u32 frame index
 * (counting frames the camera delivered, so gaps show drops), u32 payload length, u32 metadata
 * length, the metadata ([FrameMeta], empty when its capture result never came), and the packed
 * frame. Version 2 (`SLVRAW02`) ended the header after the ISO; version 1 (`SLVRAW01`) also had no
 * ISO and no metadata. `tools/slvraw_frame.py` reads all three; this reads version 3.
 */
internal object RawClip {
    const val MAGIC = "SLVRAW03"
    const val HEADER_BYTES = 568
    const val FRAME_HEADER_BYTES = 20
    private const val TEXT_BYTES = 32

    /**
     * The camera's colour data as DNG takes it: each matrix as nine numerator/denominator pairs
     * (18 ints; all zero when the camera doesn't report it), the matrices' illuminants (EXIF
     * LightSource codes, which Camera2's SENSOR_REFERENCE_ILLUMINANT uses too), the TIFF orientation
     * the clip was recorded in, and the camera's make and model.
     */
    class Colour(
        val colorMatrix1: IntArray,
        val colorMatrix2: IntArray,
        val forwardMatrix1: IntArray,
        val forwardMatrix2: IntArray,
        val calibration1: IntArray,
        val calibration2: IntArray,
        val illuminant1: Int,
        val illuminant2: Int,
        val orientation: Int,
        val make: String,
        val model: String,
    ) {
        val matrices: List<IntArray> get() = listOf(colorMatrix1, colorMatrix2, forwardMatrix1, forwardMatrix2, calibration1, calibration2)

        init {
            require(matrices.all { it.size == 18 })
        }

        override fun equals(other: Any?): Boolean =
            other is Colour && matrices.zip(other.matrices).all { (a, b) -> a.contentEquals(b) } &&
                illuminant1 == other.illuminant1 && illuminant2 == other.illuminant2 &&
                orientation == other.orientation && make == other.make && model == other.model

        override fun hashCode(): Int = listOf(matrices.map { it.toList() }, illuminant1, illuminant2, orientation, make, model).hashCode()

        companion object {
            /** No colour data: a develop then needs a template DNG from the same camera. */
            val NONE = Colour(
                IntArray(18), IntArray(18), IntArray(18), IntArray(18), IntArray(18), IntArray(18),
                illuminant1 = 0, illuminant2 = 0, orientation = 1, make = "", model = "",
            )
        }
    }

    /** [FrameMeta] without its lens-shading gains: 8 + 8 + 4 + 4 + 3 × 4 + 4 + 4 bytes. */
    const val META_CORE_BYTES = 44

    /**
     * What a develop needs from a frame's capture result: exposure time and frame duration (ns),
     * ISO and post-RAW boost (100 none, 0 not reported), the white balance as the sensor's neutral
     * (SENSOR_NEUTRAL_COLOR_POINT, DNG's AsShotNeutral; zeros if unknown), and the lens-shading
     * map ([lsmWidth] × [lsmHeight] points of four gains, R, G even rows, G odd rows, B; empty if
     * off). Stored little-endian: u64, u64, u32, u32, three f32, u32, u32, then the gains as f32.
     */
    class FrameMeta(
        val exposureNs: Long,
        val frameDurationNs: Long,
        val iso: Int,
        val boost: Int,
        val neutral: FloatArray,
        val lsmWidth: Int,
        val lsmHeight: Int,
        val lsm: FloatArray,
    ) {
        init {
            require(neutral.size == 3 && lsm.size == lsmWidth * lsmHeight * 4)
        }

        override fun equals(other: Any?): Boolean =
            other is FrameMeta && exposureNs == other.exposureNs && frameDurationNs == other.frameDurationNs &&
                iso == other.iso && boost == other.boost && neutral.contentEquals(other.neutral) &&
                lsmWidth == other.lsmWidth && lsmHeight == other.lsmHeight && lsm.contentEquals(other.lsm)

        override fun hashCode(): Int = listOf(exposureNs, frameDurationNs, iso, boost, neutral.toList(), lsmWidth, lsmHeight).hashCode()
    }

    fun meta(m: FrameMeta): ByteArray {
        val b = ByteBuffer.allocate(META_CORE_BYTES + 4 * m.lsm.size).order(ByteOrder.LITTLE_ENDIAN)
        b.putLong(m.exposureNs).putLong(m.frameDurationNs).putInt(m.iso).putInt(m.boost)
        m.neutral.forEach { b.putFloat(it) }
        b.putInt(m.lsmWidth).putInt(m.lsmHeight)
        m.lsm.forEach { b.putFloat(it) }
        return b.array()
    }

    fun readMeta(bytes: ByteArray): FrameMeta {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val exposure = b.long
        val duration = b.long
        val iso = b.int
        val boost = b.int
        val neutral = FloatArray(3) { b.float }
        val w = b.int
        val h = b.int
        return FrameMeta(exposure, duration, iso, boost, neutral, w, h, FloatArray(w * h * 4) { b.float })
    }

    data class Header(
        val width: Int,
        val height: Int,
        val cfa: Int,
        val black: IntArray,
        val white: Int,
        val bin: Int,
        val fps: Int,
        val isoCeiling: Int,
        val colour: Colour = Colour.NONE,
    ) {
        override fun equals(other: Any?): Boolean =
            other is Header && width == other.width && height == other.height && cfa == other.cfa &&
                black.contentEquals(other.black) && white == other.white && bin == other.bin && fps == other.fps &&
                isoCeiling == other.isoCeiling && colour == other.colour

        override fun hashCode(): Int = listOf(width, height, cfa, black.toList(), white, bin, fps, isoCeiling, colour).hashCode()
    }

    fun header(h: Header): ByteArray {
        require(h.black.size == 4)
        val b = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        b.put(MAGIC.toByteArray(Charsets.US_ASCII))
        b.putInt(h.width).putInt(h.height).putInt(10).putInt(1).putInt(h.cfa)
        h.black.forEach { b.putInt(it) }
        b.putInt(h.white).putInt(h.bin).putInt(h.fps).putInt(h.isoCeiling)
        h.colour.matrices.forEach { m -> m.forEach { b.putInt(it) } }
        b.putInt(h.colour.illuminant1).putInt(h.colour.illuminant2).putInt(h.colour.orientation)
        b.put(text(h.colour.make)).put(text(h.colour.model))
        return b.array()
    }

    fun readHeader(bytes: ByteArray): Header {
        val b = ByteBuffer.wrap(bytes, 0, HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(8).also { b.get(it) }.toString(Charsets.US_ASCII)
        require(magic == MAGIC) { "not a .slvraw file: $magic" }
        val width = b.int
        val height = b.int
        require(b.int == 10 && b.int == 1) { "unsupported packing" }
        val cfa = b.int
        val black = IntArray(4) { b.int }
        val white = b.int
        val bin = b.int
        val fps = b.int
        val isoCeiling = b.int
        val m = List(6) { IntArray(18) { b.int } }
        val illuminant1 = b.int
        val illuminant2 = b.int
        val orientation = b.int
        val make = ByteArray(TEXT_BYTES).also { b.get(it) }
        val model = ByteArray(TEXT_BYTES).also { b.get(it) }
        val colour = Colour(m[0], m[1], m[2], m[3], m[4], m[5], illuminant1, illuminant2, orientation, untext(make), untext(model))
        return Header(width, height, cfa, black, white, bin, fps, isoCeiling, colour)
    }

    /** [s] as zero-padded ASCII in [TEXT_BYTES] bytes, at most 31 characters (non-ASCII becomes `?`). */
    private fun text(s: String): ByteArray {
        val out = ByteArray(TEXT_BYTES)
        s.take(TEXT_BYTES - 1).forEachIndexed { i, c -> out[i] = (if (c.code in 32..126) c.code else '?'.code).toByte() }
        return out
    }

    private fun untext(b: ByteArray): String = String(b, Charsets.US_ASCII).substringBefore('\u0000')

    fun frameHeader(timestampNs: Long, index: Int, payloadLength: Int, metaLength: Int): ByteArray =
        ByteBuffer.allocate(FRAME_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(timestampNs).putInt(index).putInt(payloadLength).putInt(metaLength).array()
}
