package app.silvr.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import app.silvr.capture.Shot
import app.silvr.capture.orientFromExif
import app.silvr.engine.EngineException
import app.silvr.engine.NegsCatalog
import app.silvr.engine.NegsEngine
import app.silvr.film.DisplayExposure
import app.silvr.film.DngFacts
import app.silvr.film.MAX_REFERENCE_ASPECT_MISMATCH
import app.silvr.film.PlacementResult
import app.silvr.film.Recipe
import app.silvr.film.WhiteBalance
import app.silvr.film.aspectMismatch
import app.silvr.film.fitReferenceSize
import app.silvr.film.meteredRawReferencePixels
import app.silvr.film.ratingForPlacement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Keeps negs busy for the editor, most urgent first: the latest preview (a slider drag only
 * ever renders its newest position), then stock thumbnails of this photo. Quick previews
 * render small while a control moves; when it settles, a sharper one at screen size.
 */
class EditorRenderer(
    private val engine: NegsEngine,
    private val catalog: NegsCatalog,
    private val shot: Shot,
) {
    private val dir: File by lazy { File(engine.scratch, "editor") }

    private fun scratchFile(name: String): File = File(dir.apply { mkdirs() }, name)

    /** [shot]'s RAW colour and size for a develop, read once per version of the file. */
    private fun rawFacts(): DngFacts? {
        val key = shot.raw.length() to shot.raw.lastModified()
        rawFactsCache?.let { (k, facts) -> if (k == key) return facts }
        return shot.rawFacts().also { rawFactsCache = key to it }
    }

    /**
     * The white balance [recipe] develops this shot with, so the Grey eyedropper corrects from
     * what is on screen. Lab is As shot with part of the light's cast put back, which looks like
     * a Custom develop at the film balance Lab tells negs about.
     */
    internal fun developedWhiteBalance(recipe: Recipe): NeutralWbState {
        if (recipe.whiteBalance != WhiteBalance.Lab) {
            return NeutralWbState(recipe.whiteBalance, recipe.temperature, recipe.wbTint)
        }
        val cast = recipe.labCast(catalog, rawFacts()?.color)
            ?: return NeutralWbState(WhiteBalance.AsShot, recipe.temperature, recipe.wbTint)
        return NeutralWbState(WhiteBalance.Custom, cast.film, 1f)
    }

    private data class Request(val recipe: Recipe, val quick: Boolean)

    private val pending = AtomicReference<Request?>(null)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val thumbQueue = ArrayDeque<String>()
    @Volatile private var thumbBase: Recipe? = null
    @Volatile private var loadedSourcePath: String? = null
    @Volatile private var loadedSourceGen: Long? = null
    @Volatile private var loadedSize: Pair<Int, Int>? = null
    @Volatile private var rawFactsCache: Pair<Pair<Long, Long>, DngFacts?>? = null

    var preview by mutableStateOf<ImageBitmap?>(null)
        private set
    /** The exact [Recipe] that produced [preview], updated atomically with it on Main. */
    var previewRecipe by mutableStateOf<Recipe?>(null)
        private set
    var rendering by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    /** Each stock's look on this photo, with the current exposure and colour. */
    val thumbnails = mutableStateMapOf<String, ImageBitmap>()

    /** Changes when the thumbnails went stale and should be asked for again. */
    var thumbGeneration by mutableIntStateOf(0)
        private set

    fun start(scope: CoroutineScope, dispatcher: CoroutineDispatcher = Dispatchers.IO): Job =
        scope.launch(dispatcher) {
            clearScratch(dir)
            while (isActive) {
                val request = pending.getAndSet(null)
                if (request != null) {
                    renderPreview(request)
                    continue
                }
                val film = synchronized(thumbQueue) { thumbQueue.removeLastOrNull() }
                if (film != null) {
                    renderThumbnail(film)
                    continue
                }
                wake.receive()
            }
        }

    fun request(recipe: Recipe, quick: Boolean) {
        pending.set(Request(recipe, quick))
        rendering = true
        wake.trySend(Unit)
    }

    /**
     * Thumbnails follow the look of [recipe] except its film, paper, per-film development time, and
     * framing (aspect, border, straighten, zoom); when anything that shows in them changes, the old
     * ones are dropped.
     */
    fun setThumbnailLook(recipe: Recipe) {
        val look = thumbnailLookKey(recipe)
        if (look == thumbBase) return
        val first = thumbBase == null
        thumbBase = look
        if (!first) {
            synchronized(thumbQueue) { thumbQueue.clear() }
            thumbnails.clear()
            thumbGeneration++
        }
    }

    /** Asks for [film]'s thumbnail; the newest request renders first (it's the one on screen). */
    fun thumbnail(film: String) {
        if (thumbnails.containsKey(film)) return
        synchronized(thumbQueue) {
            thumbQueue.remove(film)
            thumbQueue.addLast(film)
        }
        wake.trySend(Unit)
    }

    /**
     * [block] under the engine's lock, and once more after restarting the engine if it failed. With
     * [retryAnswers] false, only when the engine stopped: an error it answered with (auto exposure's
     * "too few midtones") comes straight back, without a restart that would give the same answer.
     */
    private suspend fun <T> withEngineRetry(retryAnswers: Boolean = true, block: suspend () -> T): T = engine.session.withLock {
        try {
            block()
        } catch (e: EngineException) {
            if (!retryAnswers && !e.stopped) throw e
            Log.w(TAG, "film engine failed, restarting and retrying", e)
            engine.stop()
            block()
        }
    }

    /** The camera's own JPEG at screen size, for hold-to-compare. */
    fun cameraImage(): ImageBitmap? {
        val file = shot.cameraJpeg.takeIf { it.length() > 0 } ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 1600) sample *= 2
        val bitmap = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val oriented = bitmap.orientFromExif(file)
        if (oriented !== bitmap) bitmap.recycle()
        return oriented.asImageBitmap()
    }

    /**
     * The RAW without film, for hold-to-compare on shots with no camera JPEG (RAW HDR). negs'
     * original is linear light with only the sRGB transfer, so it gets the exposure the film
     * render gets, white balance included, with the highlights rolled off.
     */
    suspend fun rawImage(recipe: Recipe): ImageBitmap? = withContext(Dispatchers.IO) {
        val raw = shot.raw.takeIf { it.length() > 0 } ?: return@withContext null
        val file = scratchFile("original-${tempSeq.incrementAndGet()}.rgba")
        try {
            val info = shot.read()
            val rawGainEv = info?.rawGainEv ?: 0f
            val baselineEv = shot.rawBaselineExposureEv(info)
            val ev = recipe.rating + Recipe.rawBaselineEv(
                raw = true,
                baselineExposureEv = baselineEv,
                rawGainEv = rawGainEv,
            )
            val params = recipe.params(
                catalog,
                raw = true,
                rawGainEv = rawGainEv,
                baselineExposureEv = baselineEv,
                rawFacts = rawFacts(),
            )
            val (w, h) = withEngineRetry { engine.original(raw, params, file) }
            val bytes = file.readBytes()
            require(bytes.size >= w * h * 4) { "Original is ${bytes.size} bytes, expected ${w * h * 4}" }
            DisplayExposure.apply(bytes, w * h, DisplayExposure.lut(ev))
            createBitmap(w, h)
                .apply { copyPixelsFromBuffer(ByteBuffer.wrap(bytes, 0, w * h * 4)) }
                .asImageBitmap()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "RAW reference failed", e)
            null
        } finally {
            file.delete()
        }
    }

    private suspend fun renderPreview(request: Request) {
        val file = scratchFile("preview-${tempSeq.incrementAndGet()}.rgba")
        try {
            val recipe = request.recipe
            val source = shot.input(recipe) ?: error("Shot ${shot.id} has no image")
            val sourceGen = NegsEngine.generation(source)
            val info = shot.read()
            val raw = source == shot.raw
            val params = recipe.params(
                catalog,
                raw = raw,
                rawGainEv = info?.rawGainEv ?: 0f,
                baselineExposureEv = if (raw) shot.rawBaselineExposureEv(info) else 0f,
                rawFacts = if (raw) rawFacts() else null,
            )
            val rendered = withEngineRetry {
                engine.render(
                    source, recipe.film, recipe.paperOrDefault(catalog), params,
                    preview = file, limitPreview = true,
                    interactiveScale = if (request.quick) QUICK_SCALE else SCREEN_SCALE,
                    sourceGeneration = sourceGen,
                ).also { r ->
                    loadedSourcePath = source.absolutePath
                    loadedSourceGen = sourceGen
                    loadedSize = (r.outputWidth.takeIf { it > 0 } ?: r.width) to
                        (r.outputHeight.takeIf { it > 0 } ?: r.height)
                }
            }
            val image = NegsEngine.readPreview(file, rendered.width, rendered.height).asImageBitmap()
            Log.i(TAG, "${if (request.quick) "quick" else "screen"} preview ${rendered.width}×${rendered.height}: engine ${rendered.elapsedMs.toInt()} ms")
            withContext(Dispatchers.Main) {
                preview = image
                previewRecipe = recipe
                error = null
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            withContext(Dispatchers.Main) { error = e.message ?: e.javaClass.simpleName }
        } finally {
            file.delete()
            withContext(NonCancellable + Dispatchers.Main) {
                if (pending.get() == null) rendering = false
            }
        }
    }

    /**
     * Solves highlight-safe automatic exposure for [recipe] against the camera's brightness
     * reference (preferring the camera's own JPEG when present and matching aspect, falling
     * back to the DNG's embedded preview via `brightness_reference`, or synthesizing a metered
     * unrated RAW reference via `engine.original` + [DisplayExposure] on RAW-only shots).
     */
    suspend fun placeAutoExposure(recipe: Recipe): Result<PlacementResult> = withContext(Dispatchers.IO) {
        val n = tempSeq.incrementAndGet()
        val refFile = scratchFile("brightness_ref-$n.png")
        val warmFile = scratchFile("auto_warm-$n.rgba")
        try {
            val source = shot.input(recipe) ?: return@withContext Result.failure(IllegalStateException("This photo has no image"))
            val raw = source == shot.raw
            val info = shot.read()
            val rawGainEv = info?.rawGainEv ?: 0f
            val baselineEv = if (raw) shot.rawBaselineExposureEv(info) else 0f
            val params = recipe.params(
                catalog,
                raw = raw,
                rawGainEv = rawGainEv,
                baselineExposureEv = baselineEv,
                rawFacts = if (raw) rawFacts() else null,
            )
            val sourceGen = NegsEngine.generation(source)
            val paper = recipe.paperOrDefault(catalog)

            var size = loadedSize?.takeIf {
                loadedSourcePath == source.absolutePath && loadedSourceGen == sourceGen
            }
            if (size == null) {
                size = withEngineRetry {
                    val warm = engine.render(
                        source, recipe.film, paper, params,
                        preview = warmFile, limitPreview = true,
                        interactiveScale = QUICK_SCALE, sourceGeneration = sourceGen,
                    )
                    ((warm.outputWidth.takeIf { it > 0 } ?: warm.width) to
                        (warm.outputHeight.takeIf { it > 0 } ?: warm.height)).also {
                        loadedSourcePath = source.absolutePath
                        loadedSourceGen = sourceGen
                        loadedSize = it
                    }
                }
            }

            // Prepare any companion JPEG brightness reference outside the engine mutex so CPU
            // decode/orientation/PNG encoding doesn't stall background photo development.
            val hasCameraPng = writeCameraReferencePng(refFile, size.first, size.second)

            val placed = withEngineRetry(retryAnswers = false) {
                val hasRefPng = hasCameraPng || run {
                    if (!raw) {
                        false
                    } else {
                        val extracted = engine.brightnessReference(source, refFile, size.first, size.second)
                        if (extracted.usable) {
                            true
                        } else if (writeRawMeteredReferencePng(
                                source = source,
                                params = params,
                                outPng = refFile,
                                expectedWidth = size.first,
                                expectedHeight = size.second,
                                baselineExposureEv = baselineEv,
                                rawGainEv = rawGainEv,
                            )
                        ) {
                            true
                        } else {
                            throw IllegalStateException(extracted.reason ?: "No camera preview inside this RAW for Auto exposure")
                        }
                    }
                }
                if (!hasRefPng) {
                    throw IllegalStateException("No camera brightness reference for this shot")
                }

                // The engine holds one photograph, and placing exposure needs this one, loaded with
                // these settings. The reference above, the comparison image and the film previews may
                // each have replaced it since, and a retry starts an engine with none: load it again
                // here, in the same lock as the placement (nothing is decoded when it's still there).
                engine.render(
                    source, recipe.film, paper, params,
                    preview = warmFile, limitPreview = true,
                    interactiveScale = QUICK_SCALE, sourceGeneration = sourceGen,
                )
                engine.placeExposure(source, sourceGen, recipe.film, paper, params, refFile)
            }

            val rating = ratingForPlacement(placed.exposureEv, currentRating = recipe.rating)
            Result.success(PlacementResult(rating, placed.exposureEv, placed.highlightLimited, placed.elapsedMs))
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Auto exposure failed", e)
            Result.failure(e)
        } finally {
            refFile.delete()
            warmFile.delete()
        }
    }

    private fun writeCameraReferencePng(file: File, expectedWidth: Int, expectedHeight: Int): Boolean {
        val jpeg = shot.cameraJpeg.takeIf { it.length() > 0 } ?: return false
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(jpeg.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 1024) sample *= 2
        val decoded = BitmapFactory.decodeFile(jpeg.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return false
        val oriented = decoded.orientFromExif(jpeg)
        if (oriented !== decoded) decoded.recycle()
        val (targetW, targetH) = fitReferenceSize(oriented.width, oriented.height, maxSide = 1024)
        val scaled = if (oriented.width != targetW || oriented.height != targetH) {
            oriented.scale(targetW, targetH).also { oriented.recycle() }
        } else {
            oriented
        }
        return try {
            if (aspectMismatch(expectedWidth, expectedHeight, scaled.width, scaled.height) > MAX_REFERENCE_ASPECT_MISMATCH) return false
            file.outputStream().use { out -> scaled.compress(Bitmap.CompressFormat.PNG, 100, out) }
            true
        } finally {
            scaled.recycle()
        }
    }

    /**
     * Synthesizes a 512 px camera brightness reference PNG for RAW-only shots (RAW HDR) that
     * have neither a companion `camera.jpg` nor an embedded DNG preview, using the same metered
     * linear-RAW + shoulder roll-off path as [rawImage] at `rating = 0 EV`.
     */
    private suspend fun writeRawMeteredReferencePng(
        source: File,
        params: org.json.JSONObject,
        outPng: File,
        expectedWidth: Int,
        expectedHeight: Int,
        baselineExposureEv: Float,
        rawGainEv: Float,
    ): Boolean {
        val origFile = scratchFile("auto_orig-${tempSeq.incrementAndGet()}.rgba")
        return try {
            val (ow, oh) = engine.original(source, params, origFile)
            if (ow <= 0 || oh <= 0) return false
            if (aspectMismatch(expectedWidth, expectedHeight, ow, oh) > MAX_REFERENCE_ASPECT_MISMATCH) return false
            val bytes = origFile.readBytes()
            if (bytes.size < ow * oh * 4) return false
            val pixels = meteredRawReferencePixels(
                rgba = bytes,
                pixelCount = ow * oh,
                baselineExposureEv = baselineExposureEv,
                rawGainEv = rawGainEv,
            )
            val full = Bitmap.createBitmap(pixels, ow, oh, Bitmap.Config.ARGB_8888)
            val (targetW, targetH) = fitReferenceSize(ow, oh, maxSide = 512)
            val scaled = if (full.width != targetW || full.height != targetH) {
                full.scale(targetW, targetH).also {
                    if (it !== full) full.recycle()
                }
            } else {
                full
            }
            try {
                outPng.outputStream().use { out -> scaled.compress(Bitmap.CompressFormat.PNG, 100, out) }
                outPng.exists() && outPng.length() > 0L
            } finally {
                scaled.recycle()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "RAW metered reference synthesis failed", e)
            false
        } finally {
            origFile.delete()
        }
    }

    private suspend fun renderThumbnail(film: String) {
        val base = thumbBase ?: return
        val recipe = base.copy(film = film, paper = null)
        val source = shot.input(recipe) ?: return
        val file = scratchFile("thumb-${tempSeq.incrementAndGet()}.rgba")
        try {
            val info = shot.read()
            val raw = source == shot.raw
            val (w, h) = withEngineRetry {
                engine.thumbnail(
                    source, film, recipe.paperOrDefault(catalog), THUMB_LONG_SIDE, file,
                    recipe.params(
                        catalog,
                        raw = raw,
                        rawGainEv = info?.rawGainEv ?: 0f,
                        baselineExposureEv = if (raw) shot.rawBaselineExposureEv(info) else 0f,
                        rawFacts = if (raw) rawFacts() else null,
                    ),
                )
            }
            val image = NegsEngine.readPreview(file, w, h).asImageBitmap()
            withContext(Dispatchers.Main) { if (thumbBase == base) thumbnails[film] = image }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            // A stock that fails to render keeps its placeholder.
        } finally {
            file.delete()
        }
    }

    internal companion object {
        private const val TAG = "EditorRenderer"

        /** While a control moves: a fifth of the 12 MP working size, about 600×800. */
        private const val QUICK_SCALE = 0.2f
        /** At rest: half the working size, about 1500×2000, sharp on a phone screen. */
        private const val SCREEN_SCALE = 0.5f
        private const val THUMB_LONG_SIDE = 240
        private val tempSeq = AtomicInteger(0)

        /**
         * Strips fields that do not affect stock thumbnails (film, paper, per-film B&W dev time,
         * and crop/framing geometry) so tilt/crop edits reuse cached thumbnails and a custom B&W
         * development time never leaks onto another stock's thumbnail.
         */
        internal fun thumbnailLookKey(recipe: Recipe): Recipe = recipe.copy(
            film = "",
            paper = null,
            developmentTime = null,
            aspect = app.silvr.settings.Aspect.FourThree,
            border = app.silvr.film.Border.None,
            straighten = 0f,
            zoom = 1f,
        )

        /**
         * Removes leftover per-render scratch files in [dir] (for example `.rgba` files written by
         * the engine after a cancelled render's cleanup already ran) and ensures [dir] exists.
         */
        internal fun clearScratch(dir: File) {
            dir.mkdirs()
            dir.listFiles()?.forEach { file ->
                runCatching { file.deleteRecursively() }
            }
        }
    }
}
