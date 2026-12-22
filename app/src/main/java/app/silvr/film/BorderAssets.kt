package app.silvr.film

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import app.silvr.settings.Aspect
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import kotlin.math.max
import kotlin.math.roundToInt

/** Bundled 35mm film border formats matching negs' `borders/35mm` asset folders. */
enum class StripFormat(val folder: String, val lengthMm: Float, val gateLandscape: Boolean) {
    Full("full", 8f * 4.75f, true),
    Half("half", 4f * 4.75f, false),
}

data class NormalizedRect(val x: Float, val y: Float, val width: Float, val height: Float)

data class Film35Layout(
    val canvasRatio: Float,
    val gate: NormalizedRect,
)

data class BorderTexture(
    val key: String,
    val image: ImageBitmap,
    val turned: Boolean,
)

/**
 * Resolves and loads negs' bundled border scans (`negs/borders/film.png` and
 * `negs/borders/35mm/{full|half}/...`) for on-screen editor previews matching export geometry.
 */
object BorderAssets {
    const val FILM_WIDTH_MM = 35f
    private const val MAX_PREVIEW_LONG_SIDE = 1280
    val DEFAULT_WINDOW = NormalizedRect(0.026316f, 0.157143f, 0.947368f, 0.685714f)

    private val cache = LruCache<String, BorderTexture>(6)

    fun stripFormatFor(aspect: Aspect): StripFormat? = when (aspect) {
        Aspect.ThreeTwo -> StripFormat.Full
        Aspect.FourThree -> StripFormat.Half
        Aspect.FiveFour, Aspect.Square -> null
    }

    /** Ordered asset paths inside APK assets (`""` when [border] uses no texture). */
    fun assetCandidates(border: Border, aspect: Aspect, filmId: String): List<String> = when (border) {
        Border.Film -> listOf("negs/borders/film.png")
        Border.Film35 -> {
            val fmt = stripFormatFor(aspect) ?: return emptyList()
            listOf(
                "negs/borders/35mm/${fmt.folder}/$filmId.png",
                "negs/borders/35mm/${fmt.folder}/generic.png",
            )
        }
        Border.None, Border.White, Border.Keyline -> emptyList()
    }

    /**
     * Whether negs turns the horizontal border asset 270° clockwise to wrap a photo of
     * [aspect] and orientation [photoPortrait].
     */
    fun shouldTurn(border: Border, aspect: Aspect, photoPortrait: Boolean): Boolean = when (border) {
        Border.Film -> photoPortrait
        Border.Film35 -> {
            val fmt = stripFormatFor(aspect) ?: return false
            fmt.gateLandscape == photoPortrait
        }
        Border.None, Border.White, Border.Keyline -> false
    }

    /** Computes the outer 35mm strip aspect ratio and normalized inner gate window. */
    fun film35Layout(
        aspect: Aspect,
        photoPortrait: Boolean,
        window: NormalizedRect = DEFAULT_WINDOW,
    ): Film35Layout? {
        val fmt = stripFormatFor(aspect) ?: return null
        val turned = shouldTurn(Border.Film35, aspect, photoPortrait)
        return if (!turned) {
            Film35Layout(
                canvasRatio = fmt.lengthMm / FILM_WIDTH_MM,
                gate = window,
            )
        } else {
            // 270° clockwise rotation maps strip (u, v) -> (v, 1 - u) to match negs' Renderer.
            Film35Layout(
                canvasRatio = FILM_WIDTH_MM / fmt.lengthMm,
                gate = NormalizedRect(
                    x = window.y,
                    y = 1f - window.x - window.width,
                    width = window.height,
                    height = window.width,
                ),
            )
        }
    }

    /** Parses `borders/35mm/frames.json` window coordinates for [format], falling back cleanly. */
    fun parseWindow(jsonText: String?, format: StripFormat): NormalizedRect {
        if (jsonText.isNullOrBlank()) return DEFAULT_WINDOW
        return runCatching {
            val arr = JSONObject(jsonText).getJSONObject(format.folder).getJSONArray("window")
            NormalizedRect(
                x = arr.getDouble(0).toFloat(),
                y = arr.getDouble(1).toFloat(),
                width = arr.getDouble(2).toFloat(),
                height = arr.getDouble(3).toFloat(),
            )
        }.getOrDefault(DEFAULT_WINDOW)
    }

    /** Loads and caches the preview texture matching [border], [aspect], [filmId], and orientation. */
    fun load(context: Context, border: Border, aspect: Aspect, filmId: String, photoPortrait: Boolean): BorderTexture? {
        val candidates = assetCandidates(border, aspect, filmId)
        if (candidates.isEmpty()) return null
        val turned = shouldTurn(border, aspect, photoPortrait)
        for (path in candidates) {
            val key = "$path|$turned"
            cache.get(key)?.let { return it }
            val decoded = decodeAsset(context, path, turned)
            if (decoded != null) {
                val entry = BorderTexture(key = key, image = decoded.asImageBitmap(), turned = turned)
                cache.put(key, entry)
                return entry
            }
        }
        return null
    }

    private fun openAssetOrUnpacked(context: Context, assetPath: String): InputStream? =
        runCatching { context.assets.open(assetPath) }.getOrNull()
            ?: File(context.filesDir, "negs-data/${assetPath.removePrefix("negs/")}")
                .takeIf { it.isFile }
                ?.let { runCatching { it.inputStream() }.getOrNull() }

    private fun decodeAsset(context: Context, assetPath: String, turn270: Boolean): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        openAssetOrUnpacked(context, assetPath)?.use { BitmapFactory.decodeStream(it, null, bounds) } ?: return null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_PREVIEW_LONG_SIDE) sample *= 2
        val raw = openAssetOrUnpacked(context, assetPath)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        if (!turn270) return raw
        val matrix = Matrix().apply { postRotate(270f) }
        Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true).also {
            if (it !== raw) raw.recycle()
        }
    }.getOrNull()

    /** Returns nine-patch corner slice fraction matching negs' `film_geometry` (2.5% of short edge). */
    fun filmNinePatchPadFraction(): Float = 0.025f

    /** Computes [left, midStart, midEnd, end] pixel split coordinates for one axis of a nine-patch overlay. */
    fun ninePatchAxisSplits(dstLen: Int, dstShort: Int, texLen: Int, texShort: Int): Pair<IntArray, IntArray> {
        val padFrac = filmNinePatchPadFraction()
        val dstPad = (dstShort * padFrac).roundToInt().coerceAtLeast(2).coerceAtMost((dstLen - 1) / 2)
        val srcPad = (texShort * padFrac).roundToInt().coerceAtLeast(2).coerceAtMost((texLen - 1) / 2)
        val dstSplits = intArrayOf(0, dstPad, (dstLen - dstPad).coerceAtLeast(dstPad), dstLen)
        val srcSplits = intArrayOf(0, srcPad, (texLen - srcPad).coerceAtLeast(srcPad), texLen)
        return dstSplits to srcSplits
    }
}
