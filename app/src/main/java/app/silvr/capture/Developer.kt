package app.silvr.capture

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import android.util.Log
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import app.silvr.camera.LongExposure
import app.silvr.engine.NegsCatalog
import app.silvr.engine.NegsEngine
import app.silvr.film.Recipe
import app.silvr.settings.Aspect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Develops shots with negs' film engine, one at a time in the background, so the shutter
 * never waits: render at the working size (12 MP), save the full-quality JPEG cropped to
 * the shot's frame, and put it in the gallery. The result and any error are written back
 * to the shot, so a failed shot can be developed again later.
 */
class Developer(
    private val engine: NegsEngine,
    private val store: PhotoStore,
    /** The latest RAW HDR burst's frames as captured, kept until the next, so a merge can be replayed. */
    private val lastBurst: File,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<Job>(Channel.UNLIMITED)
    private val catalogLock = Mutex()
    private var catalog: NegsCatalog? = null

    /** Output gamut and ICC profile embedded when saving JPEGs ("sRGB" or "Display P3"). */
    @Volatile
    var exportColorSpace: app.silvr.settings.ExportColorSpace = app.silvr.settings.ExportColorSpace.Srgb

    private class Job(val shot: Shot, val keepOriginal: Boolean, val onDone: (Uri?) -> Unit)

    /**
     * RAW HDR merges started while their burst is still being taken, by shot id. One at a time: a
     * prepared burst holds its buffers for only the active shot, and bursts shot faster than they
     * develop queue exposure metadata for their turn.
     */
    private val tracker = BurstTracker(engine)

    private val _pending = MutableStateFlow(0)
    /** Work that needs the engine: shots waiting to be developed or saved, and the warm-up. */
    val pending: StateFlow<Int> = _pending.asStateFlow()

    data class BatchProgress(val done: Int, val total: Int)

    private val _batch = MutableStateFlow<BatchProgress?>(null)
    val batch: StateFlow<BatchProgress?> = _batch.asStateFlow()

    private val _completed = MutableSharedFlow<String>(extraBufferCapacity = 64)
    /** Emits each shot's id as soon as its developed photo is published to the gallery. */
    val completed: SharedFlow<String> = _completed.asSharedFlow()

    init {
        scope.launch {
            for (job in queue) {
                val uri = try {
                    develop(job.shot, job.keepOriginal)
                } catch (e: CancellationException) {
                    _pending.update { (it - 1).coerceAtLeast(0) }
                    throw e
                } catch (t: Throwable) {
                    Log.w(TAG, "develop ${job.shot.id} failed", t)
                    tracker.cancel(job.shot.id)
                    job.shot.update { it.copy(error = t.message ?: t.javaClass.simpleName) }
                    null
                }
                _pending.update { (it - 1).coerceAtLeast(0) }
                withContext(Dispatchers.Main) { job.onDone(uri) }
            }
        }
    }

    fun develop(shot: Shot, keepOriginal: Boolean = false, onDone: (Uri?) -> Unit = {}) {
        _pending.update { it + 1 }
        queue.trySend(Job(shot, keepOriginal, onDone))
    }

    /** Queues [shots] onto the process-scoped develop queue and tracks combined progress in [batch]. */
    fun developBatch(shots: List<Shot>, keepOriginal: Boolean = false) {
        if (shots.isEmpty()) return
        _batch.update { cur -> BatchProgress(cur?.done ?: 0, (cur?.total ?: 0) + shots.size) }
        for (shot in shots) {
            develop(shot, keepOriginal) { _ ->
                _batch.update { cur ->
                    if (cur == null || cur.done + 1 >= cur.total) null else cur.copy(done = cur.done + 1)
                }
            }
        }
    }

    /**
     * A RAW HDR frame of [shot] has been written: the first (the shot's raw.dng) starts its merge,
     * the others join it, each read and aligned while the camera takes the next. [timeNs] and
     * [iso]: the exposure the camera was set to for it (the DNGs' tags don't tell brackets apart).
     * [longExposure]: the burst is a handheld long exposure ([LongExposure]).
     */
    fun burstFrame(shot: Shot, frame: File, timeNs: Long, iso: Int, longExposure: Boolean = false) =
        tracker.onFrame(shot, frame, timeNs, iso, longExposure)

    /** [shot]'s burst stopped short: whatever was started for it is dropped. */
    fun burstFailed(shot: Shot) = tracker.cancel(shot.id)

    /**
     * Times the film chain on [shot] with each GPU work-group cap in [caps] (0: the GPU's own
     * limit), round-robin over [rounds] so the phone warming up weighs on every cap alike. Each
     * turn restarts the engine with its cap and renders once, timing negs' film chain without the
     * decode (a second render of the same settings only comes back from negs' cache). With
     * [profile], negs also logs each GPU stage's time. Logged as "bench …"; the engine is back
     * to its defaults after. Started from adb only (MainActivity).
     */
    fun benchmark(shot: Shot, caps: List<Int>, rounds: Int, profile: Boolean = false) {
        scope.launch {
            runCatching {
                val info = shot.read() ?: return@launch
                val recipe = info.recipe
                val source = shot.input(recipe) ?: return@launch
                val catalog = catalog()
                val paper = recipe.paperOrDefault(catalog)
                val params = recipe.params(
                    catalog,
                    raw = source == shot.raw,
                    rawGainEv = info.rawGainEv,
                    baselineExposureEv = shot.rawBaselineExposureEv(info),
                    rawFacts = if (source == shot.raw) shot.rawFacts() else null,
                )
                val times = caps.associateWith { mutableListOf<Int>() }
                Log.i(TAG, "bench ${shot.id}: caps $caps, $rounds rounds")
                engine.session.withLock {
                    try {
                        repeat(rounds) { round ->
                            for (cap in caps) {
                                engine.stop()
                                engine.workgroupCap = cap.takeIf { it > 0 }
                                engine.profile = profile
                                val timed = engine.render(source, recipe.film, paper, params, preview = DISCARD, limitPreview = false)
                                times.getValue(cap) += timed.processMs.roundToInt()
                                Log.i(TAG, "bench round ${round + 1}, cap ${if (cap > 0) cap else "none"}: film chain ${timed.processMs.roundToInt()} ms")
                            }
                        }
                    } finally {
                        engine.stop()
                        engine.workgroupCap = null
                        engine.profile = false
                    }
                }
                Log.i(TAG, "bench done: " + times.entries.joinToString { (cap, t) -> "cap ${if (cap > 0) cap else "none"}: median ${t.sorted()[t.size / 2]} ms of $t" })
            }.onFailure { Log.w(TAG, "bench failed", it) }
        }
    }

    /**
     * Starts the engine, reads the catalog and readies the GPU ahead of the first shot, if
     * [wanted] still holds after a short wait (nobody left the app in the meantime). The warm-up
     * counts as [pending], so the engine isn't stopped under it.
     */
    fun warmUp(wanted: () -> Boolean = { true }) {
        scope.launch {
            runCatching {
                // After the viewfinder's own first requests (its film LUT) have had their turn.
                delay(WARM_UP_DELAY_MS)
                if (!wanted()) return@launch
                _pending.update { it + 1 }
                try {
                    warmGpu(catalog())
                } finally {
                    _pending.update { it - 1 }
                }
            }.onFailure { Log.w(TAG, "warm-up failed", it) }
        }
    }

    /**
     * One small render through the whole film chain, so the first develop after the app starts
     * doesn't also create the GPU device and its compute pipelines (the engine keeps both): on
     * the POCO that develop's render took about 1.7 s longer than the next one.
     */
    private suspend fun warmGpu(catalog: NegsCatalog) {
        val image = File(engine.scratch, "warm-up.jpg")
        if (image.length() == 0L) {
            // A plain gradient: any picture runs the same stages.
            val bitmap = createBitmap(WARM_UP_WIDTH, WARM_UP_HEIGHT)
            try {
                Canvas(bitmap).drawPaint(
                    Paint().apply {
                        shader = LinearGradient(0f, 0f, WARM_UP_WIDTH.toFloat(), WARM_UP_HEIGHT.toFloat(), Color.DKGRAY, Color.LTGRAY, Shader.TileMode.CLAMP)
                    },
                )
                image.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            } finally {
                bitmap.recycle()
            }
        }
        val film = WARM_UP_FILM.takeIf { it in catalog.profiles } ?: catalog.profiles.values.first { !it.paper }.id
        val recipe = Recipe(film)
        val started = System.nanoTime()
        engine.session.withLock {
            engine.render(
                image,
                film,
                recipe.paperOrDefault(catalog),
                recipe.params(catalog, raw = false, outputColorSpace = exportColorSpace.negs),
                preview = DISCARD,
                limitPreview = false,
            )
        }
        Log.i(TAG, "GPU ready in ${(System.nanoTime() - started) / 1_000_000} ms")
    }

    suspend fun catalog(): NegsCatalog = catalogLock.withLock {
        catalog ?: NegsCatalog(engine.catalog(), engine.dataDir).also { catalog = it }
    }

    private suspend fun develop(shot: Shot, keepOriginal: Boolean): Uri? {
        val started = System.nanoTime()
        var info = shot.read() ?: error("Shot ${shot.id} has no settings")
        val catalog = catalog()
        // A new photo's gallery entry is made in parallel with merge/render.
        val reserving = if (info.developed == null) scope.async { store.reserve(shot, info.takenAt) } else null

        // RAW HDR: `merging` holds from here until the merge and the burst's archiving are done, so
        // back-to-back bursts don't hold two merges in RAM. Every way out of develop ends it.
        val (session, exposures) = tracker.beginMerge(shot.id)
        var mergeEnded = false
        fun endMerge() {
            if (!mergeEnded) {
                mergeEnded = true
                tracker.endMerge()
            }
        }
        val nativeStreamJob = tracker.consumeNativeStreamJob(shot.id)
        val brackets = info.brackets.map { File(shot.dir, it) }.filter { it.exists() }
        // A handheld long exposure's frames: negs adds them up, or, without negs, the first stays alone.
        val longExposure = LongExposure.isLongExposure(info.brackets)
        // The last burst keeps only a long exposure's first frames (100 MB, not 400).
        val keptBrackets = if (longExposure) LongExposure.KEPT_FRAMES - 1 else brackets.size
        val useNativeMerge = brackets.isNotEmpty() && shot.hasRaw && engine.available && session == null
        var nativeMergeTried = false
        val recipeInitial = info.recipe
        val targetColorSpace = exportColorSpace.negs
        val output = File(engine.scratch, "${shot.id}.jpg")
        var published = false

        try {
            if (info.brackets.isEmpty()) {
                // The merge is recorded in shot.json: the frame negs kept as captured is no use now.
                shot.unmergedRaw.delete()
                unmergedBackupTemp(shot).delete()
            } else if (restoreUnmergedReference(shot)) {
                // An earlier merge of this shot stopped (the app died, or it failed) after negs had
                // replaced raw.dng: merge from the frame as captured, never the merge again.
                Log.i(TAG, "${shot.id}: put back the unmerged reference an unfinished merge left")
            }
            // Inside the guard, so a shot with nothing to develop still ends the merge and drops its gallery entry.
            val sourceInitial = shot.input(recipeInitial) ?: error("Shot ${shot.id} has no image")
            var mergedHdr = false
            var mergedReportText: String? = null

            if (!useNativeMerge) {
                if (info.brackets.isNotEmpty()) {
                    // The Kotlin merge holds every frame (42 MB each) and would freeze or drop
                    // whatever moved: a long exposure keeps its first frame, sharp, at the meter.
                    val kotlinMerge = brackets.isNotEmpty() && shot.hasRaw && !longExposure
                    if (kotlinMerge) {
                        runCatching { backupUnmergedReference(shot) }
                            .onFailure { Log.w(TAG, "${shot.id}: couldn't back up unmerged reference before fallback merge", it) }
                    }
                    if (longExposure) Log.w(TAG, "${shot.id}: negs isn't merging; the long exposure keeps its first frame")
                    val report = if (kotlinMerge) {
                        val merge = session?.takeIf { it.size == brackets.size }
                            ?: createFallbackMergeSession(shot.raw, brackets, exposures).also { session?.cancel() }
                        merge.finish()
                    } else {
                        session?.cancel()
                        null
                    }
                    mergedHdr = report != null
                    info = info.copy(brackets = emptyList(), rawGainEv = report?.gainEv ?: info.rawGainEv)
                    shot.update { it.copy(brackets = info.brackets, rawGainEv = info.rawGainEv) }
                    val capturedRef = shot.unmergedRaw.takeIf { it.isFile && it.length() > 0L }
                    if (shot.hasRaw) {
                        keepBurst(
                            lastBurst, shot, brackets, report,
                            reportText = report?.text ?: if (longExposure) LONG_EXPOSURE_UNMERGED else null,
                            capturedReference = capturedRef,
                            keep = keptBrackets,
                        )
                    } else {
                        brackets.forEach { it.delete() }
                    }
                    shot.unmergedRaw.delete()
                    unmergedBackupTemp(shot).delete()
                } else {
                    session?.cancel()
                }
                endMerge()
            } else {
                nativeStreamJob?.join()
            }

            var currentInfo = info
            var baselineEv = 0f
            var prepared = 0L
            var rendered: app.silvr.engine.Rendered? = null
            var renderedAt = 0L
            var usedSource = sourceInitial

            /** Renders [input] with the shot's recipe and saves the cropped JPEG to [output]. Under the engine session. */
            suspend fun renderAndSave(input: File) {
                val recipe = currentInfo.recipe
                val paper = recipe.paperOrDefault(catalog)
                val isRaw = input == shot.raw
                val params = recipe.params(
                    catalog,
                    raw = isRaw,
                    rawGainEv = if (isRaw) currentInfo.rawGainEv else 0f,
                    baselineExposureEv = if (isRaw) baselineEv + currentInfo.sensorGainEv else 0f,
                    outputColorSpace = targetColorSpace,
                    rawFacts = if (isRaw) shot.rawFacts() else null,
                )
                val r = engine.render(input, recipe.film, paper, params, preview = DISCARD, limitPreview = false)
                renderedAt = System.nanoTime()
                val description = describe(catalog, recipe, paper)
                engine.save(
                    r.id, output,
                    jpegQuality = OUTPUT_JPEG_QUALITY,
                    crop = frameCrop(r.outputWidth, r.outputHeight, recipe.aspect, recipe.straighten, recipe.zoomCrop(isRaw)),
                    border = recipe.border.negs,
                    colorSpace = targetColorSpace,
                    imageDescription = PhotoStore.asciiExifDescription(description),
                    software = PhotoStore.EXIF_SOFTWARE,
                )
                rendered = r
            }

            /** negs' merge, tried once. Under the engine session, so the merged RAW it pre-decodes stays for the render. */
            suspend fun mergeNatively() {
                nativeMergeTried = true
                try {
                    val refExp = exposures?.get(shot.raw.name)
                    val asked = brackets.map { b ->
                        val e = exposures?.get(b.name)
                        if (refExp != null && e != null) (e.product / refExp.product).toFloat() else null
                    }
                    // negs writes the reference as captured to shot.unmergedRaw before it replaces
                    // raw.dng with the merge; it stays there until the merge is recorded.
                    val rawBefore = fileSignature(shot.raw)
                    // The reference frame's white balance and matrices: the merge keeps them.
                    val wbJson = recipeInitial.rawWhiteBalance(catalog, shot.rawFacts()?.color)
                    val lensJson = Recipe.lensCorrection()
                    try {
                        val merged = engine.mergeFinish(
                            shotId = shot.id,
                            reference = shot.raw,
                            others = brackets,
                            asked = asked,
                            backupReference = shot.unmergedRaw,
                            rawWhiteBalance = wbJson,
                            lensCorrection = lensJson,
                            predecode = !recipeInitial.fromCameraJpeg,
                            longExposure = longExposure,
                        )
                        val next = currentInfo.copy(brackets = emptyList(), rawGainEv = merged.gainEv)
                        shot.update { it.copy(brackets = next.brackets, rawGainEv = next.rawGainEv) }
                        // Recorded: only now is this develop's state the merge's.
                        currentInfo = next
                        mergedHdr = true
                        mergedReportText = merged.report
                        keepBurst(lastBurst, shot, brackets, null, merged.report, capturedReference = shot.unmergedRaw, keep = keptBrackets)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "${shot.id}: native merge failed, falling back to the Kotlin merge", e)
                        // negs may have replaced raw.dng with its merge before failing (killed while
                        // pre-decoding): merge the reference as captured, never the merge again.
                        if (restoreUnmergedReference(shot)) {
                            Log.i(TAG, "${shot.id}: put the unmerged reference back")
                        } else if (fileSignature(shot.raw) != rawBefore) {
                            // raw.dng is merged and the frame as captured is gone (an engine older
                            // than its backup-first write): the brackets can never be merged right
                            // again, so drop them rather than let a re-develop merge the merge.
                            brackets.forEach { it.delete() }
                            currentInfo = currentInfo.copy(brackets = emptyList())
                            shot.update { it.copy(brackets = emptyList()) }
                            error("raw.dng was replaced by the failed merge and there is no backup to restore")
                        }
                        runCatching { backupUnmergedReference(shot) }
                            .onFailure { Log.w(TAG, "${shot.id}: couldn't back up unmerged reference before fallback merge", it) }
                        // A long exposure isn't merged in Kotlin (see the fallback above): its first frame stays.
                        val report = if (longExposure) null else createFallbackMergeSession(shot.raw, brackets, exposures).finish()
                        val next = currentInfo.copy(brackets = emptyList(), rawGainEv = report?.gainEv ?: currentInfo.rawGainEv)
                        shot.update { it.copy(brackets = next.brackets, rawGainEv = next.rawGainEv) }
                        currentInfo = next
                        mergedHdr = report != null
                        val capturedRef = shot.unmergedRaw.takeIf { it.isFile && it.length() > 0L }
                        keepBurst(
                            lastBurst, shot, brackets, report,
                            reportText = report?.text ?: if (longExposure) LONG_EXPOSURE_UNMERGED else null,
                            capturedReference = capturedRef,
                            keep = keptBrackets,
                        )
                        shot.unmergedRaw.delete()
                        unmergedBackupTemp(shot).delete()
                    }
                } finally {
                    endMerge()
                }
            }

            /** Merges (natively, once), then renders the recipe's source: raw.dng, or camera.jpg if the recipe asks. Must run under [engine.session]. */
            suspend fun runPipeline() {
                if (useNativeMerge && !nativeMergeTried) mergeNatively()
                val cachedBaseline = currentInfo.baselineExposureEv
                baselineEv = if (shot.hasRaw) {
                    val resolved = if (mergedHdr || cachedBaseline == null) {
                        readDngBaselineExposure(shot.raw) ?: 0f
                    } else {
                        cachedBaseline
                    }
                    if (resolved != cachedBaseline) {
                        currentInfo = currentInfo.copy(baselineExposureEv = resolved)
                        shot.update { it.copy(baselineExposureEv = resolved) }
                    }
                    resolved
                } else {
                    0f
                }
                usedSource = shot.input(currentInfo.recipe) ?: error("Shot ${shot.id} has no image")
                prepared = System.nanoTime()
                renderAndSave(usedSource)
            }

            /**
             * [block] under the engine's lock, and once more after restarting the engine if it
             * stopped (crashed, or killed for memory). Holding the lock across the restart ensures
             * a concurrent clip develop or editor render cannot start a fresh engine that we then
             * kill; an error the engine answered with propagates without a needless restart.
             */
            suspend fun withEngineRetry(block: suspend () -> Unit) = engine.session.withLock {
                try {
                    block()
                } catch (e: app.silvr.engine.EngineException) {
                    if (!e.stopped) throw e
                    Log.w(TAG, "${shot.id}: engine stopped on ${usedSource.name}, restarting and retrying", e)
                    engine.stop()
                    output.delete()
                    block()
                }
            }

            try {
                withEngineRetry { runPipeline() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Whatever broke the RAW path (merge, DNG, engine), the camera's own JPEG still makes a photo.
                if (sourceInitial != shot.raw || shot.cameraJpeg.length() == 0L) throw e
                Log.w(TAG, "${shot.id}: RAW develop failed, falling back to camera.jpg", e)
                output.delete()
                try {
                    withEngineRetry {
                        usedSource = shot.cameraJpeg
                        prepared = System.nanoTime()
                        renderAndSave(shot.cameraJpeg)
                    }
                } catch (e2: Exception) {
                    // Keep what broke the RAW path with the shot's error, not only the JPEG's.
                    if (e2 !is CancellationException) e2.addSuppressed(e)
                    throw e2
                }
            }

            val finalRendered = rendered ?: error("No render output produced")
            val finalRecipe = currentInfo.recipe
            val finalPaper = finalRecipe.paperOrDefault(catalog)
            val savedAt = System.nanoTime()
            val description = describe(catalog, finalRecipe, finalPaper)
            val uri = store.saveDeveloped(
                output,
                shot,
                currentInfo.takenAt,
                description,
                replace = currentInfo.developed,
                reserved = reserving?.await(),
                exifAlreadyWritten = true,
            ) ?: error("Couldn't save to the gallery")
            published = true
            // Only the develop's own fields: a favourite or an edit made while it ran stays.
            recordDeveloped(shot, uri, finalRecipe)
            _completed.tryEmit(shot.id)
            val done = System.nanoTime()
            val matchFile = File(engine.scratch, "${shot.id}-match.jpg")
            val match = finalRecipe.border == app.silvr.film.Border.None && output.renameTo(matchFile)
            if (match || keepOriginal) scope.launch {
                if (match) runCatching { logMatch(shot, matchFile) }.also { matchFile.delete() }
                if (keepOriginal) runCatching { store.saveOriginal(usedSource, shot, currentInfo.takenAt) }
            }
            mergedReportText?.let { Log.i(TAG, it) }
            fun ms(a: Long, b: Long) = (b - a) / 1_000_000
            Log.i(
                TAG,
                "${shot.id}: ${finalRendered.backend}, ${finalRendered.outputWidth}×${finalRendered.outputHeight}; src=${usedSource.name} base=$baselineEv gain=${currentInfo.rawGainEv} sensor=${currentInfo.sensorGainEv}; " +
                    // Before `prepared`: the catalog, any RAW HDR merge, and waiting for the engine.
                    "merge+prep ${ms(started, prepared)} ms, render ${ms(prepared, renderedAt)} ms (engine ${finalRendered.elapsedMs.toInt()}), save ${ms(renderedAt, savedAt)} ms, " +
                    "gallery ${ms(savedAt, done)} ms, total ${ms(started, done)} ms",
            )
            return uri
        } finally {
            endMerge()
            // A Kotlin merge session that never got to finish (finish cancels it too).
            session?.cancel()
            // A streaming merge negs started for this shot but never finished would block the next
            // one. Cancels only this shot's, so after a finish it does nothing.
            if (nativeStreamJob != null) tracker.cancelNative(shot.id)
            output.delete()
            if (!published) reserving?.let { r -> scope.launch { r.await()?.let(store::abandon) } }
        }
    }

    /**
     * How far the develop is from what the viewfinder showed at the shutter (both at 96 px wide):
     * the colour-match test, logged for every shot that has the viewfinder's frame.
     */
    private fun logMatch(shot: Shot, developed: File) {
        runCatching {
            val seen = decodeSmall(shot.viewfinder) ?: return
            val made = decodeSmall(developed) ?: return.also { seen.recycle() }
            try {
                // Held sideways or cropped square, the develop turns or crops; skip mismatched framing.
                if (kotlin.math.abs(seen.width.toFloat() / seen.height - made.width.toFloat() / made.height) > 0.05f) return
                val w = 96
                val h = (w * seen.height.toFloat() / seen.width).roundToInt()
                fun pixels(b: Bitmap): IntArray {
                    val scaled = b.scale(w, h)
                    return IntArray(w * h).also {
                        try {
                            scaled.getPixels(it, 0, w, 0, 0, w, h)
                        } finally {
                            if (scaled !== b) scaled.recycle()
                        }
                    }
                }
                app.silvr.film.ColorMatch.compare(pixels(seen), pixels(made), w, h)?.let { Log.i(TAG, "${shot.id} viewfinder → develop: $it") }
            } finally {
                seen.recycle()
                made.recycle()
            }
        }.onFailure { Log.w(TAG, "colour match failed", it) }
    }

    private fun decodeSmall(file: File): Bitmap? {
        if (file.length() == 0L) return null
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(file.path, bounds)
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 384) sample *= 2
        return android.graphics.BitmapFactory.decodeFile(
            file.path,
            android.graphics.BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredColorSpace = android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB)
            },
        )
    }

    /**
     * Tracks live RAW HDR merges and recorded bracket exposures across rapid back-to-back shots,
     * keeping at most one 170 MB live [RawMerge.Session] active while preserving exposure metadata
     * for queued shots to merge on their turn.
     */
    internal class BurstTracker(private val engine: NegsEngine? = null) {
        private val bursts = java.util.concurrent.ConcurrentHashMap<String, RawMerge.Session>()
        private val burstExposures = java.util.concurrent.ConcurrentHashMap<String, MutableMap<String, RawMerge.Exposure>>()
        private val nativeJobs = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        private val nativeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
        /**
         * One streaming-merge request at a time, in the order they were launched. The single-thread
         * scope alone doesn't keep that order: a request frees it while waiting on the engine's
         * reply, so the next could reach negs first. The mutex is fair, and each job takes it
         * before it first suspends.
         */
        private val nativeRequests = Mutex()

        private fun sendInOrder(block: suspend () -> Unit) = nativeScope.launch { nativeRequests.withLock { block() } }

        @Volatile private var activeNativeShotId: String? = null
        private var activeRefExposure: RawMerge.Exposure? = null
        @Volatile var merging = false
            private set

        @Synchronized
        fun onFrame(shot: Shot, frame: File, timeNs: Long, iso: Int, longExposure: Boolean = false) {
            val exposure = RawMerge.Exposure(timeNs, iso)
            burstExposures.computeIfAbsent(shot.id) { java.util.concurrent.ConcurrentHashMap() }[frame.name] = exposure
            val eng = engine
            if (eng != null && eng.available) {
                if (frame == shot.raw) {
                    if (activeNativeShotId == null && !merging) {
                        activeNativeShotId = shot.id
                        activeRefExposure = exposure
                        nativeJobs[shot.id] = sendInOrder {
                            runCatching { eng.mergeStart(shot.id, frame, longExposure) }
                                .onSuccess { started -> if (!started) Log.w(TAG, "${shot.id}: negs is still streaming another burst; this one merges from its files") }
                                .onFailure { Log.w(TAG, "${shot.id}: merge_start failed; the burst merges from its files", it) }
                        }
                    }
                } else if (activeNativeShotId == shot.id) {
                    val refExp = activeRefExposure
                    val asked = refExp?.let { (exposure.product / it.product).toFloat() }
                    nativeJobs[shot.id] = sendInOrder {
                        runCatching { eng.mergeFrame(shot.id, frame, asked) }
                            .onFailure { Log.w(TAG, "${shot.id}: merge_frame ${frame.name} failed", it) }
                    }
                }
                return
            }
            // Without negs a long exposure keeps its first frame alone: no Kotlin session holds its frames.
            if (longExposure) return
            if (frame == shot.raw) {
                if (bursts.isEmpty() && !merging) bursts[shot.id] = RawMerge.Session(frame, exposure)
            } else {
                bursts[shot.id]?.add(frame, exposure)
            }
        }

        @Synchronized
        fun beginMerge(shotId: String): Pair<RawMerge.Session?, Map<String, RawMerge.Exposure>?> {
            merging = true
            val session = bursts.remove(shotId)
            val exposures = burstExposures.remove(shotId)
            if (activeNativeShotId == shotId) {
                activeNativeShotId = null
                activeRefExposure = null
            }
            return session to exposures
        }

        @Synchronized
        fun consumeNativeStreamJob(shotId: String): kotlinx.coroutines.Job? = nativeJobs.remove(shotId)

        @Synchronized
        fun endMerge() {
            merging = false
        }

        @Synchronized
        fun cancel(shotId: String) {
            burstExposures.remove(shotId)
            bursts.remove(shotId)?.cancel()
            val eng = engine
            if (eng != null && eng.available && (activeNativeShotId == shotId || nativeJobs.containsKey(shotId))) {
                if (activeNativeShotId == shotId) {
                    activeNativeShotId = null
                    activeRefExposure = null
                }
                nativeJobs.remove(shotId)
                sendInOrder { eng.mergeCancel(shotId) }
            }
        }

        /**
         * Drops [shotId]'s streaming merge in negs once develop is done with the shot without
         * finishing it: queued behind the shot's frames, so none of them starts it again after.
         */
        fun cancelNative(shotId: String) {
            val eng = engine ?: return
            if (eng.available) sendInOrder { eng.mergeCancel(shotId) }
        }

        fun hasLiveSession(shotId: String): Boolean = bursts.containsKey(shotId) || activeNativeShotId == shotId

        fun exposuresFor(shotId: String): Map<String, RawMerge.Exposure>? = burstExposures[shotId]
    }

    internal companion object {
        private const val TAG = "Developer"
        internal const val OUTPUT_JPEG_QUALITY = 95
        private val DISCARD = File("/dev/null")

        private const val WARM_UP_DELAY_MS = 2_000L
        private const val WARM_UP_FILM = "kodak_portra_400"
        private const val WARM_UP_WIDTH = 1024
        private const val WARM_UP_HEIGHT = 768

        /** The last burst's reference frame as captured; frame-1.dng… are the other frames. */
        internal const val FRAME_0 = "frame-0.dng"

        /** The last burst's notes for a long exposure that wasn't merged ([LongExposure]). */
        internal const val LONG_EXPOSURE_UNMERGED = "long exposure, not merged (no negs): the first frame kept"

        /** A file's (length, last modified), to tell whether something rewrote it; null if there's no file. */
        internal fun fileSignature(file: File): Pair<Long, Long>? = if (file.isFile) file.length() to file.lastModified() else null

        /**
         * Returns [current] updated after saving [developedRecipe] to [uri], clearing [ShotInfo.needsDevelop]
         * only if the on-disk recipe still matches [developedRecipe] (so an edit saved while this develop
         * ran stays marked for re-develop across a process kill).
         */
        internal fun applyDeveloped(current: ShotInfo, uri: Uri?, developedRecipe: Recipe): ShotInfo =
            current.copy(
                developed = uri,
                error = null,
                needsDevelop = current.needsDevelop && current.recipe != developedRecipe,
            )

        internal fun recordDeveloped(shot: Shot, uri: Uri, developedRecipe: Recipe): ShotInfo? =
            shot.update { cur -> applyDeveloped(cur, uri, developedRecipe) }

        internal fun unmergedBackupTemp(shot: Shot): File = File(shot.dir, "${shot.unmergedRaw.name}.tmp")

        /**
         * Copies [Shot.raw] to [Shot.unmergedRaw] via a temp file in the same folder and an atomic
         * rename, so a kill or I/O error mid-copy cannot leave a truncated `raw.unmerged.dng` that
         * [restoreUnmergedReference] would later move over `raw.dng`.
         */
        internal fun backupUnmergedReference(
            shot: Shot,
            copy: (File, File) -> Unit = { src, dst -> src.copyTo(dst, overwrite = true) },
        ): Boolean {
            if (!shot.hasRaw) return false
            if (shot.unmergedRaw.isFile && shot.unmergedRaw.length() > 0L) return false
            val temp = unmergedBackupTemp(shot)
            try {
                temp.delete()
                copy(shot.raw, temp)
                if (!temp.isFile || temp.length() != shot.raw.length()) {
                    temp.delete()
                    error("Unmerged backup truncated: ${temp.length()} of ${shot.raw.length()} bytes")
                }
                try {
                    java.nio.file.Files.move(
                        temp.toPath(),
                        shot.unmergedRaw.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    java.nio.file.Files.move(
                        temp.toPath(),
                        shot.unmergedRaw.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    )
                }
                return true
            } catch (e: Throwable) {
                temp.delete()
                throw e
            }
        }

        /**
         * Puts [shot]'s RAW HDR reference frame as captured back as raw.dng, if negs left it in
         * [Shot.unmergedRaw]: it writes it there before replacing raw.dng with its merge, so it is
         * there only while a merge is unrecorded (it failed, or the app died before recording it).
         * A rename, so nothing is copied. True if it put the frame back.
         */
        internal fun restoreUnmergedReference(shot: Shot): Boolean {
            unmergedBackupTemp(shot).delete()
            val unmerged = shot.unmergedRaw
            if (!unmerged.isFile) return false
            if (unmerged.length() == 0L) {
                unmerged.delete()
                return false
            }
            java.nio.file.Files.move(
                unmerged.toPath(), shot.raw.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            )
            return true
        }

        /**
         * Replaces the burst kept in [lastBurst] with [shot]'s: moves the [brackets] in as
         * frame-1….dng and makes [FRAME_0] the reference as captured: [capturedReference] moved in
         * (the native merge's backup), or written from [report] (so its 25 MB copy can be collected
         * before the GPU render), or copied from raw.dng when nothing was merged. Only the first
         * [keep] brackets are kept; the others are deleted.
         */
        internal fun keepBurst(
            lastBurst: File,
            shot: Shot,
            brackets: List<File>,
            report: RawMerge.Report?,
            reportText: String? = report?.text,
            capturedReference: File? = null,
            keep: Int = brackets.size,
        ) {
            if (brackets.isEmpty()) return
            val dir = runCatching {
                lastBurst.mkdirs()
                lastBurst.listFiles()?.forEach { it.deleteRecursively() }
                lastBurst
            }.onFailure { Log.w(TAG, "can't clear the last burst", it) }.getOrNull()
            brackets.forEachIndexed { i, bracket ->
                if (dir == null || i >= keep || !bracket.renameTo(File(dir, "frame-${i + 1}.dng"))) bracket.delete()
            }
            if (dir == null) return
            runCatching {
                val reference = File(dir, FRAME_0)
                when {
                    capturedReference != null -> if (!capturedReference.renameTo(reference)) {
                        capturedReference.copyTo(reference, overwrite = true)
                        capturedReference.delete()
                    }
                    report != null -> report.writeReference(reference)
                    else -> shot.raw.copyTo(reference, overwrite = true)
                }
                val cut = if (keep < brackets.size) "kept the first ${keep + 1} of ${brackets.size + 1} frames\n" else ""
                File(dir, "notes.txt").writeText("${shot.id}\n${reportText ?: "not merged"}\n$cut")
            }.onFailure { Log.w(TAG, "can't keep the burst", it) }
        }

        /** Builds a deferred merge session preserving recorded frame exposures when live buffering was busy. */
        internal fun createFallbackMergeSession(
            reference: File,
            brackets: List<File>,
            exposures: Map<String, RawMerge.Exposure>?,
        ): RawMerge.Session = RawMerge.Session(reference, exposures?.get(reference.name)).also { s ->
            brackets.forEach { s.add(it, exposures?.get(it.name)) }
        }

        /** "Kodak Portra 400 · Kodak Professional Portra Endura", or "… · Scanned" for slides. */
        private fun describe(catalog: NegsCatalog, recipe: Recipe, paper: String): String {
            val film = catalog.profiles[recipe.film]?.name ?: recipe.film
            val print = if (catalog.positive(recipe.film)) "Scanned" else catalog.profiles[paper]?.name ?: paper
            return "$film · $print"
        }

        /**
         * The centred crop to [aspect], as negs' fractions of the developed image. Held
         * sideways, the frame is the same shape turned sideways. With [angle] (degrees,
         * clockwise), negs turns the photo about its centre and samples the rectangle from the
         * turned image, so the rectangle shrinks until its corners stay inside the photo
         * (past the edge negs would repeat edge pixels).
         */
        fun frameCrop(width: Int, height: Int, aspect: Aspect, angle: Float = 0f, zoom: Float = 1f): JSONObject? {
            if (width <= 0 || height <= 0) return null
            val portrait = aspect.portrait
            val target = if (width > height) max(portrait, 1f / portrait) else min(portrait, 1f / portrait)
            val current = width.toFloat() / height
            var (w, h) = if (target < current) target / current to 1f else 1f to current / target
            if (angle == 0f && zoom <= 1.001f && w >= 0.995f && h >= 0.995f) return null
            if (angle != 0f) {
                val scale = straightenScale(width, height, w, h, angle)
                w *= scale
                h *= scale
            }
            // Digital zoom: the centre of the frame, as the viewfinder showed it.
            if (zoom > 1.001f) {
                w /= zoom
                h /= zoom
            }
            return JSONObject()
                .put("x", ((1f - w) / 2f).toDouble())
                .put("y", ((1f - h) / 2f).toDouble())
                .put("width", w.toDouble())
                .put("height", h.toDouble())
                .put("angle", angle.toDouble())
        }

        /**
         * How much a centred crop of [w]×[h] (fractions of a [width]×[height] photo) must shrink
         * to fit inside the photo turned by [angle] degrees: its half-sizes a, b in pixels must
         * satisfy a·|cos| + b·|sin| ≤ W/2 and a·|sin| + b·|cos| ≤ H/2.
         */
        fun straightenScale(width: Int, height: Int, w: Float, h: Float, angle: Float): Float {
            val rad = Math.toRadians(angle.toDouble())
            val c = kotlin.math.abs(kotlin.math.cos(rad))
            val s = kotlin.math.abs(kotlin.math.sin(rad))
            val a = w * width / 2.0
            val b = h * height / 2.0
            val fit = min((width / 2.0) / (a * c + b * s), (height / 2.0) / (a * s + b * c))
            return min(1.0, fit).toFloat()
        }
    }
}
