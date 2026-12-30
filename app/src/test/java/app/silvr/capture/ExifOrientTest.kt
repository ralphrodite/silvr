package app.silvr.capture

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ExifOrientTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun flippedExifOrientationMapsAllEightValuesSymmetrically() {
        val pairs = listOf(1 to 2, 2 to 1, 3 to 4, 4 to 3, 5 to 6, 6 to 5, 7 to 8, 8 to 7)
        for ((input, expected) in pairs) {
            assertEquals(expected, flippedExifOrientation(input))
            assertEquals(input, flippedExifOrientation(expected))
        }
        assertNull(flippedExifOrientation(0))
        assertNull(flippedExifOrientation(9))
    }

    @Test
    fun mirrorTiffOrientationFlipsLittleEndianDngInPlaceWithoutTouchingPixels() {
        val payload = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66)
        val file = writeSyntheticTiff("le.dng", ByteOrder.LITTLE_ENDIAN, orientation = 6, trailingPayload = payload)

        assertTrue(mirrorTiffOrientation(file))
        assertEquals(5, readTiffOrientation(file, ByteOrder.LITTLE_ENDIAN))

        val bytesAfterFirst = file.readBytes()
        assertArrayEquals(payload, bytesAfterFirst.copyOfRange(bytesAfterFirst.size - payload.size, bytesAfterFirst.size))

        assertTrue(mirrorTiffOrientation(file))
        assertEquals(6, readTiffOrientation(file, ByteOrder.LITTLE_ENDIAN))
    }

    @Test
    fun mirrorTiffOrientationFlipsBigEndianTiff() {
        val file = writeSyntheticTiff("be.dng", ByteOrder.BIG_ENDIAN, orientation = 8, trailingPayload = byteArrayOf(9, 8, 7))

        assertTrue(mirrorTiffOrientation(file))
        assertEquals(7, readTiffOrientation(file, ByteOrder.BIG_ENDIAN))
    }

    @Test
    fun mirrorTiffOrientationIgnoresNonTiffFilesSafely() {
        val jpeg = temp.newFile("photo.jpg").apply { writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())) }
        val original = jpeg.readBytes()

        assertFalse(mirrorTiffOrientation(jpeg))
        assertArrayEquals(original, jpeg.readBytes())
    }

    @Test
    fun readDngBaselineExposureReadsSignedRationalInBothEndiannesses() {
        val lePos = writeBaselineTiff("base_pos.dng", ByteOrder.LITTLE_ENDIAN, numerator = 1, denominator = 4)
        val leNeg = writeBaselineTiff("base_neg.dng", ByteOrder.LITTLE_ENDIAN, numerator = -3, denominator = 4)
        val bePos = writeBaselineTiff("base_be.dng", ByteOrder.BIG_ENDIAN, numerator = 3, denominator = 2)

        assertEquals(0.25f, readDngBaselineExposure(lePos)!!, 1e-6f)
        assertEquals(-0.75f, readDngBaselineExposure(leNeg)!!, 1e-6f)
        assertEquals(1.5f, readDngBaselineExposure(bePos)!!, 1e-6f)
    }

    @Test
    fun readDngBaselineExposureHandlesMissingZeroDenominatorAndNonTiffSafely() {
        val noTag = writeSyntheticTiff("notag.dng", ByteOrder.LITTLE_ENDIAN, orientation = 1, trailingPayload = ByteArray(4))
        val zeroDen = writeBaselineTiff("zeroden.dng", ByteOrder.LITTLE_ENDIAN, numerator = 1, denominator = 0)
        val nonTiff = temp.newFile("plain.bin").apply { writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10)) }

        assertNull(readDngBaselineExposure(noTag))
        assertNull(readDngBaselineExposure(zeroDen))
        assertNull(readDngBaselineExposure(nonTiff))
        assertNull(readDngBaselineExposure(File(temp.root, "missing.dng")))
    }

    @Test
    fun readDngBaselineExposureReadsInlineFloatAndSignedLongTags() {
        val floatFile = writeInlineBaselineTiff("float.dng", ByteOrder.LITTLE_ENDIAN, type = 11, valueBits = java.lang.Float.floatToRawIntBits(-0.5f))
        val longFile = writeInlineBaselineTiff("long.dng", ByteOrder.BIG_ENDIAN, type = 9, valueBits = 2)

        assertEquals(-0.5f, readDngBaselineExposure(floatFile)!!, 1e-6f)
        assertEquals(2.0f, readDngBaselineExposure(longFile)!!, 1e-6f)
    }

    @Test
    fun mirrorTiffOrientationFlipsLongOrientationTagInBothEndiannesses() {
        fun writeLongOrientationTiff(name: String, order: ByteOrder, orientation: Int, payload: ByteArray): File {
            val size = 8 + 2 + 12 + payload.size
            val buf = ByteBuffer.allocate(size).order(order)
            putTiffHeader(buf, order)
            buf.putShort(1)
            buf.putShort(0x0112.toShort()).putShort(4).putInt(1).putInt(orientation)
            buf.put(payload)
            return temp.newFile(name).apply { writeBytes(buf.array()) }
        }
        fun readLongOrientation(file: File, order: ByteOrder): Int {
            val buf = ByteBuffer.wrap(file.readBytes()).order(order)
            val ifd0 = buf.getInt(4)
            return buf.getInt(ifd0 + 2 + 8)
        }

        val trailing = byteArrayOf(0x21, 0x43, 0x65)
        val le = writeLongOrientationTiff("le_long.dng", ByteOrder.LITTLE_ENDIAN, 6, trailing)
        val be = writeLongOrientationTiff("be_long.dng", ByteOrder.BIG_ENDIAN, 8, trailing)

        assertTrue(mirrorTiffOrientation(le))
        assertEquals(5, readLongOrientation(le, ByteOrder.LITTLE_ENDIAN))
        assertTrue(mirrorTiffOrientation(le))
        assertEquals(6, readLongOrientation(le, ByteOrder.LITTLE_ENDIAN))

        assertTrue(mirrorTiffOrientation(be))
        assertEquals(7, readLongOrientation(be, ByteOrder.BIG_ENDIAN))
        assertArrayEquals(trailing, be.readBytes().copyOfRange(be.length().toInt() - trailing.size, be.length().toInt()))
    }

    @Test
    fun readDngFactsKeepsLongSideWithoutExposureOrCalibrationTags() {
        // IFD0 with ImageWidth (4096) and ImageLength (3072) only — no exposure or ColorMatrix tags.
        val buf = ByteBuffer.allocate(8 + 2 + 24).order(ByteOrder.LITTLE_ENDIAN)
        putTiffHeader(buf, ByteOrder.LITTLE_ENDIAN)
        buf.putShort(2)
        buf.putShort(0x0100.toShort()).putShort(4).putInt(1).putInt(4096)
        buf.putShort(0x0101.toShort()).putShort(4).putInt(1).putInt(3072)
        val file = temp.newFile("size_only.dng").apply { writeBytes(buf.array()) }

        val facts = readDngFacts(file)
        assertEquals(4096, facts?.longSide)
        assertNull(facts?.color)
        assertNull(readDngExposure(file))
    }

    private fun writeBaselineTiff(
        name: String,
        order: ByteOrder,
        numerator: Int,
        denominator: Int,
    ): File {
        // Header (8) + IFD count (2) + 1 entry (12) + SRATIONAL payload (8)
        val payloadOffset = 8 + 2 + 12
        val buf = ByteBuffer.allocate(payloadOffset + 8).order(order)
        putTiffHeader(buf, order)
        buf.putShort(1)
        buf.putShort(0xC62A.toShort()).putShort(10).putInt(1).putInt(payloadOffset)
        buf.putInt(numerator).putInt(denominator)
        return temp.newFile(name).apply { writeBytes(buf.array()) }
    }

    private fun writeInlineBaselineTiff(
        name: String,
        order: ByteOrder,
        type: Short,
        valueBits: Int,
    ): File {
        val buf = ByteBuffer.allocate(8 + 2 + 12).order(order)
        putTiffHeader(buf, order)
        buf.putShort(1)
        buf.putShort(0xC62A.toShort()).putShort(type).putInt(1).putInt(valueBits)
        return temp.newFile(name).apply { writeBytes(buf.array()) }
    }

    private fun putTiffHeader(buf: ByteBuffer, order: ByteOrder) {
        if (order == ByteOrder.LITTLE_ENDIAN) {
            buf.put('I'.code.toByte()).put('I'.code.toByte())
        } else {
            buf.put('M'.code.toByte()).put('M'.code.toByte())
        }
        buf.putShort(42)
        buf.putInt(8)
    }

    private fun writeSyntheticTiff(
        name: String,
        order: ByteOrder,
        orientation: Int,
        trailingPayload: ByteArray,
    ): File {
        // 8-byte header + 2-byte IFD count + 2x 12-byte entries + trailing pixel payload
        val size = 8 + 2 + 24 + trailingPayload.size
        val buf = ByteBuffer.allocate(size).order(order)
        if (order == ByteOrder.LITTLE_ENDIAN) {
            buf.put('I'.code.toByte()).put('I'.code.toByte())
        } else {
            buf.put('M'.code.toByte()).put('M'.code.toByte())
        }
        buf.putShort(42)
        buf.putInt(8) // IFD0 offset

        buf.putShort(2) // entry count
        // Entry 0: ImageWidth (0x0100), LONG (4), count 1, value 4096
        buf.putShort(0x0100.toShort()).putShort(4).putInt(1).putInt(4096)
        // Entry 1: Orientation (0x0112), SHORT (3), count 1, inline value
        buf.putShort(0x0112.toShort()).putShort(3).putInt(1).putShort(orientation.toShort()).putShort(0)

        buf.put(trailingPayload)
        return temp.newFile(name).apply { writeBytes(buf.array()) }
    }

    private fun readTiffOrientation(file: File, order: ByteOrder): Int {
        val buf = ByteBuffer.wrap(file.readBytes()).order(order)
        val ifd0 = buf.getInt(4)
        // Second entry starts at ifd0 + 2 + 12; its SHORT value is at +8.
        return buf.getShort(ifd0 + 2 + 12 + 8).toInt() and 0xFFFF
    }

    @Test
    fun readDngColorSupportsSingleIlluminantAndComposesCameraCalibration() {
        val cm1 = floatArrayOf(
            0.95f, -0.25f, -0.10f,
            -0.45f, 1.30f, 0.15f,
            -0.05f, 0.20f, 0.60f,
        )
        val camCal1 = floatArrayOf(
            0.85f, 0f, 0f,
            0f, 1.00f, 0f,
            0f, 0f, 1.20f,
        )
        val wp3200 = app.silvr.film.LabWhiteBalance.whitepoint(3200.0)
        val composed = app.silvr.film.CameraColor.multiply(camCal1, cm1)
        val rawN = FloatArray(3) { r ->
            (composed[3 * r] * wp3200[0] + composed[3 * r + 1] * wp3200[1] + composed[3 * r + 2] * wp3200[2]).toFloat()
        }
        val neutral = floatArrayOf(rawN[0] / rawN[1], 1f, rawN[2] / rawN[1])

        // 4 entries in IFD0: ColorMatrix1 (9 SRATIONAL), CameraCalibration1 (9 SRATIONAL),
        // AsShotNeutral (3 RATIONAL), CalibrationIlluminant1 (SHORT = 21 = D65).
        val headerAndIfd = 8 + 2 + 4 * 12
        val cm1Off = headerAndIfd
        val cal1Off = cm1Off + 9 * 8
        val neutOff = cal1Off + 9 * 8
        val total = neutOff + 3 * 8
        val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        putTiffHeader(buf, ByteOrder.LITTLE_ENDIAN)
        buf.putShort(4)
        buf.putShort(0xC621.toShort()).putShort(10).putInt(9).putInt(cm1Off)
        buf.putShort(0xC623.toShort()).putShort(10).putInt(9).putInt(cal1Off)
        buf.putShort(0xC628.toShort()).putShort(5).putInt(3).putInt(neutOff)
        buf.putShort(0xC65A.toShort()).putShort(3).putInt(1).putShort(21).putShort(0)

        fun putScaled(arr: FloatArray) {
            for (v in arr) {
                buf.putInt(Math.round(v * 10000f))
                buf.putInt(10000)
            }
        }
        putScaled(cm1)
        putScaled(camCal1)
        putScaled(neutral)

        val file = temp.newFile("single_illum_front.dng").apply { writeBytes(buf.array()) }
        val color = readDngColor(file)
        assertTrue("Single-illuminant DNG must yield DngColor", color != null)
        val sceneK = app.silvr.film.LabWhiteBalance.sceneKelvin(color!!)
        assertTrue("Composed CameraCalibration1 must recover ~3200 K, got $sceneK", sceneK != null && kotlin.math.abs(sceneK - 3200f) <= 60f)
    }
}
