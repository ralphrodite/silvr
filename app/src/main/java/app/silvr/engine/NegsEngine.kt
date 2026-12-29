package app.silvr.engine

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import androidx.core.graphics.createBitmap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * A request the engine didn't complete. [stopped] when its process ended (crash, kill or stop), so
 * a restart may help; otherwise the engine answered with an error (a photo it can't meter, say).
 */
class EngineException(message: String, val stopped: Boolean = false) : Exception(message)

/** Result of extracting an upright PNG brightness reference from a RAW file. */
data class BrightnessReferenceResult(
    val usable: Boolean,
    val width: Int = 0,
    val height: Int = 0,
    val reason: String? = null,
)

/** Result of running `negs`'s exposure placement solver. */
data class PlaceExposureResult(
    val exposureEv: Double,
    val requestedExposureEv: Double,
    val highlightLimited: Boolean,
    val elapsedMs: Double,
)

/** Result of merging a RAW HDR burst in `negs`. */
data class MergedRawResult(
    val report: String,
    val gainEv: Float,
)

/** One finished render. [id] is what [NegsEngine.save] needs; the preview is RGBA8 at [width]×[height]. */
class Rendered(
    val id: Long,
    val width: Int,
    val height: Int,
    val outputWidth: Int,
    val outputHeight: Int,
    val backend: String,
    val elapsedMs: Double,
    val raw: Boolean,
    val previewPath: File,
    /** The film chain's own time (negs' timing_ms "process"), without decoding the source. */
    val processMs: Double = elapsedMs,
    /** Its source came from the [Prefetch] the render before it named, decoded meanwhile. */
    val prefetched: Boolean = false,
)

/**
 * A clip's next frame, for negs to decode (and chroma denoise) on its own thread while the GPU
 * renders the frame before it; its own render then takes it if [input], [sourceGeneration] and
 * the white balance, lens correction and denoise in [params] are what it asks for.
 */
class Prefetch(val input: File, val sourceGeneration: Long, val params: JSONObject)

/**
 * negs' film engine, run as its own process: `libnegs.so` is spektrafilm-native built for
 * arm64 Android (tools/build_engine.ps1), speaking negs' JSON-lines protocol on stdin and
 * stdout, the same one negs' Mac and Windows apps use. A separate process means an engine
 * crash or out-of-memory kill takes down the engine, not the camera; the next request
 * starts it again.
 */
class NegsEngine(private val context: Context) {
    private val ids = AtomicLong(0)
    /** A request waiting for its reply, and the engine process it went to. */
    private class Pending(val reply: CompletableDeferred<JSONObject>, val process: Process?)

    private val waiting = ConcurrentHashMap<Long, Pending>()
    private val lock = Any()
    private var process: Process? = null
    private var stdin: BufferedWriter? = null

    /**
     * negs keeps one source and one retained render per process, and `save` writes only the
     * latest render. Whoever renders (the editor, the background developer) holds this, and
     * the developer holds it across render + save so nothing renders in between.
     */
    val session = Mutex()

    /**
     * Caps the GPU's compute work-group size (negs' SPEKTRAFILM_WGPU_WORKGROUP_SIZE) from the
     * engine's next start; null keeps the GPU's own limit. For timing runs ([Developer.benchmark]).
     */
    @Volatile var workgroupCap: Int? = null

    /** From the engine's next start, negs times each GPU stage of a render (logged from its stderr). */
    @Volatile var profile = false

    /**
     * From the engine's next start, the most negs' GPU buffer pool keeps between renders, in MiB
     * (negs' `SPEKTRAFILM_POOL_MIB`); null keeps its 64 MiB. For timing runs: a clip frame's
     * buffers (about 150–190 MB) stay pooled only above that (docs/plan-faster-clip-develop.md, Step 3).
     */
    @Volatile var poolMib: Int? = null

    val executable: File get() = File(context.applicationInfo.nativeLibraryDir, "libnegs.so")
    val available: Boolean get() = executable.exists()

    /** negs' data (profiles, spectral tables), copied out of the APK once per app version. */
    val dataDir: File by lazy { unpackData() }

    /** Where previews and intermediate files go. */
    val scratch: File get() = File(context.cacheDir, "negs").apply { mkdirs() }

    suspend fun request(command: String, args: JSONObject = JSONObject()): JSONObject = call(command, args).second

    /** Sends one request; returns its id (a render's id is what `save` refers to) and result. */
    private suspend fun call(command: String, args: JSONObject): Pair<Long, JSONObject> = withContext(Dispatchers.IO) {
        val id = ids.incrementAndGet()
        val reply = CompletableDeferred<JSONObject>()
        val line = JSONObject(args.toString()).put("id", id).put("command", command).toString()
        var sentProcess: Process? = null
        try {
            synchronized(lock) {
                val writer = stdin ?: start()
                sentProcess = process
                waiting[id] = Pending(reply, sentProcess)
                writer.write(line)
                writer.newLine()
                writer.flush()
            }
        } catch (e: IOException) {
            waiting.remove(id)
            sentProcess?.let { stopProcess(onlyIf = it) }
            throw EngineException("The film engine stopped: ${e.message}", stopped = true)
        }
        val response = reply.await()
        if (response.has("error")) throw EngineException(response.getString("error"), stopped = response.optBoolean("stopped"))
        val result = response.optJSONObject("result") ?: JSONObject()
        // Where a render's or save's time went (Silvr's engine patch adds the breakdown).
        if (command == "render" || command == "save" || command == "merge_finish") {
            result.optJSONObject("timing_ms")?.let {
                val size = if (command != "render") "" else
                    " (source ${result.optInt("source_width")}×${result.optInt("source_height")}, " +
                        "working ${result.optInt("working_width")}×${result.optInt("working_height")})"
                Log.i(TAG, "$command: ${timings(it)}$size")
            }
        }
        id to result
    }

    suspend fun catalog(): JSONObject = request("catalog")

    /**
     * Develops [input] (DNG, JPEG, TIFF or PNG) on [film] printed on [paper] and writes the
     * display preview to [preview]. [params] holds only the overrides; negs fills in its
     * defaults. [interactiveScale] renders a quick preview at that fraction while a slider moves.
     *
     * [retainOutput] false tells negs not to keep the float render for [save] (null leaves negs'
     * default, which keeps it). A clip frame sends false with [limitPreview] false: an sRGB render
     * that isn't a slide then reads the preview back from the GPU as RGBA8 at full working size
     * (4 B/px, no float readback, no JPEG), and a slide's scan writes the same RGBA8 from the CPU.
     * A clip frame also names the next one as its [prefetch].
     */
    suspend fun render(
        input: File,
        film: String,
        paper: String,
        params: JSONObject = JSONObject(),
        preview: File = File(scratch, "preview.rgba"),
        limitPreview: Boolean = true,
        interactiveScale: Float? = null,
        sourceGeneration: Long = generation(input),
        retainOutput: Boolean? = null,
        prefetch: Prefetch? = null,
    ): Rendered {
        val args = JSONObject()
            .put("input", input.absolutePath)
            .put("source_generation", sourceGeneration)
            .put("film", film)
            .put("paper", paper)
            .put("params", params)
            .put("limit_preview", limitPreview)
            .put("preview_path", preview.absolutePath)
        if (interactiveScale != null) args.put("interactive_scale", interactiveScale.toDouble())
        if (retainOutput != null) args.put("retain_output", retainOutput)
        if (prefetch != null) {
            args.put(
                "prefetch",
                JSONObject().put("input", prefetch.input.absolutePath).put("source_generation", prefetch.sourceGeneration).put("params", prefetch.params),
            )
        }
        val (id, r) = call("render", args)
        return Rendered(
            id = id,
            width = r.getInt("width"),
            height = r.getInt("height"),
            outputWidth = r.optInt("output_width"),
            outputHeight = r.optInt("output_height"),
            backend = r.optString("backend"),
            elapsedMs = r.optDouble("elapsed_ms"),
            raw = r.optBoolean("raw"),
            previewPath = preview,
            processMs = r.optJSONObject("timing_ms")?.optDouble("process", r.optDouble("elapsed_ms")) ?: r.optDouble("elapsed_ms"),
            prefetched = r.optBoolean("prefetched"),
        )
    }

    /** Saves render [renderId] at full working size to [output]; the extension picks the format. */
    suspend fun save(
        renderId: Long,
        output: File,
        jpegQuality: Int = 95,
        crop: JSONObject? = null,
        border: String? = null,
        colorSpace: String = "sRGB",
        imageDescription: String? = null,
        software: String? = null,
    ): File {
        val args = JSONObject()
            .put("render_id", renderId)
            .put("output", output.absolutePath)
            .put("crop_after_post", true)
            .put("save_options", buildSaveOptionsJson(jpegQuality, colorSpace, imageDescription, software))
        if (crop != null) args.put("crop", crop)
        if (border != null) args.put("border", border)
        request("save", args)
        return output
    }

    /** The unprocessed source, framed like the render, for hold-to-compare. */
    suspend fun original(input: File, params: JSONObject = JSONObject(), preview: File = File(scratch, "original.rgba")): Pair<Int, Int> {
        val r = request(
            "original",
            JSONObject().put("input", input.absolutePath).put("params", params).put("limit_preview", true).put("preview_path", preview.absolutePath),
        )
        return r.getInt("width") to r.getInt("height")
    }

    /** A small render of the current source on another stock, for the stock picker. */
    suspend fun thumbnail(input: File, film: String, paper: String, longSide: Int, preview: File, params: JSONObject = JSONObject()): Pair<Int, Int> {
        val r = request(
            "thumbnail",
            JSONObject().put("input", input.absolutePath).put("source_generation", generation(input))
                .put("film", film).put("paper", paper)
                .put("params", params).put("long_side", longSide).put("preview_path", preview.absolutePath),
        )
        return r.getInt("width") to r.getInt("height")
    }

    /** Writes a 3D LUT (.cube) of [film] on [paper], colour and tone only, for the live viewfinder. */
    suspend fun exportLut(film: String, paper: String, output: File, size: Int = 33, params: JSONObject = JSONObject()) {
        request(
            "export_lut",
            JSONObject().put("film", film).put("paper", paper).put("params", params).put("size", size).put("output", output.absolutePath),
        )
    }

    /**
     * Starts native preparation of a RAW HDR burst's reference frame. With [longExposure] the
     * burst is a handheld long exposure (docs/plan-handheld-long-exposure.md): negs lines its
     * frames up by one shift each and adds them all, leaving nothing out as a ghost.
     */
    suspend fun mergeStart(shotId: String, reference: File, longExposure: Boolean = false): Boolean = request(
        "merge_start",
        JSONObject().put("shot_id", shotId).put("reference", reference.absolutePath).apply {
            if (longExposure) put("long_exposure", true)
        },
    ).optBoolean("started")

    /** Queues one bracket/stack DNG for parallel noise modeling and alignment inside `negs`. */
    suspend fun mergeFrame(shotId: String, frame: File, asked: Float? = null) {
        val args = JSONObject().put("shot_id", shotId).put("frame", frame.absolutePath)
        if (asked != null && asked > 0f && asked.isFinite()) args.put("asked", asked.toDouble())
        request("merge_frame", args)
    }

    /**
     * Cancels an active streaming burst merge in `negs`. A stopped engine holds none, and isn't
     * started just to cancel.
     */
    suspend fun mergeCancel(shotId: String) {
        if (synchronized(lock) { stdin == null }) return
        runCatching { request("merge_cancel", JSONObject().put("shot_id", shotId)) }
            .onFailure { Log.w(TAG, "merge_cancel $shotId failed", it) }
    }

    /**
     * Frees the GPU buffers negs keeps for the film chain between renders (negs-0.21's
     * `release_film_cache`), after a clip's thousands of frames. Returns the bytes freed. A
     * stopped engine holds none, and isn't started just to release them.
     */
    suspend fun releaseFilmCache(): Long {
        if (synchronized(lock) { stdin == null }) return 0L
        return runCatching { request("release_film_cache").optLong("released_bytes", 0L) }
            .onFailure { Log.w(TAG, "release_film_cache failed", it) }
            .getOrDefault(0L)
    }

    /**
     * Completes a native multi-core RAW HDR merge inside `negs`, writing [reference] (and optional
     * [backupReference]) while pre-decoding the merged RAW in memory for immediate [render].
     */
    suspend fun mergeFinish(
        shotId: String?,
        reference: File,
        others: List<File>,
        asked: List<Float?>,
        backupReference: File? = null,
        rawWhiteBalance: JSONObject? = null,
        lensCorrection: JSONObject? = null,
        predecode: Boolean = true,
        /** A handheld long exposure, as in [mergeStart]. */
        longExposure: Boolean = false,
    ): MergedRawResult {
        val args = JSONObject()
            .put("reference", reference.absolutePath)
            .put("others", org.json.JSONArray(others.map { it.absolutePath }))
            .put("asked", org.json.JSONArray().apply { asked.forEach { put(it?.toDouble() ?: JSONObject.NULL) } })
            .put("predecode", predecode)
        if (shotId != null) args.put("shot_id", shotId)
        if (backupReference != null) args.put("backup_reference", backupReference.absolutePath)
        if (rawWhiteBalance != null) args.put("raw_white_balance", rawWhiteBalance)
        if (lensCorrection != null) args.put("lens_correction", lensCorrection)
        if (longExposure) args.put("long_exposure", true)
        val r = request("merge_finish", args)
        return MergedRawResult(
            report = r.optString("report"),
            gainEv = r.optDouble("gain_ev", 0.0).toFloat(),
        )
    }

    /** Extracts a RAW's embedded preview into a PNG at [referencePath] if usable for exposure placement. */
    suspend fun brightnessReference(
        input: File,
        referencePath: File,
        expectedWidth: Int,
        expectedHeight: Int,
    ): BrightnessReferenceResult {
        val r = request(
            "brightness_reference",
            JSONObject()
                .put("input", input.absolutePath)
                .put("reference_path", referencePath.absolutePath)
                .put("expected_width", expectedWidth)
                .put("expected_height", expectedHeight),
        )
        return BrightnessReferenceResult(
            usable = r.optBoolean("usable"),
            width = r.optInt("width"),
            height = r.optInt("height"),
            reason = r.optString("reason").takeIf { it.isNotEmpty() },
        )
    }

    /** Solves highlight-safe exposure EV matching [referencePath]'s midtone brightness. */
    suspend fun placeExposure(
        input: File,
        sourceGeneration: Long,
        film: String,
        paper: String,
        params: JSONObject,
        referencePath: File,
    ): PlaceExposureResult {
        val r = request(
            "place_exposure",
            JSONObject()
                .put("input", input.absolutePath)
                .put("source_generation", sourceGeneration)
                .put("film", film)
                .put("paper", paper)
                .put("params", params)
                .put("reference_path", referencePath.absolutePath),
        )
        return PlaceExposureResult(
            exposureEv = r.getDouble("exposure_ev"),
            requestedExposureEv = r.optDouble("requested_exposure_ev", r.getDouble("exposure_ev")),
            highlightLimited = r.optBoolean("highlight_limited"),
            elapsedMs = r.optDouble("elapsed_ms"),
        )
    }

    fun stop() = stopProcess(onlyIf = null)

    private fun stopProcess(onlyIf: Process?) {
        val stopped = synchronized(lock) {
            if (onlyIf != null && process !== onlyIf) return@synchronized onlyIf
            try { stdin?.close() } catch (_: IOException) {}
            process?.destroy()
            process.also { process = null; stdin = null }
        }
        failRequests(stopped, JSONObject().put("error", "The film engine stopped.").put("stopped", true))
    }

    /**
     * Fails the requests that went to [ended]. Only those: the old process's reader used to fail
     * every request when it saw its process end, including the first one already sent to the
     * process started after it.
     */
    private fun failRequests(ended: Process?, error: JSONObject) {
        waiting.entries.filter { it.value.process === ended }.forEach { waiting.remove(it.key)?.reply?.complete(error) }
    }

    private fun start(): BufferedWriter {
        if (!available) throw EngineException("This build has no film engine (libnegs.so for arm64).")
        // Lower CPU priority slightly (nice 2) and reserve 2 cores for UI/viewfinder/GL.
        val nice = File("/system/bin/nice")
        val command = listOf(executable.absolutePath, "--data-dir", dataDir.absolutePath)
        val builder = ProcessBuilder(if (nice.canExecute()) listOf(nice.path, "-n", "2") + command else command)
        val developThreads = (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 6)
        val pipelineCacheDir = pipelineCacheDirectory(context.codeCacheDir).apply { mkdirs() }
        builder.environment().apply {
            // wgpu keeps its Vulkan pipeline cache in SPEKTRAFILM_PIPELINE_CACHE_DIR; tempfile uses TMPDIR.
            put("SPEKTRAFILM_PIPELINE_CACHE_DIR", pipelineCacheDir.absolutePath)
            put("XDG_CACHE_HOME", context.cacheDir.absolutePath)
            putIfAbsent("RAYON_NUM_THREADS", developThreads.toString())
            put("TMPDIR", scratch.absolutePath)
            put("HOME", context.filesDir.absolutePath)
            put("RUST_LOG", "warn")
            workgroupCap?.let { put("SPEKTRAFILM_WGPU_WORKGROUP_SIZE", it.toString()) }
            if (profile) put("SPEKTRAFILM_GPU_PROFILE", "1")
            poolMib?.let { put("SPEKTRAFILM_POOL_MIB", it.toString()) }
        }
        val p = builder.start()
        process = p
        val writer = p.outputStream.bufferedWriter()
        stdin = writer
        thread(name = "negs-stdout", isDaemon = true) {
            try {
                p.inputStream.bufferedReader().forEachLine { line ->
                    val response = runCatching { JSONObject(line) }.getOrNull() ?: return@forEachLine
                    waiting.remove(response.optLong("id"))?.reply?.complete(response)
                }
            } catch (_: IOException) {
            }
            // The process ended (crash, kill or stop): fail whatever was still waiting.
            synchronized(lock) {
                if (process === p) {
                    try { stdin?.close() } catch (_: IOException) {}
                    process = null
                    stdin = null
                }
            }
            runCatching { p.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS) }
            failRequests(p, JSONObject().put("error", "The film engine stopped (exit ${runCatching { p.exitValue() }.getOrNull()}).").put("stopped", true))
        }
        thread(name = "negs-stderr", isDaemon = true) {
            try { p.errorStream.bufferedReader().forEachLine { Log.w(TAG, it) } } catch (_: IOException) {}
        }
        return writer
    }

    /**
     * Copies negs' data out of the APK when it changed: the build stamps it (negs/data.stamp, a
     * fingerprint of every file), so app updates that don't touch the data skip the 64 MB copy.
     * Slim dev builds (`-Psilvr.slimAssets=true`) omit `assets/negs/` and reuse the already-unpacked
     * `files/negs-data/` on the phone.
     */
    private fun unpackData(): File {
        val dir = File(context.filesDir, "negs-data")
        val marker = File(dir, ".unpacked")
        val bundledStamp = runCatching { context.assets.open("negs/data.stamp").bufferedReader().use { it.readText().trim() } }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
        val hasBundledAssets = bundledStamp != null || context.assets.list("negs")?.isNotEmpty() == true
        val fallbackStamp = if (hasBundledAssets && bundledStamp == null) {
            context.packageManager.getPackageInfo(context.packageName, 0).let { "${it.longVersionCode}:${it.lastUpdateTime}" }
        } else {
            null
        }
        val installedStamp = runCatching { marker.takeIf { it.isFile }?.readText()?.trim() }.getOrNull()
        val hasUnpackedFiles = dir.isDirectory && dir.list()?.any { it != ".unpacked" } == true
        when (resolveDataUnpackAction(bundledStamp, hasBundledAssets, installedStamp, hasUnpackedFiles, fallbackStamp)) {
            DataUnpackAction.ReuseInstalled -> return dir
            DataUnpackAction.MissingInSlimBuild ->
                throw EngineException("Slim dev build omits negs data and none is unpacked on this device; install a full build once.")
            DataUnpackAction.Unpack -> {
                val want = expectedDataStamp(bundledStamp, fallbackStamp)
                dir.deleteRecursively()
                copyAssets("negs", dir)
                if (want != null) marker.writeText(want)
                return dir
            }
        }
    }

    private fun copyAssets(path: String, to: File) {
        val children = context.assets.list(path).orEmpty()
        if (children.isEmpty()) {
            to.parentFile?.mkdirs()
            context.assets.open(path).use { input -> to.outputStream().use { input.copyTo(it) } }
            return
        }
        to.mkdirs()
        for (child in children) copyAssets("$path/$child", File(to, child))
    }

    companion object {
        private const val TAG = "NegsEngine"
        private val previewBufferLock = Any()
        private var previewBufferRef: java.lang.ref.SoftReference<ByteBuffer>? = null

        internal enum class DataUnpackAction { ReuseInstalled, Unpack, MissingInSlimBuild }

        /** Persistent directory inside Android's `codeCacheDir` for compiled Vulkan pipelines. */
        internal fun pipelineCacheDirectory(codeCacheDir: File): File = File(codeCacheDir, "negs-gpu")

        /** Builds the `save_options` JSON object passed to `negs`' `save` command. */
        internal fun buildSaveOptionsJson(
            jpegQuality: Int,
            colorSpace: String,
            imageDescription: String? = null,
            software: String? = null,
        ): JSONObject = JSONObject()
            .put("jpeg_quality", jpegQuality)
            .put("copy_metadata", true)
            .put("color_space", colorSpace)
            .apply {
                if (!imageDescription.isNullOrEmpty()) put("image_description", imageDescription)
                if (!software.isNullOrEmpty()) put("software", software)
            }

        /** The stamp written to `.unpacked` and compared on later starts for a bundled build. */
        internal fun expectedDataStamp(bundledStamp: String?, fallbackStamp: String?): String? =
            bundledStamp?.takeIf { it.isNotEmpty() } ?: fallbackStamp?.takeIf { it.isNotEmpty() }

        internal fun resolveDataUnpackAction(
            bundledStamp: String?,
            hasBundledAssets: Boolean,
            installedStamp: String?,
            hasUnpackedFiles: Boolean,
            fallbackStamp: String? = null,
        ): DataUnpackAction {
            if (!hasBundledAssets) {
                return if (!installedStamp.isNullOrEmpty() && hasUnpackedFiles) {
                    DataUnpackAction.ReuseInstalled
                } else {
                    DataUnpackAction.MissingInSlimBuild
                }
            }
            val expected = expectedDataStamp(bundledStamp, fallbackStamp)
            if (expected != null && installedStamp == expected && hasUnpackedFiles) {
                return DataUnpackAction.ReuseInstalled
            }
            return DataUnpackAction.Unpack
        }

        /**
         * Which version of [input] negs decodes. negs keeps the last decoded photo while the path
         * and this number stay the same, and RAW HDR rewrites raw.dng in place when it merges:
         * with a fixed number, an editor opened before the merge left negs holding the single
         * frame, and the develop reused it (2 EV too bright with the merge's headroom).
         */
        fun generation(input: File): Long = input.lastModified()

        /** {"decode": 812.4, "process": 2100.9} as "decode 812, process 2101 ms". */
        private fun timings(o: JSONObject): String =
            o.keys().asSequence().joinToString(", ", postfix = " ms") { "$it ${o.optDouble(it).roundToInt()}" }

        /**
         * Reads [expectedBytes] from [file] into a reusable direct [ByteBuffer] via [java.nio.channels.FileChannel],
         * avoiding 12–48 MB heap `ByteArray` allocations on repeated editor previews.
         */
        internal fun <T> withPreviewBytes(file: File, expectedBytes: Int, use: (ByteBuffer) -> T): T = synchronized(previewBufferLock) {
            val existing = previewBufferRef?.get()
            val buf = if (existing != null && existing.capacity() >= expectedBytes) {
                existing
            } else {
                ByteBuffer.allocateDirect(expectedBytes).order(java.nio.ByteOrder.nativeOrder()).also {
                    previewBufferRef = java.lang.ref.SoftReference(it)
                }
            }
            buf.clear()
            buf.limit(expectedBytes)
            var total = 0
            java.io.FileInputStream(file).channel.use { channel ->
                while (buf.hasRemaining()) {
                    val n = channel.read(buf)
                    if (n < 0) break
                    total += n
                }
            }
            require(total >= expectedBytes) { "Preview is $total bytes, expected $expectedBytes" }
            buf.flip()
            use(buf)
        }

        /** Reads an RGBA8 preview file into a bitmap without allocating a full-frame heap `ByteArray`. */
        fun readPreview(file: File, width: Int, height: Int): Bitmap {
            val expectedBytes = width * height * 4
            return withPreviewBytes(file, expectedBytes) { buf ->
                createBitmap(width, height).apply {
                    copyPixelsFromBuffer(buf)
                }
            }
        }
    }
}
