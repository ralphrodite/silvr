package app.silvr.film

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.FaceDetector
import androidx.core.graphics.scale
import androidx.exifinterface.media.ExifInterface
import app.silvr.capture.Shot
import app.silvr.capture.ShotInfo
import app.silvr.capture.ShotScene
import app.silvr.capture.orientFromExif
import app.silvr.capture.readDngSceneMetadata
import app.silvr.capture.readShotExposure
import app.silvr.gl.LumaAnalyzer
import app.silvr.gl.SceneToneStats
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Where the Editor's Film Advisor scene reading came from, shown honestly in the sheet. */
enum class SceneAnalysisSource(val label: String) {
    Capture("Measured at capture"),
    RawExif("Estimated from RAW and EXIF"),
    JpegExif("Estimated from JPEG and EXIF"),
}

/** Resolved scene inputs for [SceneStockAdvisor] in the Editor. */
data class EditorSceneAnalysis(
    val inputs: SceneInputs,
    val source: SceneAnalysisSource,
    val refinedWithPixels: Boolean = true,
    val exposureSec: Double? = null,
)

/**
 * Resolves [SceneInputs] for a saved [Shot] in the Editor: uses the capture-time [ShotScene] when
 * available, and falls back to DNG/EXIF exposure + DNG `AsShotNeutral`/`ColorMatrix` illuminant
 * estimation + pre-film pixel tone and face analysis on older shots without saved telemetry.
 */
object EditorSceneAnalyzer {
    private const val DEFAULT_APERTURE = 1.8f
    private const val ANALYSIS_MAX_SIDE = 320
    private const val MAX_DETECTED_FACES = 3
    private const val FACE_CONFIDENCE_MIN = 0.45f

    /**
     * Pure metadata + pixel-stats fusion (JVM-testable without Android Bitmaps).
     * Returns null when neither capture telemetry, EXIF exposure, nor pixel tone stats exist.
     */
    fun analyzeFromMetadataAndTone(
        shot: Shot,
        info: ShotInfo,
        developedExif: ExifInterface? = null,
        pixelTone: SceneToneStats? = null,
        detectedFaces: Int = 0,
    ): EditorSceneAnalysis? {
        val saved = info.scene
        if (saved != null && saved.toneMeasured) {
            return EditorSceneAnalysis(
                inputs = saved.toSceneInputs(),
                source = SceneAnalysisSource.Capture,
                refinedWithPixels = true,
                exposureSec = readShotExposure(shot, developedExif).exposureSec,
            )
        }

        val dngMeta = if (shot.hasRaw) readDngSceneMetadata(shot.raw) else null
        val exposure = dngMeta?.exposure?.takeIf { it.exposureSec != null && it.iso != null }
            ?: readShotExposure(shot, developedExif)
        val expSec = exposure.exposureSec
        val iso = exposure.iso
        val ev100 = saved?.ev100
            ?: if (expSec != null && expSec > 0.0 && iso != null && iso > 0) {
                SceneStockAdvisor.computeEv100(
                    exposureNs = (expSec * 1_000_000_000.0).roundToLong().coerceAtLeast(1L),
                    iso = iso,
                    aperture = exposure.aperture ?: DEFAULT_APERTURE,
                )
            } else {
                null
            }

        if (ev100 == null && pixelTone == null) return null

        val ambientKelvin = saved?.ambientKelvin
            ?: dngMeta?.ambientKelvin
            ?: if (info.recipe.whiteBalance == WhiteBalance.Custom) info.recipe.temperature.roundToInt() else null
        val offPlanckianTint = saved?.offPlanckianTint ?: dngMeta?.offPlanckianTint ?: 0f
        val faceCount = saved?.faceCount ?: detectedFaces.coerceAtLeast(0)
        // Lab follows the light like As shot does; only a chosen white balance is locked.
        val wbLocked = saved?.wbLocked ?: (info.recipe.whiteBalance != WhiteBalance.AsShot && info.recipe.whiteBalance != WhiteBalance.Lab)
        val tone = pixelTone ?: SceneToneStats()

        val inputs = SceneInputs(
            ev100 = ev100 ?: 9.5f,
            ambientKelvin = ambientKelvin,
            offPlanckianTint = offPlanckianTint,
            kelvinJitter = saved?.kelvinJitter ?: 0f,
            faceCount = faceCount,
            focusDiopters = saved?.focusDiopters,
            dynamicRangeEv = tone.dynamicRangeEv,
            highlightFraction = tone.highlightFraction,
            shadowFraction = tone.shadowFraction,
            meanChroma = tone.meanChroma,
            wbLocked = wbLocked,
        )
        val source = when {
            saved != null -> SceneAnalysisSource.Capture
            shot.hasRaw -> SceneAnalysisSource.RawExif
            else -> SceneAnalysisSource.JpegExif
        }
        return EditorSceneAnalysis(
            inputs = inputs,
            source = source,
            refinedWithPixels = pixelTone != null,
            exposureSec = expSec,
        )
    }

    /** Downscales [bitmap] to <= 320 px, measures pre-film tone stats, and optionally counts faces. */
    fun analyzeBitmapToneAndFaces(bitmap: Bitmap, detectFaces: Boolean): Pair<SceneToneStats, Int> {
        val longSide = max(bitmap.width, bitmap.height)
        val scaled = if (longSide > ANALYSIS_MAX_SIDE) {
            val scale = ANALYSIS_MAX_SIDE.toFloat() / longSide.toFloat()
            val w = (bitmap.width * scale).roundToInt().coerceAtLeast(2)
            val h = (bitmap.height * scale).roundToInt().coerceAtLeast(2)
            bitmap.scale(w, h)
        } else {
            bitmap
        }
        return try {
            val w = scaled.width
            val h = scaled.height
            val pixels = IntArray(w * h)
            scaled.getPixels(pixels, 0, w, 0, 0, w, h)
            val tone = LumaAnalyzer.analyzeSceneArgbPixels(pixels)
            val faces = if (detectFaces) detectFacesInBitmap(scaled) else 0
            tone to faces
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    /** Decodes a companion `camera.jpg` off-main for pre-film tone and optional face detection. */
    fun analyzeCameraJpeg(file: File, detectFaces: Boolean): Pair<SceneToneStats, Int>? {
        if (file.length() <= 0L) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= ANALYSIS_MAX_SIDE) sample *= 2
        val decoded = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return null
        val oriented = decoded.orientFromExif(file)
        if (oriented !== decoded) decoded.recycle()
        return try {
            analyzeBitmapToneAndFaces(oriented, detectFaces)
        } finally {
            oriented.recycle()
        }
    }

    private fun detectFacesInBitmap(bitmap: Bitmap): Int = runCatching {
        // Android's FaceDetector requires RGB_565 and an even width.
        val evenW = bitmap.width and 1.inv()
        val h = bitmap.height
        if (evenW < 16 || h < 16) return@runCatching 0
        val cropped = if (evenW != bitmap.width) Bitmap.createBitmap(bitmap, 0, 0, evenW, h) else bitmap
        val rgb565 = if (cropped.config != Bitmap.Config.RGB_565) {
            cropped.copy(Bitmap.Config.RGB_565, false)
        } else {
            cropped
        }
        try {
            if (rgb565 == null) return@runCatching 0
            val faces = arrayOfNulls<FaceDetector.Face>(MAX_DETECTED_FACES)
            val found = FaceDetector(rgb565.width, rgb565.height, MAX_DETECTED_FACES).findFaces(rgb565, faces)
            var confident = 0
            for (i in 0 until found) {
                if ((faces[i]?.confidence() ?: 0f) >= FACE_CONFIDENCE_MIN) confident++
            }
            confident
        } finally {
            if (rgb565 != null && rgb565 !== cropped) rgb565.recycle()
            if (cropped !== bitmap) cropped.recycle()
        }
    }.getOrDefault(0)
}
