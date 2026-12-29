package app.silvr.capture

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaFormat
import android.net.Uri
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.util.Log
import androidx.core.graphics.createBitmap
import androidx.core.net.toUri
import app.silvr.camera.AudioSync
import app.silvr.camera.CameraController
import app.silvr.engine.EngineException
import app.silvr.engine.NegsCatalog
import app.silvr.engine.NegsEngine
import app.silvr.engine.Prefetch
import app.silvr.engine.Rendered
import app.silvr.film.Recipe
import app.silvr.film.VideoAspect
import app.silvr.film.VideoGate
import app.silvr.film.VideoStocks
import app.silvr.gl.AacEncoder
import app.silvr.gl.EglCore
import app.silvr.gl.FullscreenQuad
import app.silvr.gl.Program
import app.silvr.gl.ShaderSource
import app.silvr.gl.VideoEncoder
import app.silvr.gl.deleteTexture
import app.silvr.gl.newTexture2D
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.Executors
import java.util.zip.CRC32

/**
 * Develops a RAW clip into a film MP4 in the gallery's `Movies/Silvr/` (docs/plan-video-mode.md
 * Step 2). Each frame of the `.slvraw` becomes a DNG ([ClipDng]) that negs develops the way a
 * still on the clip's recipe develops ([ClipFrames.params]: the clip's stock on its video paper,
 * Lab or locked white balance, slides scanned, the video gate's grain, its own grain seed), read
 * back as RGBA8 at full size with no float retained and no JPEG, then drawn cropped to the clip's
 * aspect into the HEVC [VideoEncoder] through a GL thread of its own, stamped with the frame's
 * sensor time. A [ClipFramePipeline] overlaps the three: the next frames are written as DNGs and
 * the last one drawn while negs renders, and negs decodes the next frame while its GPU renders
 * (docs/plan-faster-clip-develop.md). The sound is aligned to frame 0 and the mic's drift
 * ([PcmTimeline]), encoded to AAC and muxed beside it. The MP4 streams straight into its pending
 * gallery entry.
 *
 * Each frame takes the engine's session on its own, so stills develop between a clip's frames;
 * between frames the develop also waits out its queue's pause (a recording or a burst) and stops
 * if cancelled. negs' film cache is released when a clip ends. Logs under `SilvrClip`.
 */
internal class ClipDeveloper(
    private val context: Context,
    private val engine: NegsEngine,
    private val store: PhotoStore,
    private val catalog: suspend () -> NegsCatalog,
) {
    /** The adb develop's choices ([develop] of a file). */
    data class Options(
        val film: String,
        /** Null prints on the film's video paper ([VideoStocks.paperForVideo]). */
        val paper: String? = null,
        /** The film gate's long side in mm, which sizes the grain ([VideoGate.mm]). */
        val gateMm: Float = VideoGate.Super35.mm,
        /** At most this many frames from the start; null is all of them. */
        val maxFrames: Int? = null,
        /** Frames prepared, rendered and finished at once ([ClipFramePipeline]); false is one frame at a time. */
        val overlap: Boolean = true,
        /** With [overlap], negs decodes each next frame while the GPU renders the one before it. */
        val prefetch: Boolean = true,
        /** Logs a checksum of each developed frame's pixels, to compare develops frame for frame. */
        val checksums: Boolean = false,
        /** Restarts the engine timing each GPU stage (negs' `SPEKTRAFILM_GPU_PROFILE`) for this develop. */
        val profile: Boolean = false,
        /** Restarts the engine with this GPU buffer pool, in MiB ([NegsEngine.poolMib]), for this develop. */
        val poolMib: Int? = null,
    ) {
        /** The develop restarts the engine with its own settings, and again after it. */
        val restartsEngine: Boolean get() = profile || poolMib != null
    }

    /** What one encode works from. */
    private class Spec(
        val rawClip: File,
        val audio: File?,
        val audioStartNs: Long?,
        val audioRateHz: Double?,
        val recipe: Recipe,
        val gateMm: Float,
        val aspect: VideoAspect,
        val maxFrames: Int?,
        val poster: File?,
        val label: String,
        val overlap: Boolean = true,
        val prefetch: Boolean = true,
        val checksums: Boolean = false,
    )

    /** What an encode wrote. */
    private class Encoded(
        val width: Int,
        val height: Int,
        val frames: Int,
        val totalFrames: Int,
        val durationMs: Long,
        val clean: Boolean,
        val failure: String?,
        val hasAudio: Boolean,
        val medianDevelopMs: Double,
        /** Frames whose source negs had decoded ahead, during the render before. */
        val prefetched: Int,
    )

    /** One frame read and written as a DNG (the pipeline's prepare), with what its render needs. */
    private class Prepared(
        /** Its place among the clip's frames, which seeds its grain. */
        val k: Int,
        val frame: ClipReader.Frame,
        val ptsNs: Long,
        val dng: File,
        val sourceGeneration: Long,
        val params: JSONObject,
        val gainEv: Float,
        val prepareMs: Double,
    )

    /** A frame negs rendered, and how long the app waited for it. */
    private class Developed(val rendered: Rendered, val ms: Double)

    /** The encode's output, made by the first frame's finish and used by each after it, on the GL thread. */
    private class Output {
        var encoder: VideoEncoder? = null
        var target: GlTarget? = null
        var audio: ClipAudio? = null
        var pixels: ByteBuffer? = null
        var uv: FloatArray? = null
        var frameW = 0
        var frameH = 0
        var lastPtsNs = -1L
        var encodedFrames = 0
        var lastFinishedNs = 0L
    }

    /**
     * Develops [shot]'s clip into its gallery entry and returns the published video. Between
     * frames it runs [checkpoint], which suspends while the develop is paused and throws when it
     * is cancelled; [onProgress] hears each frame done. The RAW frames and sound are deleted only
     * once the MP4 is published; on any failure or cancel the pending entry is removed and the RAW
     * stays (a cancelled clip is then deleted by its queue).
     */
    suspend fun develop(
        shot: Shot,
        checkpoint: suspend () -> Unit = {},
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): Uri {
        val info = shot.read() ?: error("Clip ${shot.id} has no settings")
        val clip = info.clip ?: error("${shot.id} isn't a clip")
        check(shot.hasRawClip) { "Clip ${shot.id} has no RAW frames left to develop" }
        // A develop the app died in left its pending gallery entry behind: remove it and start over.
        clip.reservedVideo?.let { stale -> runCatching { stale.toUri() }.getOrNull()?.let(store::abandonVideo) }
        val uri = store.reserveVideo(shot, info.takenAt) ?: error("Couldn't make the clip's gallery entry")
        var published = false
        try {
            shot.update { it.copy(clip = it.clip?.copy(reservedVideo = uri.toString())) }
            val catalog = catalog()
            val spec = Spec(
                rawClip = shot.rawClip,
                audio = shot.audioPcm.takeIf { clip.hasAudio && it.length() > 0 },
                audioStartNs = clip.audioStartNs,
                audioRateHz = clip.audioRateHz,
                recipe = info.recipe,
                gateMm = clip.gate.mm,
                aspect = clip.aspect,
                maxFrames = null,
                poster = shot.poster,
                label = shot.id,
            )
            var persistedAt = 0L
            val encoded = store.openVideo(uri)?.use { pfd ->
                encode(spec, catalog, pfd.fileDescriptor, checkpoint, shouldStop = { false }) { done, total ->
                    onProgress(done, total)
                    val now = System.nanoTime()
                    if (now - persistedAt >= PERSIST_PROGRESS_NS || done == total) {
                        persistedAt = now
                        shot.update { it.copy(clip = it.clip?.copy(developFramesDone = done, developFramesTotal = total)) }
                    }
                }
            } ?: error("Couldn't open the clip's gallery entry")
            check(encoded.clean) { "The clip's MP4 didn't finish cleanly${encoded.failure?.let { ": $it" } ?: ""}" }
            val description = describe(catalog, info.recipe, spec, clip.gate, clip.fps)
            check(store.publishVideo(uri, encoded.width, encoded.height, encoded.durationMs, description)) { "Couldn't save the clip to the gallery" }
            published = true
            shot.update {
                it.copy(
                    developed = uri,
                    error = null,
                    needsDevelop = false,
                    clip = it.clip?.copy(
                        reservedVideo = null,
                        // A recording the app died in never recorded these: what developed says.
                        frames = it.clip.frames.takeIf { f -> f > 0 } ?: encoded.frames,
                        durationMs = it.clip.durationMs.takeIf { d -> d > 0L } ?: encoded.durationMs,
                        developFramesDone = encoded.totalFrames,
                        developFramesTotal = encoded.totalFrames,
                        outputWidth = encoded.width,
                        outputHeight = encoded.height,
                    ),
                )
            }
            // Published: only now may the RAW frames and sound go.
            val freed = shot.removeClipRaw()
            Log.i(TAG, "${shot.id}: published $uri (${encoded.width}×${encoded.height}, ${encoded.frames} frames, sound ${encoded.hasAudio}, negs median ${encoded.medianDevelopMs.toInt()} ms a frame, ${encoded.prefetched} prefetched); freed ${freed / 1_000_000} MB of RAW")
            return uri
        } finally {
            if (!published) {
                store.abandonVideo(uri)
                // Best effort: a failure here (a full disk) mustn't hide why the develop stopped.
                runCatching { shot.update { it.copy(clip = it.clip?.copy(reservedVideo = null)) } }
            }
        }
    }

    /**
     * The adb RAW clip develop (MainActivity's `silvr.clip`): a test clip's `.slvraw` on [options]'
     * film into `Movies/Silvr/`, full frame, no sound. Stops early, keeping what's encoded, once
     * [isShown] turns false. Returns the summary line.
     */
    suspend fun develop(clip: File, options: Options, isShown: () -> Boolean): String {
        val catalog = catalog()
        val name = "SILVR_RAW_${clip.nameWithoutExtension}-${options.film}.mp4"
        val uri = store.reserveVideo(name, System.currentTimeMillis()) ?: return "clip develop: MediaStore refused a gallery entry".also { Log.w(TAG, it) }
        var published = false
        if (options.restartsEngine) engine.session.withLock { engine.stop(); engine.profile = options.profile; engine.poolMib = options.poolMib }
        try {
            val spec = Spec(
                rawClip = clip, audio = null, audioStartNs = null, audioRateHz = null,
                recipe = Recipe(options.film, paper = options.paper), gateMm = options.gateMm, aspect = VideoAspect.FourThree,
                maxFrames = options.maxFrames, poster = null, label = clip.nameWithoutExtension,
                overlap = options.overlap, prefetch = options.prefetch, checksums = options.checksums,
            )
            val t0 = System.nanoTime()
            val encoded = store.openVideo(uri)?.use { encode(spec, catalog, it.fileDescriptor, {}, shouldStop = { !isShown() }) { _, _ -> } }
                ?: return "clip develop: couldn't open the gallery entry".also { Log.w(TAG, it) }
            published = encoded.frames > 0 && encoded.clean &&
                store.publishVideo(uri, encoded.width, encoded.height, encoded.durationMs, "Silvr RAW clip on ${options.film}")
            val seconds = (System.nanoTime() - t0) / 1e9
            return String.format(
                Locale.US,
                "clip develop done: %d of %d frames%s in %.1f s (%.2f s a frame; negs median %.0f ms; overlap %s, prefetch %s, %d prefetched%s%s), %d×%d, finished cleanly=%s, saved to %s",
                encoded.frames, encoded.totalFrames, if (encoded.frames < encoded.totalFrames) " (stopped: Silvr left the screen)" else "", seconds,
                seconds / encoded.frames.coerceAtLeast(1), encoded.medianDevelopMs, options.overlap, options.overlap && options.prefetch,
                encoded.prefetched, if (options.profile) ", GPU stages profiled" else "",
                options.poolMib?.let { ", GPU buffer pool $it MiB" } ?: "", encoded.width, encoded.height, encoded.clean,
                if (published) uri else "nowhere${encoded.failure?.let { " ($it)" } ?: ""}",
            ).also { Log.i(TAG, it) }
        } finally {
            if (!published) store.abandonVideo(uri)
            if (options.restartsEngine) {
                withContext(NonCancellable) { engine.session.withLock { engine.stop(); engine.profile = false; engine.poolMib = null } }
            }
        }
    }

    /**
     * Renders [spec]'s frames into an MP4 written to [fd], each frame prepared, rendered and
     * finished through a [ClipFramePipeline].
     */
    private suspend fun encode(
        spec: Spec,
        catalog: NegsCatalog,
        fd: FileDescriptor,
        checkpoint: suspend () -> Unit,
        shouldStop: () -> Boolean,
        onProgress: (done: Int, total: Int) -> Unit,
    ): Encoded {
        val glExecutor = Executors.newSingleThreadExecutor { Thread(it, "SilvrClipGl") }
        val gl = glExecutor.asCoroutineDispatcher()
        val work = File(context.cacheDir, "clip-develop/${spec.label}").apply { deleteRecursively(); mkdirs() }
        val out = Output()
        try {
            ClipReader(spec.rawClip).use { reader ->
                val h = reader.header
                require((0 until 9).all { h.colour.colorMatrix1[2 * it + 1] != 0 }) {
                    "${spec.rawClip.name} carries no colour data; record it with a clip format v3 build"
                }
                val frames = reader.frames.let { all -> spec.maxFrames?.let { all.take(it) } ?: all }
                require(frames.isNotEmpty()) { "${spec.rawClip.name} has no complete frames" }
                val stamps = frames.map { it.timestampNs }
                val pts = ClipFrames.presentationTimes(stamps)
                val durationNs = ClipFrames.durationNs(stamps, h.fps)
                val frameNs = 1_000_000_000L / h.fps.coerceAtLeast(1)
                val paper = ClipFrames.paper(spec.recipe, catalog)
                Log.i(TAG, "${spec.label}: develop start, ${frames.size} frames ${h.width}×${h.height} at ${h.fps} fps, ${spec.recipe.film} on $paper, ${spec.aspect.label}, gate ${spec.gateMm} mm, sound ${spec.audio != null}, overlap ${spec.overlap}, prefetch ${spec.overlap && spec.prefetch}")
                val generation = System.currentTimeMillis() * 1000
                // A frame that doesn't move time forward would be refused by the encoder: left out
                // before it's prepared, so negs never decodes it either.
                val order = frames.indices.filter { k ->
                    (pts[k] != null).also { if (!it) Log.w(TAG, "${spec.label}: frame ${frames[k].index} doesn't move time forward; skipped") }
                }
                var done = frames.size - order.size
                if (done > 0) onProgress(done, frames.size)
                val developMs = ArrayList<Double>(order.size)
                var prefetched = 0
                out.lastFinishedNs = System.nanoTime()
                val pipeline = ClipFramePipeline<Prepared, Developed>(
                    count = order.size,
                    overlap = spec.overlap,
                    prepare = { i ->
                        val k = order[i]
                        prepare(
                            reader, spec, catalog, frames[k], k, checkNotNull(pts[k]),
                            dng = File(work, "frame-${i % ClipFramePipeline.DNG_SLOTS}.dng"),
                            sourceGeneration = generation + k,
                        )
                    },
                    render = { i, current, next ->
                        val f0 = System.nanoTime()
                        val r = withEngineRetry(spec.label, current.frame.index) {
                            engine.render(
                                current.dng, spec.recipe.film, paper, current.params,
                                preview = File(work, "frame-${i % ClipFramePipeline.RGBA_SLOTS}.rgba"), limitPreview = false,
                                sourceGeneration = current.sourceGeneration, retainOutput = false,
                                prefetch = next?.takeIf { spec.prefetch }?.let { Prefetch(it.dng, it.sourceGeneration, it.params) },
                            )
                        }
                        val ms = (System.nanoTime() - f0) / 1e6
                        developMs += ms
                        if (r.prefetched) prefetched++
                        Developed(r, ms)
                    },
                    finish = { _, current, developed ->
                        finish(spec, out, fd, current, developed, frames.size, h.fps, stamps.first(), durationNs, frameNs)
                    },
                )
                pipeline.run(
                    prepareOn = Dispatchers.IO.limitedParallelism(1),
                    finishOn = gl,
                    proceed = { checkpoint(); !shouldStop() },
                ) { onProgress(++done, frames.size) }
                withContext(NonCancellable + gl) { out.target?.release() }
                out.target = null
                val enc = out.encoder ?: error("No frame of ${spec.rawClip.name} developed")
                val endNs = out.lastPtsNs + frameNs
                val sound = out.audio?.let { a -> runCatching { a.finish(ClipFrames.audioFrames(endNs)) }.isSuccess }
                val clean = enc.finish()
                out.encoder = null
                val median = developMs.sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }
                return Encoded(
                    width = enc.width,
                    height = enc.height,
                    frames = out.encodedFrames,
                    totalFrames = frames.size,
                    durationMs = endNs / 1_000_000L,
                    clean = clean && sound != false,
                    failure = enc.failure ?: if (sound == false) "the sound track didn't finish" else null,
                    hasAudio = sound == true,
                    medianDevelopMs = median,
                    prefetched = prefetched,
                )
            }
        } finally {
            withContext(NonCancellable) {
                runCatching { withContext(gl) { out.target?.release() } }
                runCatching { out.audio?.close() }
                runCatching { out.encoder?.finish() }
                glExecutor.shutdown()
                // A clip's thousands of renders leave the film chain's GPU buffers behind, and negs
                // may hold a prefetched frame: both go before the frames' files do.
                runCatching { engine.session.withLock { engine.releaseFilmCache() } }
                    .onSuccess { if (it > 0) Log.i(TAG, "${spec.label}: released ${it / 1_000_000} MB of negs' film cache") }
                work.deleteRecursively()
            }
        }
    }

    /** Reads frame [k] of the clip and writes it to [dng], with its params: what its render needs. */
    private fun prepare(
        reader: ClipReader,
        spec: Spec,
        catalog: NegsCatalog,
        frame: ClipReader.Frame,
        k: Int,
        ptsNs: Long,
        dng: File,
        sourceGeneration: Long,
    ): Prepared {
        val t0 = System.nanoTime()
        val h = reader.header
        val meta = reader.meta(frame)
        val written = ClipDng.writeWithFacts(h, meta, reader.mosaic(frame))
        dng.writeBytes(written.bytes)
        val gain = meta?.let { CameraController.postRawGainEv(it.iso, h.isoCeiling, it.boost) } ?: 0f
        val params = ClipFrames.params(spec.recipe, catalog, written.facts, gain, spec.gateMm, seed = k + 1)
        return Prepared(k, frame, ptsNs, dng, sourceGeneration, params, gain, (System.nanoTime() - t0) / 1e6)
    }

    /**
     * Draws [developed] into the encoder, stamped with [current]'s time, and feeds the sound up to
     * its end; the first frame makes the encoder, the poster and the sound track. On the GL thread.
     */
    private fun finish(
        spec: Spec,
        out: Output,
        fd: FileDescriptor,
        current: Prepared,
        developed: Developed,
        total: Int,
        fps: Int,
        firstFrameNs: Long,
        durationNs: Long,
        frameNs: Long,
    ) {
        val r = developed.rendered
        val f0 = System.nanoTime()
        val bytes = r.width * r.height * 4
        check(r.width > 0 && r.height > 0 && r.previewPath.length() >= bytes) {
            "frame ${current.frame.index}: negs wrote ${r.previewPath.length()} bytes for ${r.width}×${r.height}"
        }
        val buffer = out.pixels?.takeIf { it.capacity() == bytes }
            ?: ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder()).also { out.pixels = it }
        readInto(r.previewPath, buffer)
        val f1 = System.nanoTime()
        if (out.encoder == null) startOutput(spec, out, fd, buffer, r.width, r.height, fps, firstFrameNs, durationNs)
        check(r.width == out.frameW && r.height == out.frameH) { "frame ${current.frame.index} is ${r.width}×${r.height}, not ${out.frameW}×${out.frameH}" }
        val encoder = checkNotNull(out.encoder)
        // A failed encoder or muxer won't produce a clip: stop now rather than after every frame.
        encoder.failure?.let { error("the HEVC encoder failed at frame ${current.frame.index}: $it") }
        checkNotNull(out.target).draw(buffer, out.frameW, out.frameH, checkNotNull(out.uv), current.ptsNs)
        out.audio?.feedUntil(ClipFrames.audioFrames(current.ptsNs + frameNs))
        out.lastPtsNs = current.ptsNs
        out.encodedFrames++
        val f2 = System.nanoTime()
        val checksum = if (spec.checksums) {
            String.format(Locale.US, ", crc %08x", CRC32().apply { update(buffer.duplicate().apply { rewind() }) }.value)
        } else {
            ""
        }
        Log.i(
            TAG,
            String.format(
                Locale.US, "%s frame %d/%d (index %d): prepare %.0f ms, develop %.0f ms%s, read %.0f ms, draw %.0f ms, every %.0f ms, EV %.2f%s",
                spec.label, current.k + 1, total, current.frame.index, current.prepareMs, developed.ms, if (r.prefetched) " (prefetched)" else "",
                (f1 - f0) / 1e6, (f2 - f1) / 1e6, (f2 - out.lastFinishedNs) / 1e6, Recipe.RAW_CALIBRATION_EV + current.gainEv, checksum,
            ),
        )
        out.lastFinishedNs = f2
    }

    /** The first frame's [pixels] decide the encoder's size; makes it, the poster, the sound track and the GL target. */
    private fun startOutput(
        spec: Spec,
        out: Output,
        fd: FileDescriptor,
        pixels: ByteBuffer,
        frameW: Int,
        frameH: Int,
        fps: Int,
        firstFrameNs: Long,
        durationNs: Long,
    ) {
        out.frameW = frameW
        out.frameH = frameH
        val rules = VideoEncoder.hevcRules()
        val (cropW, cropH) = spec.aspect.outputSize(frameW, frameH, rules.widthAlignment, rules.heightAlignment)
        val crop = spec.aspect.uvCropBounds(frameW, frameH, cropW, cropH)
        out.uv = ClipFrames.uvMatrix(crop)
        val (outW, outH) = ClipFrames.fitEncoderSize(cropW, cropH, rules.widthAlignment, rules.heightAlignment, rules.supported)
        spec.poster?.let { runCatching { savePoster(pixels, frameW, frameH, crop, it) }.onFailure { e -> Log.w(TAG, "${spec.label}: no poster", e) } }
        val audio = spec.audio?.let { openAudio(spec, it, firstFrameNs, durationNs) }
        out.audio = audio
        val enc = VideoEncoder(
            outW, outH, fps, VideoStocks.bitrateFor(outW, outH, fps), 0, fd,
            audioFormat = audio?.format, codecName = rules.codecName,
        )
        out.encoder = enc
        audio?.attach(enc)
        out.target = GlTarget(context, enc)
        Log.i(TAG, "${spec.label}: ${frameW}×$frameH frames → ${outW}×$outH MP4 (crop ${cropW}×$cropH) on ${enc.codecName}, ${VideoStocks.bitrateFor(outW, outH, fps) / 1_000_000} Mbps, sound ${audio != null}")
    }

    /**
     * [block] under the engine's session, and once more after restarting the engine if it
     * stopped (crashed, or killed for memory). The session is held across both, so a still or the
     * editor never starts a fresh engine that the restart would then kill; an error the engine
     * answered fails the frame without a restart.
     */
    private suspend fun <T> withEngineRetry(label: String, frameIndex: Int, block: suspend () -> T): T = engine.session.withLock {
        try {
            block()
        } catch (e: EngineException) {
            if (!e.stopped) throw e
            Log.w(TAG, "$label frame $frameIndex: the engine stopped, restarting it and trying again", e)
            engine.stop()
            block()
        }
    }

    /** Reads the RGBA8 frame negs wrote into [buffer] (rewound for reading). */
    private fun readInto(file: File, buffer: ByteBuffer) {
        buffer.clear()
        FileInputStream(file).channel.use { channel ->
            while (buffer.hasRemaining()) if (channel.read(buffer) < 0) break
        }
        check(!buffer.hasRemaining()) { "${file.name} is short of a whole frame" }
        buffer.flip()
    }

    /** The developed first frame, cropped like the MP4, as the clip's tile. */
    private fun savePoster(pixels: ByteBuffer, width: Int, height: Int, crop: FloatArray, file: File) {
        val full = createBitmap(width, height)
        try {
            full.copyPixelsFromBuffer(pixels.duplicate().apply { rewind() })
            val x = (crop[0] * width).toInt().coerceIn(0, width - 1)
            val y = (crop[1] * height).toInt().coerceIn(0, height - 1)
            val w = ((crop[2] - crop[0]) * width).toInt().coerceIn(1, width - x)
            val h = ((crop[3] - crop[1]) * height).toInt().coerceIn(1, height - y)
            val cropped = Bitmap.createBitmap(full, x, y, w, h)
            try {
                val temp = File(file.parentFile, "${file.name}.tmp")
                temp.outputStream().use { cropped.compress(Bitmap.CompressFormat.JPEG, POSTER_QUALITY, it) }
                if (!temp.renameTo(file)) {
                    file.delete()
                    temp.renameTo(file)
                }
            } finally {
                if (cropped !== full) cropped.recycle()
            }
        } finally {
            full.recycle()
        }
    }

    /**
     * The clip's sound on the video's clock (sample 0 at [firstFrameNs], frame 0's sensor time),
     * with its AAC encoder primed; null if it can't be had, and the clip is muxed silent.
     */
    private fun openAudio(spec: Spec, pcm: File, firstFrameNs: Long, durationNs: Long): ClipAudio? {
        var input: FileInputStream? = null
        var aac: AacEncoder? = null
        return try {
            val timeline = AudioSync.timelineFor(spec.audioStartNs, firstFrameNs, spec.audioRateHz, durationNs)
            val stream = FileInputStream(pcm).also { input = it }
            val pcmTimeline = PcmTimeline(
                PcmTimeline.streamSource(stream.buffered(1 shl 16)),
                sourceFrames = pcm.length() / AudioSync.FRAME_BYTES,
                start = timeline.startFrame,
                step = timeline.step,
                outputFrames = ClipFrames.audioFrames(durationNs),
            )
            val encoder = AacEncoder(AudioSync.SAMPLE_RATE, AudioSync.CHANNEL_COUNT, AUDIO_BITRATE).also { aac = it }
            Log.i(TAG, "${spec.label}: sound starts at recorded frame ${"%.1f".format(Locale.US, timeline.startFrame)}, step ${"%.7f".format(Locale.US, timeline.step)}")
            val audio = ClipAudio(pcmTimeline, stream, encoder)
            if (audio.prime()) {
                audio
            } else {
                Log.w(TAG, "${spec.label}: the AAC encoder gave no format; muxing without sound")
                audio.close()
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "${spec.label}: no sound track", e)
            runCatching { aac?.close() }
            runCatching { input?.close() }
            null
        }
    }

    private fun describe(catalog: NegsCatalog, recipe: Recipe, spec: Spec, gate: VideoGate, fps: Int): String {
        val film = catalog.profiles[recipe.film]?.name ?: recipe.film
        val paperId = ClipFrames.paper(recipe, catalog)
        val printed = if (catalog.positive(recipe.film)) "scanned" else "on ${catalog.profiles[paperId]?.name ?: paperId}"
        return "$film $printed · ${gate.label} · ${spec.aspect.label} · $fps fps · Silvr (negs film engine)"
    }

    /**
     * A clip's sound: read off its [PcmTimeline], AAC-encoded, and written into the MP4 once the
     * encoder exists ([attach]); what comes out before then (while priming) is held.
     */
    private class ClipAudio(
        private val timeline: PcmTimeline,
        private val input: Closeable,
        private val aac: AacEncoder,
    ) : Closeable {
        private class Held(val data: ByteBuffer, val ptsUs: Long, val flags: Int)

        private val pcm = ShortArray(AacEncoder.INPUT_FRAMES * AudioSync.CHANNEL_COUNT)
        private val held = ArrayList<Held>()
        private var encoder: VideoEncoder? = null
        private val sink = AacEncoder.Sink { data, ptsUs, flags ->
            val e = encoder
            if (e != null) {
                e.writeAudio(data, ptsUs, flags)
            } else {
                val copy = ByteBuffer.allocate(data.remaining()).put(data.duplicate()).apply { flip() }
                held += Held(copy, ptsUs, flags)
            }
        }

        /** The AAC track's format, once [prime] got it. */
        val format: MediaFormat? get() = aac.outputFormat

        /** Feeds up to a second of sound, then waits, until the encoder reports its format; false if it never does. */
        fun prime(): Boolean {
            while (aac.outputFormat == null && timeline.produced < AudioSync.SAMPLE_RATE) {
                if (!feed(AacEncoder.INPUT_FRAMES.toLong())) break
            }
            // The codec runs in its own process: its format may come only after a wait.
            return aac.outputFormat != null || aac.awaitFormat(sink)
        }

        fun attach(target: VideoEncoder) {
            encoder = target
            held.forEach { target.writeAudio(it.data, it.ptsUs, it.flags) }
            held.clear()
        }

        /** Encodes the sound up to output frame [frame] (the end of the latest video frame). */
        fun feedUntil(frame: Long) {
            while (timeline.produced < frame) {
                if (!feed(frame - timeline.produced)) return
            }
        }

        /** Encodes the rest up to [frame] and ends the track. Throws if the encoder didn't end it. */
        fun finish(frame: Long) {
            feedUntil(frame)
            aac.finish(sink)
            check(aac.ended) { "the AAC encoder didn't drain" }
        }

        private fun feed(limit: Long): Boolean {
            val n = timeline.read(pcm, minOf(AacEncoder.INPUT_FRAMES.toLong(), limit).toInt())
            if (n <= 0) return false
            aac.encode(pcm, n, sink)
            return true
        }

        override fun close() {
            runCatching { aac.close() }
            runCatching { input.close() }
        }
    }

    /** The encoder's input surface as an EGL target with a textured quad; made, used and released on the GL thread. */
    private class GlTarget(context: Context, private val encoder: VideoEncoder) {
        private val egl = EglCore()
        private val surface: EGLSurface
        private val blit: Program
        private val quad: FullscreenQuad
        private val texture: Int
        private var textureW = 0
        private var textureH = 0
        private var lastUv: FloatArray? = null
        private var released = false

        init {
            // A setup that fails partway releases the EGL context it made: the caller gets no target to release.
            var madeSurface: EGLSurface? = null
            try {
                madeSurface = egl.createWindowSurface(encoder.inputSurface)
                surface = madeSurface
                egl.makeCurrent(surface)
                blit = ShaderSource(context).program("blit.frag")
                quad = FullscreenQuad()
                texture = newTexture2D()
                blit.use()
                blit.setInt("uTex", 0)
            } catch (e: Throwable) {
                madeSurface?.let { runCatching { egl.releaseSurface(it) } }
                runCatching { egl.release() }
                throw e
            }
        }

        /** Draws the RGBA8 frame in [pixels] (rows top-down) through [uv] into the encoder, stamped [ptsNs]. */
        fun draw(pixels: ByteBuffer, width: Int, height: Int, uv: FloatArray, ptsNs: Long) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
            pixels.rewind()
            if (width != textureW || height != textureH) {
                GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, width, height, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
                textureW = width
                textureH = height
            } else {
                GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
            }
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, encoder.width, encoder.height)
            if (lastUv !== uv) {
                blit.setMat4("uUvMatrix", uv)
                lastUv = uv
            }
            quad.draw()
            EGLExt.eglPresentationTimeANDROID(egl.display, surface, ptsNs)
            check(egl.swap(surface)) { "eglSwapBuffers into the encoder failed" }
        }

        fun release() {
            if (released) return
            released = true
            deleteTexture(texture)
            blit.release()
            quad.release()
            egl.releaseSurface(surface)
            egl.release()
        }
    }

    private companion object {
        const val TAG = "SilvrClip"
        const val AUDIO_BITRATE = 192_000
        const val POSTER_QUALITY = 90
        /** How often a develop's progress is written to the clip's info (a kill resumes from scratch anyway). */
        const val PERSIST_PROGRESS_NS = 2_000_000_000L
    }
}
