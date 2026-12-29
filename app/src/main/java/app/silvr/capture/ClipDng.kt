package app.silvr.capture

import app.silvr.camera.RawClip
import app.silvr.film.DngColor
import app.silvr.film.DngFacts
import app.silvr.film.IlluminantCalibration
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TreeMap
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * One frame of a version 3 RAW clip as a DNG negs can develop: the mosaic, the clip's colour data,
 * and the frame's exposure, ISO, white balance (AsShotNeutral) and lens-shading map (an
 * OpcodeList2 GainMap, the way DngCreator writes one). It's a port of `tools/slvraw_to_dng.py`'s
 * canonical path, kept byte for byte the same (checked by `ClipDngTest` against the Python tool's
 * output): a little-endian TIFF with the tags in order, values over four bytes in word-aligned
 * blobs after the IFD, then the 16-bit mosaic as one strip.
 */
internal object ClipDng {
    /** Camera2 SENSOR_INFO_COLOR_FILTER_ARRANGEMENT → DNG CFAPattern (0 red, 1 green, 2 blue). */
    private val CFA_PATTERNS = mapOf(
        0 to intArrayOf(0, 1, 1, 2),
        1 to intArrayOf(1, 0, 2, 1),
        2 to intArrayOf(1, 2, 0, 1),
        3 to intArrayOf(2, 1, 1, 0),
    )

    private class Entry(val type: Int, val count: Int, val bytes: ByteArray)

    class Written(val bytes: ByteArray, val facts: DngFacts)

    fun write(h: RawClip.Header, meta: RawClip.FrameMeta?, mosaic: ShortArray): ByteArray =
        writeWithFacts(h, meta, mosaic).bytes

    /**
     * Writes the DNG bytes and builds the matching [DngFacts] in memory (using the exact
     * microRational-rounded `AsShotNeutral` and rational color matrices written into the DNG),
     * avoiding a second disk open + TIFF parse per clip frame.
     */
    fun writeWithFacts(h: RawClip.Header, meta: RawClip.FrameMeta?, mosaic: ShortArray): Written {
        require(mosaic.size == h.width * h.height)
        val pattern = CFA_PATTERNS[h.cfa] ?: error("unknown CFA arrangement ${h.cfa}")
        val c = h.colour
        val neutral = meta?.neutral?.takeIf { n -> n.all { it > 0f } }?.map { it.toDouble() } ?: greyWorld(h, pattern, mosaic)
        val e = TreeMap<Int, Entry>()
        e[254] = long(0)
        e[258] = short(16)
        e[259] = short(1)
        e[262] = short(32803)
        e[274] = short(if (c.orientation != 0) c.orientation else 1)
        e[277] = short(1)
        e[284] = short(1)
        e[305] = ascii("Silvr")
        e[33421] = short(2, 2)
        e[33422] = Entry(1, 4, ByteArray(4) { pattern[it].toByte() })
        e[50706] = Entry(1, 4, byteArrayOf(1, 4, 0, 0))
        e[50707] = Entry(1, 4, byteArrayOf(1, 1, 0, 0))
        e[50710] = Entry(1, 3, byteArrayOf(0, 1, 2))
        e[50711] = short(1)
        e[50713] = short(2, 2)
        e[50714] = long(*h.black)
        e[50717] = long(h.white)
        e[50728] = microRational(neutral)
        if (c.make.isNotEmpty()) e[271] = ascii(c.make)
        if (c.model.isNotEmpty()) e[272] = ascii(c.model)
        e[50708] = ascii("${c.make} ${c.model}".trim().ifEmpty { "Silvr RAW clip" })
        val matrices = listOf(
            c.colorMatrix1 to 50721, c.colorMatrix2 to 50722, c.calibration1 to 50723,
            c.calibration2 to 50724, c.forwardMatrix1 to 50964, c.forwardMatrix2 to 50965,
        )
        for ((m, tag) in matrices) {
            if ((0 until 9).all { m[2 * it + 1] != 0 }) e[tag] = signedRational(m)
        }
        if (e.containsKey(50721) && c.illuminant1 != 0) e[50778] = short(c.illuminant1)
        if (e.containsKey(50722) && c.illuminant2 != 0) e[50779] = short(c.illuminant2)
        if (meta != null && meta.exposureNs > 0) {
            e[33434] = Entry(5, 1, le(8) { putInt(((meta.exposureNs + 500) / 1000).toInt()).putInt(1_000_000) })
            e[34855] = short(min(meta.iso, 65535))
        }
        if (meta != null && meta.lsmWidth > 0 && meta.lsmHeight > 0) {
            val blob = gainMapOpcodes(meta, h.width, h.height, pattern)
            e[51009] = Entry(7, blob.size, blob)
        }
        val bytes = tiff(e, h.width, h.height, mosaic)
        val facts = buildFacts(h, neutral, e.containsKey(50721), e.containsKey(50722))
        return Written(bytes, facts)
    }

    private fun buildFacts(h: RawClip.Header, neutral: List<Double>, hasCm1: Boolean, hasCm2: Boolean): DngFacts {
        val c = h.colour
        // Match microRational's exact quantized value and ExifOrient.readRationalArray's Double division.
        val qNeutral = FloatArray(3) { i ->
            val num = floor(neutral[i] * 1_000_000 + 0.5).toLong().toInt().toLong() and 0xFFFF_FFFFL
            (num.toDouble() / 1_000_000.0).toFloat()
        }
        val k1 = if (hasCm1 && c.illuminant1 != 0) IlluminantCalibration.kelvinForIlluminantCode(c.illuminant1) else null
        val k2 = if (hasCm2 && c.illuminant2 != 0) IlluminantCalibration.kelvinForIlluminantCode(c.illuminant2) else null
        val color = if (qNeutral[0] > 1e-4f && qNeutral[1] > 1e-4f && qNeutral[2] > 1e-4f &&
            hasCm1 && hasCm2 && k1 != null && k2 != null
        ) {
            val m1 = FloatArray(9) { i -> (c.colorMatrix1[2 * i].toDouble() / c.colorMatrix1[2 * i + 1].toDouble()).toFloat() }
            val m2 = FloatArray(9) { i -> (c.colorMatrix2[2 * i].toDouble() / c.colorMatrix2[2 * i + 1].toDouble()).toFloat() }
            DngColor(qNeutral, IlluminantCalibration.ordered(k1, m1, k2, m2))
        } else {
            null
        }
        return DngFacts(color, max(h.width, h.height))
    }

    /**
     * OpcodeList2 with one GainMap per CFA position, from Camera2's lens-shading map (channels R,
     * G on even rows, G on odd rows, B). Opcode lists are big-endian whatever the TIFF's order.
     */
    private fun gainMapOpcodes(m: RawClip.FrameMeta, width: Int, height: Int, pattern: IntArray): ByteArray {
        val rows = m.lsmHeight
        val cols = m.lsmWidth
        val ops = listOf(0 to 0, 0 to 1, 1 to 0, 1 to 1).map { (y0, x0) ->
            val colour = pattern[2 * y0 + x0]
            val channel = when (colour) {
                0 -> 0
                2 -> 3
                else -> if (y0 == 0) 1 else 2
            }
            val params = ByteBuffer.allocate(76 + 4 * rows * cols).order(ByteOrder.BIG_ENDIAN)
            intArrayOf(y0, x0, height, width, 0, 1, 2, 2, rows, cols).forEach { params.putInt(it) }
            params.putDouble(1.0 / max(rows - 1, 1)).putDouble(1.0 / max(cols - 1, 1)).putDouble(0.0).putDouble(0.0)
            params.putInt(1)
            for (r in 0 until rows) for (cc in 0 until cols) params.putFloat(m.lsm[(r * cols + cc) * 4 + channel])
            val body = params.array()
            ByteBuffer.allocate(16 + body.size).order(ByteOrder.BIG_ENDIAN)
                .putInt(9).putInt(0x01030000).putInt(0).putInt(body.size).put(body).array()
        }
        val out = ByteBuffer.allocate(4 + ops.sumOf { it.size }).order(ByteOrder.BIG_ENDIAN).putInt(ops.size)
        ops.forEach { out.put(it) }
        return out.array()
    }

    /** Each channel's mean over black, as the neutral (green 1), for a frame without one. */
    private fun greyWorld(h: RawClip.Header, pattern: IntArray, mosaic: ShortArray): List<Double> {
        val sum = DoubleArray(3)
        val count = LongArray(3)
        for (y in 0 until h.height) for (x in 0 until h.width) {
            val p = 2 * (y % 2) + x % 2
            sum[pattern[p]] += (mosaic[y * h.width + x].toInt() and 0xFFFF) - h.black[p].toDouble()
            count[pattern[p]]++
        }
        val mean = DoubleArray(3) { max(sum[it] / max(count[it], 1), 1e-3) }
        return listOf(mean[0] / mean[1], 1.0, mean[2] / mean[1])
    }

    /** The TIFF itself, laid out as `tools/make_burst_sample.py`'s `write_dng` does. */
    private fun tiff(given: TreeMap<Int, Entry>, width: Int, height: Int, mosaic: ShortArray): ByteArray {
        val stripBytes = 2 * mosaic.size
        val e = TreeMap(given)
        e[256] = long(width)
        e[257] = long(height)
        e[278] = long(height)
        e[279] = long(stripBytes)
        e[273] = long(0) // set below
        val dataAt = 8 + 2 + 12 * e.size + 4
        val blobs = java.io.ByteArrayOutputStream()
        val inline = HashMap<Int, ByteArray>()
        for ((tag, entry) in e) {
            if (entry.bytes.size <= 4) {
                inline[tag] = entry.bytes.copyOf(4)
            } else {
                if (blobs.size() % 2 != 0) blobs.write(0)
                inline[tag] = le(4) { putInt(dataAt + blobs.size()) }
                blobs.write(entry.bytes)
            }
        }
        if (blobs.size() % 2 != 0) blobs.write(0)
        val stripAt = dataAt + blobs.size()
        val out = ByteBuffer.allocate(stripAt + stripBytes).order(ByteOrder.LITTLE_ENDIAN)
        out.put(byteArrayOf('I'.code.toByte(), 'I'.code.toByte(), 42, 0)).putInt(8).putShort(e.size.toShort())
        for ((tag, entry) in e) {
            out.putShort(tag.toShort()).putShort(entry.type.toShort()).putInt(entry.count)
            out.put(if (tag == 273) le(4) { putInt(stripAt) } else inline.getValue(tag))
        }
        out.putInt(0).put(blobs.toByteArray())
        out.asShortBuffer().put(mosaic)
        return out.array()
    }

    private inline fun le(size: Int, fill: ByteBuffer.() -> Unit): ByteArray =
        ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(fill).array()

    private fun short(vararg v: Int) = Entry(3, v.size, le(2 * v.size) { v.forEach { putShort(it.toShort()) } })
    private fun long(vararg v: Int) = Entry(4, v.size, le(4 * v.size) { v.forEach { putInt(it) } })
    private fun ascii(s: String) = Entry(2, s.length + 1, (s + "\u0000").toByteArray(Charsets.US_ASCII))

    /** RATIONAL at 1e6, rounded half up, exactly as `slvraw_to_dng.py`'s `micro_rational`. */
    private fun microRational(v: List<Double>) =
        Entry(5, v.size, le(8 * v.size) { v.forEach { putInt(floor(it * 1_000_000 + 0.5).toLong().toInt()).putInt(1_000_000) } })

    /** SRATIONAL from nine numerator/denominator pairs, as the camera reported them. */
    private fun signedRational(pairs: IntArray) = Entry(10, 9, le(72) { pairs.forEach { putInt(it) } })
}
