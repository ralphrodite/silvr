package app.silvr.capture

import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import app.silvr.film.DngColor
import app.silvr.film.DngFacts
import app.silvr.film.IlluminantCalibration
import java.io.File
import java.io.RandomAccessFile

private const val TIFF_TAG_NEW_SUBFILE_TYPE = 0x00FE
private const val TIFF_TAG_IMAGE_WIDTH = 0x0100
private const val TIFF_TAG_IMAGE_LENGTH = 0x0101
private const val TIFF_TAG_DEFAULT_CROP_SIZE = 0xC620
private const val TIFF_TAG_ORIENTATION = 0x0112
private const val TIFF_TAG_EXPOSURE_TIME = 0x829A
private const val TIFF_TAG_FNUMBER = 0x829D
private const val TIFF_TAG_EXIF_IFD = 0x8769
private const val TIFF_TAG_ISO = 0x8827
private const val TIFF_TAG_COLOR_MATRIX1 = 0xC621
private const val TIFF_TAG_COLOR_MATRIX2 = 0xC622
private const val TIFF_TAG_CAMERA_CALIBRATION1 = 0xC623
private const val TIFF_TAG_CAMERA_CALIBRATION2 = 0xC624
private const val TIFF_TAG_ANALOG_BALANCE = 0xC627
private const val TIFF_TAG_AS_SHOT_NEUTRAL = 0xC628
private const val TIFF_TAG_BASELINE_EXPOSURE = 0xC62A
private const val TIFF_TAG_CAL_ILLUMINANT1 = 0xC65A
private const val TIFF_TAG_CAL_ILLUMINANT2 = 0xC65B
private const val TIFF_TYPE_SHORT = 3
private const val TIFF_TYPE_LONG = 4
private const val TIFF_TYPE_RATIONAL = 5
private const val TIFF_TYPE_SSHORT = 8
private const val TIFF_TYPE_SLONG = 9
private const val TIFF_TYPE_SRATIONAL = 10
private const val TIFF_TYPE_FLOAT = 11
private const val TIFF_TYPE_DOUBLE = 12

private class TiffIfd0(
    val raf: RandomAccessFile,
    val len: Long,
    val littleEndian: Boolean,
    val ifd0: Long,
    val count: Int,
) {
    fun u16(b: ByteArray, o: Int): Int = if (littleEndian) {
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    } else {
        ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
    }

    fun u32(b: ByteArray, o: Int): Long = s32(b, o).toLong() and 0xFFFF_FFFFL

    fun s32(b: ByteArray, o: Int): Int = if (littleEndian) {
        (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 3].toInt() and 0xFF) shl 24)
    } else {
        ((b[o].toInt() and 0xFF) shl 24) or
            ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or
            (b[o + 3].toInt() and 0xFF)
    }

    fun s64(b: ByteArray, o: Int): Long = if (littleEndian) {
        var v = 0L
        for (i in 0 until 8) v = v or ((b[o + i].toLong() and 0xFFL) shl (i * 8))
        v
    } else {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (b[o + i].toLong() and 0xFFL)
        v
    }

    fun readAt(offset: Long, size: Int): ByteArray? {
        if (offset < 8L || offset + size > len) return null
        return ByteArray(size).also {
            raf.seek(offset)
            raf.readFully(it)
        }
    }

    inline fun <R> findTag(tag: Int, onFound: (entryOffset: Long, type: Int, valueCount: Long, entry: ByteArray) -> R): R? {
        val entry = ByteArray(12)
        for (i in 0 until count) {
            val offset = ifd0 + 2L + i * 12L
            raf.seek(offset)
            raf.readFully(entry)
            if (u16(entry, 0) == tag) {
                return onFound(offset, u16(entry, 2), u32(entry, 4), entry)
            }
        }
        return null
    }
}

private inline fun <R> withTiffIfd0(file: File, mode: String, block: TiffIfd0.() -> R?): R? = runCatching {
    val len = file.length()
    if (len < 8L) return null
    RandomAccessFile(file, mode).use { raf ->
        val header = ByteArray(8)
        raf.readFully(header)
        val littleEndian = when {
            header[0] == 'I'.code.toByte() && header[1] == 'I'.code.toByte() &&
                header[2] == 42.toByte() && header[3] == 0.toByte() -> true
            header[0] == 'M'.code.toByte() && header[1] == 'M'.code.toByte() &&
                header[2] == 0.toByte() && header[3] == 42.toByte() -> false
            else -> return null
        }
        val probe = TiffIfd0(raf, len, littleEndian, ifd0 = 0L, count = 0)
        val ifd0 = probe.u32(header, 4)
        if (ifd0 < 8L || ifd0 + 2L > len) return null
        val countBytes = ByteArray(2)
        raf.seek(ifd0)
        raf.readFully(countBytes)
        val count = probe.u16(countBytes, 0)
        if (ifd0 + 2L + count * 12L > len) return null
        TiffIfd0(raf, len, littleEndian, ifd0, count).block()
    }
}.getOrNull()

/**
 * Reads DNG `BaselineExposure` (tag `0xC62A`) from [file]'s IFD0 without loading pixels.
 *
 * Returns the camera's intended EV shift relative to zeroed RAW linear scaling, or `null` when the
 * tag is absent, non-scalar, malformed, or [file] is not a readable TIFF/DNG.
 */
fun readDngBaselineExposure(file: File): Float? = withTiffIfd0(file, "r") {
    findTag(TIFF_TAG_BASELINE_EXPOSURE) { _, type, valueCount, entry ->
        if (valueCount != 1L) return@findTag null
        val ev = when (type) {
            TIFF_TYPE_SRATIONAL -> {
                val buf = readAt(u32(entry, 8), 8) ?: return@findTag null
                val den = s32(buf, 4)
                if (den == 0) return@findTag null
                s32(buf, 0).toDouble() / den.toDouble()
            }
            TIFF_TYPE_RATIONAL -> {
                val buf = readAt(u32(entry, 8), 8) ?: return@findTag null
                val den = u32(buf, 4)
                if (den == 0L) return@findTag null
                u32(buf, 0).toDouble() / den.toDouble()
            }
            TIFF_TYPE_DOUBLE -> {
                val buf = readAt(u32(entry, 8), 8) ?: return@findTag null
                Double.fromBits(s64(buf, 0))
            }
            TIFF_TYPE_FLOAT -> Float.fromBits(s32(entry, 8)).toDouble()
            TIFF_TYPE_SLONG -> s32(entry, 8).toDouble()
            TIFF_TYPE_SSHORT -> u16(entry, 8).toShort().toDouble()
            else -> return@findTag null
        }
        ev.toFloat().takeIf { it.isFinite() }
    }
}

/**
 * Returns the horizontally mirrored EXIF orientation tag (`1..8`), or null if [orientation]
 * is outside the standard range.
 *
 * Matches Android CameraX's `Exif.flipHorizontally()`:
 * `1 ↔ 2`, `3 ↔ 4`, `5 ↔ 6`, `7 ↔ 8`.
 */
fun flippedExifOrientation(orientation: Int): Int? = when (orientation) {
    1 -> 2
    2 -> 1
    3 -> 4
    4 -> 3
    5 -> 6
    6 -> 5
    7 -> 8
    8 -> 7
    else -> null
}

/**
 * Toggles the IFD0 EXIF `Orientation` (`0x0112`) tag of a TIFF/DNG file horizontally in place.
 *
 * Android's `DngImage2Disk` ignores `ImageCapture.Metadata.isReversedHorizontal`, and
 * `ExifInterface.saveAttributes()` only writes JPEG/PNG/WebP. Updating the 2-byte inline SHORT
 * value in IFD0 lets `negs` mirror front-camera RAW captures via `ImageBuf::oriented`.
 */
fun mirrorTiffOrientation(file: File): Boolean = withTiffIfd0(file, "rw") {
    findTag(TIFF_TAG_ORIENTATION) { offset, type, valueCount, entry ->
        if (valueCount != 1L) return@findTag false
        when (type) {
            TIFF_TYPE_SHORT -> {
                val mirrored = flippedExifOrientation(u16(entry, 8)) ?: return@findTag false
                raf.seek(offset + 8L)
                if (littleEndian) {
                    raf.write(mirrored and 0xFF)
                    raf.write((mirrored ushr 8) and 0xFF)
                } else {
                    raf.write((mirrored ushr 8) and 0xFF)
                    raf.write(mirrored and 0xFF)
                }
                true
            }
            TIFF_TYPE_LONG -> {
                val mirrored = flippedExifOrientation(s32(entry, 8)) ?: return@findTag false
                raf.seek(offset + 8L)
                if (littleEndian) {
                    for (k in 0 until 4) raf.write((mirrored ushr (8 * k)) and 0xFF)
                } else {
                    for (k in 3 downTo 0) raf.write((mirrored ushr (8 * k)) and 0xFF)
                }
                true
            }
            else -> false
        }
    }
} ?: false

/**
 * Applies both EXIF horizontal flip and clockwise rotation read from [file].
 *
 * Flipping before rotation matches the EXIF standard for all eight orientations (`1..8`),
 * including front-camera transpose (`5`: flip + 270°) and transverse (`7`: flip + 90°).
 */
fun Bitmap.orientFromExif(file: File): Bitmap {
    val exif = runCatching { ExifInterface(file) }.getOrNull() ?: return this
    val flipped = exif.isFlipped
    val degrees = exif.rotationDegrees
    if (!flipped && degrees == 0) return this
    val matrix = Matrix().apply {
        if (flipped) postScale(-1f, 1f)
        if (degrees != 0) postRotate(degrees.toFloat())
    }
    return Bitmap.createBitmap(this, 0, 0, width, height, matrix, true)
}

/** Shutter time (seconds), ISO speed, and lens f-number read from EXIF or DNG TIFF headers. */
data class ShotExposure(
    val exposureSec: Double? = null,
    val iso: Int? = null,
    val aperture: Float? = null,
)

/** Exposure plus DNG illuminant calibration estimate (`AsShotNeutral` + `ColorMatrix1/2`). */
data class DngSceneMetadata(
    val exposure: ShotExposure,
    val ambientKelvin: Int? = null,
    val offPlanckianTint: Float = 0f,
    /** The calibration the estimate came from, for a develop that needs it (Lab white balance). */
    val color: DngColor? = null,
    /** The RAW's longest side in pixels (its default crop when it has one). */
    val longSide: Int? = null,
)

/**
 * Reads exposure (`ExposureTime`, `ISO`, `FNumber`) and DNG illuminant calibration (`ColorMatrix1/2`,
 * `CalibrationIlluminant1/2`, `AsShotNeutral`) from a TIFF/DNG file's IFD0 and optional `ExifIFD`.
 */
fun readDngSceneMetadata(file: File): DngSceneMetadata? = withTiffIfd0(file, "r") {
    fun TiffIfd0.readRationalScalar(type: Int, entry: ByteArray): Double? = when (type) {
        TIFF_TYPE_RATIONAL -> readAt(u32(entry, 8), 8)?.let { buf ->
            val den = u32(buf, 4)
            if (den > 0L) u32(buf, 0).toDouble() / den.toDouble() else null
        }
        TIFF_TYPE_SRATIONAL -> readAt(u32(entry, 8), 8)?.let { buf ->
            val den = s32(buf, 4)
            if (den != 0) s32(buf, 0).toDouble() / den.toDouble() else null
        }
        TIFF_TYPE_FLOAT -> Float.fromBits(s32(entry, 8)).toDouble()
        TIFF_TYPE_DOUBLE -> readAt(u32(entry, 8), 8)?.let { Double.fromBits(s64(it, 0)) }
        else -> null
    }?.takeIf { it.isFinite() && it > 0.0 }

    fun TiffIfd0.readRationalArray(type: Int, valueCount: Long, expectedCount: Int, entry: ByteArray): FloatArray? {
        if (valueCount != expectedCount.toLong()) return null
        if (type != TIFF_TYPE_RATIONAL && type != TIFF_TYPE_SRATIONAL) return null
        val buf = readAt(u32(entry, 8), expectedCount * 8) ?: return null
        return FloatArray(expectedCount) { idx ->
            val off = idx * 8
            val v = if (type == TIFF_TYPE_RATIONAL) {
                val den = u32(buf, off + 4)
                if (den == 0L) return null
                u32(buf, off).toDouble() / den.toDouble()
            } else {
                val den = s32(buf, off + 4)
                if (den == 0) return null
                s32(buf, off).toDouble() / den.toDouble()
            }
            if (!v.isFinite()) return null
            v.toFloat()
        }
    }

    var expSec: Double? = null
    var iso: Int? = null
    var aperture: Float? = null
    var cm1: FloatArray? = null
    var cm2: FloatArray? = null
    var cal1: FloatArray? = null
    var cal2: FloatArray? = null
    var analogBalance: FloatArray? = null
    var ill1: Int? = null
    var ill2: Int? = null
    var asShotNeutral: FloatArray? = null
    var subfileType: Int? = null
    var width: Int? = null
    var height: Int? = null
    var cropLongSide: Int? = null

    fun TiffIfd0.scanIfd(readCalibrationTags: Boolean) {
        val entry = ByteArray(12)
        for (i in 0 until count) {
            val offset = ifd0 + 2L + i * 12L
            raf.seek(offset)
            raf.readFully(entry)
            val tag = u16(entry, 0)
            val type = u16(entry, 2)
            val valueCount = u32(entry, 4)
            if (valueCount < 1L) continue
            when (tag) {
                TIFF_TAG_EXPOSURE_TIME -> if (expSec == null && valueCount == 1L) {
                    expSec = readRationalScalar(type, entry)
                }
                TIFF_TAG_FNUMBER -> if (aperture == null && valueCount == 1L) {
                    aperture = readRationalScalar(type, entry)?.toFloat()
                }
                TIFF_TAG_ISO -> if (iso == null) {
                    val v = when (type) {
                        TIFF_TYPE_SHORT -> if (valueCount <= 2L) u16(entry, 8) else readAt(u32(entry, 8), 2)?.let { u16(it, 0) }
                        TIFF_TYPE_LONG -> if (valueCount == 1L) s32(entry, 8) else readAt(u32(entry, 8), 4)?.let { s32(it, 0) }
                        else -> null
                    }
                    iso = v?.takeIf { it > 0 }
                }
                TIFF_TAG_COLOR_MATRIX1 -> if (readCalibrationTags && cm1 == null) {
                    cm1 = readRationalArray(type, valueCount, 9, entry)
                }
                TIFF_TAG_COLOR_MATRIX2 -> if (readCalibrationTags && cm2 == null) {
                    cm2 = readRationalArray(type, valueCount, 9, entry)
                }
                TIFF_TAG_CAMERA_CALIBRATION1 -> if (readCalibrationTags && cal1 == null) {
                    cal1 = readRationalArray(type, valueCount, 9, entry)
                }
                TIFF_TAG_CAMERA_CALIBRATION2 -> if (readCalibrationTags && cal2 == null) {
                    cal2 = readRationalArray(type, valueCount, 9, entry)
                }
                TIFF_TAG_ANALOG_BALANCE -> if (readCalibrationTags && analogBalance == null) {
                    analogBalance = readRationalArray(type, valueCount, 3, entry)
                }
                TIFF_TAG_AS_SHOT_NEUTRAL -> if (readCalibrationTags && asShotNeutral == null) {
                    asShotNeutral = readRationalArray(type, valueCount, 3, entry)
                }
                TIFF_TAG_NEW_SUBFILE_TYPE -> if (readCalibrationTags && valueCount == 1L && type == TIFF_TYPE_LONG) {
                    subfileType = s32(entry, 8)
                }
                TIFF_TAG_IMAGE_WIDTH, TIFF_TAG_IMAGE_LENGTH -> if (readCalibrationTags && valueCount == 1L) {
                    val v = when (type) {
                        TIFF_TYPE_SHORT -> u16(entry, 8)
                        TIFF_TYPE_LONG -> s32(entry, 8)
                        else -> null
                    }?.takeIf { it > 0 }
                    if (tag == TIFF_TAG_IMAGE_WIDTH) width = v else height = v
                }
                TIFF_TAG_DEFAULT_CROP_SIZE -> if (readCalibrationTags && valueCount == 2L) {
                    cropLongSide = when (type) {
                        TIFF_TYPE_SHORT -> maxOf(u16(entry, 8), u16(entry, 10))
                        TIFF_TYPE_LONG -> readAt(u32(entry, 8), 8)?.let { maxOf(s32(it, 0), s32(it, 4)) }
                        else -> readRationalArray(type, valueCount, 2, entry)?.let { maxOf(it[0], it[1]).toInt() }
                    }?.takeIf { it > 0 }
                }
                TIFF_TAG_CAL_ILLUMINANT1 -> if (readCalibrationTags && ill1 == null && valueCount == 1L && type == TIFF_TYPE_SHORT) {
                    ill1 = u16(entry, 8)
                }
                TIFF_TAG_CAL_ILLUMINANT2 -> if (readCalibrationTags && ill2 == null && valueCount == 1L && type == TIFF_TYPE_SHORT) {
                    ill2 = u16(entry, 8)
                }
            }
        }
    }

    scanIfd(readCalibrationTags = true)
    if (expSec == null || iso == null || aperture == null) {
        val exifOffset = findTag(TIFF_TAG_EXIF_IFD) { _, type, valueCount, entry ->
            if (valueCount == 1L && type == TIFF_TYPE_LONG) u32(entry, 8) else null
        }
        if (exifOffset != null && exifOffset >= 8L && exifOffset + 2L <= len) {
            val countBytes = ByteArray(2)
            raf.seek(exifOffset)
            raf.readFully(countBytes)
            val subCount = u16(countBytes, 0)
            if (exifOffset + 2L + subCount * 12L <= len) {
                TiffIfd0(raf, len, littleEndian, exifOffset, subCount).scanIfd(readCalibrationTags = false)
            }
        }
    }

    val neutral = asShotNeutral
    val k1 = IlluminantCalibration.kelvinForIlluminantCode(ill1)
    val k2 = IlluminantCalibration.kelvinForIlluminantCode(ill2)
    val calibration = IlluminantCalibration.fromMatrices(
        k1 = k1,
        cm1 = cm1,
        cal1 = cal1,
        k2 = k2,
        cm2 = cm2,
        cal2 = cal2,
        analogBalance = analogBalance,
    )
    val color = if (neutral != null && neutral[0] > 1e-4f && neutral[1] > 1e-4f && neutral[2] > 1e-4f && calibration != null) {
        DngColor(neutral, calibration)
    } else {
        null
    }
    val wbEst = color?.let { c ->
        val n = c.asShotNeutral
        c.calibration.estimateKelvinAndTint(1f / n[0], 1f / n[1], 1f / n[2])
    }

    // IFD0 holds the RAW unless it's a reduced-size preview (NewSubfileType 1).
    val w = width
    val h = height
    val longSide = if (subfileType == 1) null else cropLongSide ?: if (w != null && h != null) maxOf(w, h) else null

    val exposure = ShotExposure(expSec, iso, aperture)
    if (expSec == null && iso == null && aperture == null && wbEst == null && color == null && longSide == null) null
    else DngSceneMetadata(exposure, wbEst?.first, wbEst?.second ?: 0f, color, longSide)
}

/** [file]'s white balance and colour matrices (`AsShotNeutral`, `ColorMatrix1/2`, `CalibrationIlluminant1/2`). */
fun readDngColor(file: File): DngColor? = readDngSceneMetadata(file)?.color

/** What a develop reads from [file]: its colour and its longest side. */
fun readDngFacts(file: File): DngFacts? = readDngSceneMetadata(file)?.let { DngFacts(it.color, it.longSide) }

/**
 * Reads `ExposureTime` (`0x829A`), `PhotographicSensitivity` / ISO (`0x8827`), and `FNumber`
 * (`0x829D`) from a TIFF/DNG file's IFD0 and optional `ExifIFD`.
 */
fun readDngExposure(file: File): ShotExposure? =
    readDngSceneMetadata(file)?.exposure?.takeIf { it.exposureSec != null || it.iso != null || it.aperture != null }

/**
 * Reads shutter speed, ISO, and f-number from [exif] (typically from a developed gallery JPEG),
 * falling back to [shot]'s on-disk `camera.jpg` EXIF and `raw.dng` TIFF/DNG headers when missing.
 */
fun readShotExposure(shot: Shot, exif: ExifInterface? = null): ShotExposure {
    var expSec = exif?.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)?.takeIf { it > 0.0 }
    var iso = exif?.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0)?.takeIf { it > 0 }
    var aperture = exif?.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0)?.takeIf { it > 0.1 }?.toFloat()
    if ((expSec == null || iso == null || aperture == null) && shot.cameraJpeg.length() > 0) {
        runCatching { ExifInterface(shot.cameraJpeg) }.getOrNull()?.let { camExif ->
            if (expSec == null) expSec = camExif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0).takeIf { it > 0.0 }
            if (iso == null) iso = camExif.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0).takeIf { it > 0 }
            if (aperture == null) aperture = camExif.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0).takeIf { it > 0.1 }?.toFloat()
        }
    }
    if ((expSec == null || iso == null || aperture == null) && shot.raw.length() > 0) {
        readDngExposure(shot.raw)?.let { dng ->
            if (expSec == null) expSec = dng.exposureSec
            if (iso == null) iso = dng.iso
            if (aperture == null) aperture = dng.aperture
        }
    }
    return ShotExposure(expSec, iso, aperture)
}
