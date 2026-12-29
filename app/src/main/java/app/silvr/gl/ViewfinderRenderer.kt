package app.silvr.gl

import android.content.Context
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Choreographer
import android.view.Surface
import android.view.TextureView
import app.silvr.film.FilmStock
import app.silvr.film.Lut
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class RenderState(
    val stock: FilmStock? = null,
    /** The stock's look; loaded on the GL thread when its key changes. */
    val lut: Lut? = null,
    val develop: DevelopSettings = DevelopSettings(),
    /** The viewfinder in window px. */
    val frame: RectF = RectF(),
    /** Show the camera's own image instead of the film look. */
    val compare: Boolean = false,
    /** Internal resolution scale; drops when the phone runs hot. */
    val quality: Float = 1f,
    /** Sample a downscaled histogram of the live rendered viewfinder. */
    val showHistogram: Boolean = false,
    /** Periodically sample pre-film camera scene contrast/saturation for the stock advisor. */
    val analyzeScene: Boolean = false,
    /** Draw diagonal amber warning stripes over near-white clipped highlights. */
    val highlightWarning: Boolean = false,
    /** Draw subtle edge-highlight focus peaking when focus peaking is enabled. */
    val focusPeak: Boolean = false,
    val focusAccentR: Float = 0.95f,
    val focusAccentG: Float = 0.56f,
    val focusAccentB: Float = 0.21f,
)

/**
 * Owns the GL thread. Each frame: develop the camera frame through the film pipeline, then draw it
 * into the viewfinder's TextureView with black around the frame.
 */
class ViewfinderRenderer(private val context: Context) : TextureView.SurfaceTextureListener {

    /** Invoked on the render thread every ~120 ms when [RenderState.showHistogram] is active. */
    @Volatile var onLumaStats: ((LumaStats) -> Unit)? = null

    /** Invoked every ~700 ms with pre-film scene metrics when [RenderState.analyzeScene] is active. */
    @Volatile var onSceneTone: ((SceneToneStats) -> Unit)? = null

    private val thread = HandlerThread("SilvrRender").apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile private var state = RenderState()

    /** The preview → develop colour correction, set per frame by the camera (CameraColor). */
    @Volatile var cameraColor: FloatArray = app.silvr.film.CameraColor.IDENTITY

    /**
     * How the camera's frames are encoded, set by the camera on bind: null for the usual sRGB, or
     * 10-bit HLG read one of two ways (the adb `debug.silvr.preview_hdr` test).
     */
    @Volatile var sourceHlg: HlgSource? = null

    /** The linear level HLG's reference white lands on ([FilmPipeline.hlgGain]). */
    @Volatile var hlgGain: Float = app.silvr.film.Hlg.referenceWhiteGain.toFloat()

    @Volatile private var stateVersion = 0

    fun update(transform: (RenderState) -> RenderState) {
        synchronized(this) {
            state = transform(state)
            stateVersion++
        }
    }

    // Everything below is touched only on the GL thread.
    private lateinit var egl: EglCore
    private lateinit var offscreen: EGLSurface
    private var window: EGLSurface? = null
    private var windowSurface: Surface? = null
    private val released = AtomicBoolean(false)
    private var width = 0
    private var height = 0

    private lateinit var shaders: ShaderSource
    private lateinit var film: FilmPipeline
    /** The HLG reading [film] was built for. */
    private var filmHlg: HlgSource? = null
    private var yuvTarget = false
    private lateinit var composite: Program
    private lateinit var blit: Program
    private lateinit var quad: FullscreenQuad

    /** The adb video test's recording while one runs (docs/plan-video-test.md). */
    private var video: VideoRecording? = null
    private val videoSlot = TargetSlot()
    /** A recorded frame is waiting to be shown in the viewfinder. */
    private var videoFresh = false
    private val uprightMatrix = FloatArray(16)
    private val videoMatrix = FloatArray(16)
    private val sceneSlot = TargetSlot()
    private val blackSlot = TargetSlot()
    private val meterSlot = TargetSlot()
    private val meterPbo = AsyncPboReader(METER_WIDTH, METER_HEIGHT)
    private var lastMeterNs = 0L
    private val preSceneSlot = TargetSlot()
    private val scenePbo = AsyncPboReader(SCENE_WIDTH, SCENE_HEIGHT)
    private var lastSceneNs = 0L

    // Scratch objects confined to the GL thread (zero per-frame heap allocations in 60 fps render).
    private val renderFrame = RectF()
    private val cropScratch = FloatArray(16)
    private val tmpMatrixScratch = FloatArray(16)

    private var cameraTexture = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var cameraSurface: Surface? = null
    private var bufferWidth = 1
    private var bufferHeight = 1
    @Volatile private var rotationDegrees = 0
    /** The camera already rotated (and for the front camera, mirrored) the buffer via its transform. */
    @Volatile private var producerTransform = true
    private var mirror = false
    @Volatile private var frameAvailable = false
    private var cameraFrames = 0
    private val stMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val srcMatrix = FloatArray(16)

    private var choreographer: Choreographer? = null
    private var running = false
    private var lastStateVersion = -1

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            choreographer?.postFrameCallback(this)
            renderIfNeeded()
        }
    }

    init {
        handler.post {
            egl = EglCore()
            offscreen = egl.createOffscreenSurface()
            egl.makeCurrent(offscreen)
            shaders = ShaderSource(context)
            film = FilmPipeline(shaders, camera = true)
            val extensions = GLES30.glGetString(GLES30.GL_EXTENSIONS).orEmpty()
            yuvTarget = "GL_EXT_YUV_target" in extensions
            android.util.Log.i(
                "SilvrGl",
                "GL ${GLES30.glGetString(GLES30.GL_RENDERER)}: GL_EXT_YUV_target=$yuvTarget, " +
                    "GL_EXT_disjoint_timer_query=${"GL_EXT_disjoint_timer_query" in extensions}",
            )
            composite = shaders.program("composite.frag")
            blit = shaders.program("blit.frag")
            quad = FullscreenQuad()
            choreographer = Choreographer.getInstance()
        }
    }

    // region TextureView lifecycle (main thread)

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, w: Int, h: Int) {
        if (released.get()) return
        val surface = Surface(texture)
        val posted = handler.post {
            if (released.get()) {
                surface.release()
                return@post
            }
            window?.let { egl.releaseSurface(it) }
            windowSurface?.release()
            windowSurface = surface
            val win = egl.createWindowSurface(surface)
            window = win
            egl.makeCurrent(win)
            width = w
            height = h
            running = true
            lastStateVersion = -1
            choreographer?.removeFrameCallback(frameCallback)
            choreographer?.postFrameCallback(frameCallback)
        }
        if (!posted) surface.release()
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, w: Int, h: Int) {
        if (released.get()) return
        handler.post {
            if (released.get()) return@post
            width = w
            height = h
            lastStateVersion = -1
        }
    }

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        if (released.get()) return true
        val done = CountDownLatch(1)
        val posted = handler.post {
            try {
                if (!released.get()) {
                    running = false
                    choreographer?.removeFrameCallback(frameCallback)
                    egl.makeCurrent(offscreen)
                    meterPbo.discardPending()
                    scenePbo.discardPending()
                    window?.let { egl.releaseSurface(it) }
                    window = null
                    windowSurface?.release()
                    windowSurface = null
                }
            } finally {
                done.countDown()
            }
        }
        if (posted) done.await(1, TimeUnit.SECONDS)
        return true
    }

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit

    // endregion

    /** Allocates a Surface backed by our external OES texture for Camera2 preview output. */
    suspend fun prepareCameraSurface(
        width: Int,
        height: Int,
        front: Boolean,
        sensorOrientation: Int,
    ): Surface = suspendCancellableCoroutine { done ->
        if (released.get()) {
            done.cancel()
            return@suspendCancellableCoroutine
        }
        val posted = handler.post {
            if (released.get() || !done.isActive) {
                done.cancel()
                return@post
            }
            releaseCameraSurfaceNow()
            val texture = newExternalTexture()
            val st = SurfaceTexture(texture)
            st.setDefaultBufferSize(width, height)
            st.setOnFrameAvailableListener({
                frameAvailable = true
                // While the video test records, every camera frame renders as it arrives, not on vsync.
                if (video != null) renderVideoFrame()
            }, handler)
            val surface = Surface(st)
            surfaceTexture = st
            cameraTexture = texture
            cameraSurface = surface
            bufferWidth = width
            bufferHeight = height
            rotationDegrees = ((sensorOrientation % 360) + 360) % 360
            producerTransform = true
            mirror = front
            cameraFrames = 0
            if (done.isActive) done.resume(surface) else releaseCameraSurfaceNow()
        }
        if (!posted) done.cancel()
    }

    /** Releases the active Camera2 Surface/SurfaceTexture after the CaptureSession has closed. */
    fun releaseCameraSurface() {
        if (released.get()) return
        handler.post { if (!released.get()) releaseCameraSurfaceNow() }
    }

    private fun releaseCameraSurfaceNow() {
        cameraSurface?.release()
        cameraSurface = null
        surfaceTexture?.release()
        surfaceTexture = null
        if (cameraTexture != 0) {
            deleteTexture(cameraTexture)
            cameraTexture = 0
        }
        frameAvailable = false
        cameraFrames = 0
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        handler.post {
            running = false
            choreographer?.removeFrameCallback(frameCallback)
            video?.let { rec ->
                video = null
                egl.makeCurrent(offscreen)
                rec.release()
                egl.makeCurrent(offscreen)
            }
            egl.makeCurrent(offscreen)
            releaseCameraSurfaceNow()
            meterPbo.release()
            scenePbo.release()
            film.release(); composite.release(); blit.release(); quad.release()
            sceneSlot.release(); blackSlot.release(); meterSlot.release(); preSceneSlot.release(); videoSlot.release()
            window?.let { egl.releaseSurface(it) }
            window = null
            windowSurface?.release()
            windowSurface = null
            egl.releaseSurface(offscreen)
            egl.release()
            thread.quitSafely()
        }
    }

    private fun renderIfNeeded() {
        val win = window ?: return
        if (width == 0 || height == 0) return
        if (video != null) {
            // The recording latches camera frames itself; the viewfinder shows what it recorded.
            val stv = stateVersion
            if (!videoFresh && stv == lastStateVersion) return
            videoFresh = false
            lastStateVersion = stv
            renderVideoPreview(win)
            return
        }
        var fresh = false
        val st = surfaceTexture
        if (frameAvailable && st != null) {
            frameAvailable = false
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
            cameraFrames++
            fresh = true
        }
        // Poll any in-flight async PBO readbacks even when no new camera frame arrived so
        // histogram / advisor stats are delivered on the very next vsync without stalling.
        pollPendingReadbacks()
        val stv = stateVersion
        if (!fresh && stv == lastStateVersion) return
        lastStateVersion = stv
        render(win)
    }

    private fun pollPendingReadbacks() {
        val s = state
        if (s.showHistogram) {
            meterPbo.pollReady()?.let { bytes ->
                onLumaStats?.invoke(LumaAnalyzer.analyzeRgbaBytes(bytes, METER_WIDTH * METER_HEIGHT))
            }
        } else if (meterPbo.hasPending) {
            meterPbo.discardPending()
        }
        if (s.analyzeScene && s.quality >= 0.85f && onSceneTone != null) {
            scenePbo.pollReady()?.let { bytes ->
                onSceneTone?.invoke(LumaAnalyzer.analyzeSceneRgbaBytes(bytes, SCENE_WIDTH * SCENE_HEIGHT))
            }
        } else if (scenePbo.hasPending) {
            scenePbo.discardPending()
        }
    }

    /**
     * Rebuilds [film] when the camera's encoding ([sourceHlg]) changes. Without GL_EXT_YUV_target
     * the raw Y'CbCr reading falls back to the sampler's; a pipeline that won't compile falls back
     * to the sRGB one, logged.
     */
    private fun ensureFilm() {
        val asked = sourceHlg
        val wanted = if (asked == HlgSource.Yuv && !yuvTarget) HlgSource.Sampler else asked
        if (wanted == filmHlg) {
            film.hlgGain = hlgGain
            return
        }
        film.release()
        film = runCatching { FilmPipeline(shaders, camera = true, hlg = wanted) }
            .onSuccess {
                android.util.Log.i(
                    "SilvrGl",
                    "film source: ${wanted?.let { "HLG through the ${if (it == HlgSource.Yuv) "raw Y'CbCr (GL_EXT_YUV_target)" else "external sampler"}, gain $hlgGain" } ?: "sRGB"}" +
                        if (asked != wanted) " (asked $asked; GL_EXT_YUV_target missing)" else "",
                )
            }
            .getOrElse {
                android.util.Log.w("SilvrGl", "film source: HLG pipeline $wanted failed, showing the frames as sRGB", it)
                FilmPipeline(shaders, camera = true)
            }
        film.hlgGain = hlgGain
        filmHlg = wanted
    }

    private fun render(win: EGLSurface) {
        val now = System.nanoTime()
        val s = state
        val stock = s.stock
        ensureFilm()
        s.lut?.let { if (film.loadedLutKey != it.key) film.setLut(it) }

        renderFrame.set(s.frame)
        val hasContent = stock != null && film.loadedLutKey != null && surfaceTexture != null && cameraFrames > 0 && renderFrame.width() > 1f
        val content: RenderTarget = when {
            hasContent -> {
                val longSide = max(renderFrame.width(), renderFrame.height())
                val scale = min(s.quality, MAX_SCENE_LONG_SIDE / longSide)
                val target = sceneSlot.get((renderFrame.width() * scale).roundToInt(), (renderFrame.height() * scale).roundToInt())
                cameraMatrix(renderFrame.width() / renderFrame.height(), srcMatrix)
                film.render(
                    stock, cameraTexture, srcMatrix, s.develop, target, cameraFrames, s.compare,
                    // Unprocessed means the camera's own preview.
                    if (s.compare) app.silvr.film.CameraColor.IDENTITY else cameraColor,
                )
                target
            }
            else -> blackSlot.get(2, 2).also {
                it.bind()
                GLES30.glClearColor(0f, 0f, 0f, 1f)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            }
        }
        if (hasContent && s.showHistogram) {
            if (now - lastMeterNs >= METER_INTERVAL_NS) {
                lastMeterNs = now
                meterSlot.get(METER_WIDTH, METER_HEIGHT).bind()
                composite.use()
                composite.texture("uScene", 0, content.texture)
                composite.set("uScreen", METER_WIDTH.toFloat(), METER_HEIGHT.toFloat())
                composite.set("uFrame", 0f, 0f, METER_WIDTH.toFloat(), METER_HEIGHT.toFloat())
                composite.set("uHighlightWarn", 0f)
                composite.set("uTime", 0f)
                composite.set("uFocusPeak", 0f)
                composite.set("uFocusAccent", s.focusAccentR, s.focusAccentG, s.focusAccentB)
                quad.draw()
                // Enqueue async DMA into PBO (returns non-null immediately only on sync fallback).
                meterPbo.enqueueFromBoundFbo()?.let { bytes ->
                    onLumaStats?.invoke(LumaAnalyzer.analyzeRgbaBytes(bytes, METER_WIDTH * METER_HEIGHT))
                }
            }
        }
        if (hasContent && s.analyzeScene && s.quality >= 0.85f && onSceneTone != null) {
            if (now - lastSceneNs >= SCENE_INTERVAL_NS && (!s.showHistogram || now - lastMeterNs > 30_000_000L)) {
                lastSceneNs = now
                val preTarget = preSceneSlot.get(SCENE_WIDTH, SCENE_HEIGHT)
                film.render(
                    stock,
                    cameraTexture,
                    srcMatrix,
                    s.develop,
                    preTarget,
                    cameraFrames,
                    compare = true,
                    camera = app.silvr.film.CameraColor.IDENTITY,
                )
                preTarget.bind()
                scenePbo.enqueueFromBoundFbo()?.let { bytes ->
                    onSceneTone?.invoke(LumaAnalyzer.analyzeSceneRgbaBytes(bytes, SCENE_WIDTH * SCENE_HEIGHT))
                }
            }
        }
        if (renderFrame.width() < 1f || renderFrame.height() < 1f) {
            renderFrame.set(0f, 0f, width.toFloat(), height.toFloat())
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, width, height)
        composite.use()
        composite.texture("uScene", 0, content.texture)
        composite.set("uScreen", width.toFloat(), height.toFloat())
        composite.setRect("uFrame", renderFrame)
        composite.set("uHighlightWarn", if (hasContent && s.highlightWarning && !s.compare) 1f else 0f)
        composite.set("uTime", ((now / 1_000_000L) % 100_000L) / 1000f)
        composite.set("uFocusPeak", if (hasContent && !s.compare && s.focusPeak) 1f else 0f)
        composite.set("uFocusAccent", s.focusAccentR, s.focusAccentG, s.focusAccentB)
        quad.draw()
        egl.swap(win)
    }

    // region adb video test (docs/plan-video-test.md)

    /**
     * Starts recording every camera frame into [encoder]: through the film pass, or the camera's
     * own image when [film] is false (the control run). The encoder's frame is the camera buffer's
     * landscape size, stored rotated so it plays upright as held (portrait). False if no stock is
     * loaded or the encoder's surface can't be made.
     */
    suspend fun startVideo(encoder: VideoEncoder, fps: Int, film: Boolean, label: String): Boolean =
        suspendCancellableCoroutine { done ->
            val posted = handler.post {
                val ok = runCatching {
                    check(!released.get()) { "renderer released" }
                    check(video == null) { "already recording" }
                    checkNotNull(state.stock) { "no film stock loaded" }
                    video = VideoRecording(context, egl, encoder, fps, film, label)
                    egl.makeCurrent(window ?: offscreen)
                }.onFailure { android.util.Log.w("SilvrVideo", "video test: can't start recording", it) }.isSuccess
                if (done.isActive) done.resume(ok)
            }
            if (!posted) done.resume(false)
        }

    /** Stops the recording (the encoder gets no more frames) and returns its summary line, or null if none ran. */
    suspend fun stopVideo(): String? = suspendCancellableCoroutine { done ->
        val posted = handler.post {
            val rec = video
            var summary: String? = null
            if (rec != null) {
                video = null
                summary = rec.summary()
                rec.release()
                egl.makeCurrent(window ?: offscreen)
                videoSlot.release()
                lastStateVersion = -1
            }
            if (done.isActive) done.resume(summary)
        }
        if (!posted) done.resume(null)
    }

    /** Latches the camera frame, develops it at the encoder's size, and hands it to the encoder stamped with its own time. */
    private fun renderVideoFrame() {
        val rec = video ?: return
        val st = surfaceTexture ?: return
        if (!frameAvailable) return
        frameAvailable = false
        val t0 = System.nanoTime()
        st.updateTexImage()
        st.getTransformMatrix(stMatrix)
        cameraFrames++
        val timestamp = st.timestamp
        rec.onCameraFrame(timestamp)

        val s = state
        val stock = s.stock
        ensureFilm()
        s.lut?.let { if (film.loadedLutKey != it.key) film.setLut(it) }
        if (stock == null || film.loadedLutKey == null) {
            rec.onSkipped()
            return
        }
        val target = videoSlot.get(rec.width, rec.height)
        // Encoded uv -> upright (portrait) uv: the stored frame turns 90° clockwise to stand up.
        cameraMatrix(rec.height.toFloat() / rec.width, uprightMatrix)
        Matrix.multiplyMM(videoMatrix, 0, uprightMatrix, 0, cachedRotationMatrix(270), 0)
        rec.beginGpu()
        film.render(
            stock, cameraTexture, videoMatrix, s.develop, target, cameraFrames,
            compare = !rec.film,
            camera = if (rec.film) cameraColor else app.silvr.film.CameraColor.IDENTITY,
        )
        rec.endGpu()

        egl.makeCurrent(rec.surface)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, rec.width, rec.height)
        blit.use()
        blit.texture("uTex", 0, target.texture)
        blit.setMat4("uUvMatrix", IDENTITY4)
        quad.draw()
        EGLExt.eglPresentationTimeANDROID(egl.display, rec.surface, timestamp)
        egl.swap(rec.surface)
        egl.makeCurrent(window ?: offscreen)
        rec.onRendered(System.nanoTime() - t0)
        videoFresh = true
    }

    /** The last recorded frame, upright and letterboxed inside the viewfinder's frame. */
    private fun renderVideoPreview(win: EGLSurface) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        val recorded = videoSlot.target
        if (recorded != null) {
            val f = state.frame
            if (f.width() >= 1f && f.height() >= 1f) {
                renderFrame.set(f)
            } else {
                renderFrame.set(0f, 0f, width.toFloat(), height.toFloat())
            }
            // Window px have a top-left origin; GL viewports a bottom-left one.
            val fit = app.silvr.camera.VideoTest.letterbox(
                renderFrame.left, renderFrame.top, renderFrame.right, renderFrame.bottom, recorded.height.toFloat() / recorded.width,
            )
            GLES30.glViewport(
                fit[0].roundToInt(), (height - fit[3]).roundToInt(),
                (fit[2] - fit[0]).roundToInt(), (fit[3] - fit[1]).roundToInt(),
            )
            blit.use()
            blit.texture("uTex", 0, recorded.texture)
            blit.setMat4("uUvMatrix", cachedRotationMatrix(90))
            quad.draw()
        }
        egl.swap(win)
    }

    // endregion

    /**
     * Output uv (portrait frame, bottom-left origin) -> camera texture coordinates: centre crop to
     * the frame's aspect, then the SurfaceTexture's transform. When the camera applied its own
     * transform (Camera2 does for SurfaceTexture outputs), that matrix already rotates the sensor
     * image upright and mirrors the front camera; otherwise we rotate and mirror here.
     */
    private fun cameraMatrix(frameAspect: Float, out: FloatArray) {
        val rot = ((rotationDegrees % 360) + 360) % 360
        val upright = if (rot == 90 || rot == 270) bufferHeight.toFloat() / bufferWidth else bufferWidth.toFloat() / bufferHeight
        val sx = if (frameAspect < upright) frameAspect / upright else 1f
        val sy = if (frameAspect < upright) 1f else upright / frameAspect
        val ownTransform = !producerTransform
        Matrix.setIdentityM(cropScratch, 0)
        Matrix.translateM(cropScratch, 0, 0.5f, 0.5f, 0f)
        Matrix.scaleM(cropScratch, 0, if (mirror && ownTransform) -sx else sx, sy, 1f)
        Matrix.translateM(cropScratch, 0, -0.5f, -0.5f, 0f)
        Matrix.multiplyMM(tmpMatrixScratch, 0, cachedRotationMatrix(if (ownTransform) rot else 0), 0, cropScratch, 0)
        Matrix.multiplyMM(out, 0, stMatrix, 0, tmpMatrixScratch, 0)
    }

    private fun Program.setRect(uniform: String, r: RectF) = set(uniform, r.left, r.top, r.right, r.bottom)

    companion object {
        private const val MAX_SCENE_LONG_SIDE = 1600f
        private const val METER_WIDTH = 48
        private const val METER_HEIGHT = 48
        private const val METER_INTERVAL_NS = 120_000_000L
        private const val SCENE_WIDTH = 24
        private const val SCENE_HEIGHT = 24
        private const val SCENE_INTERVAL_NS = 700_000_000L
        private val IDENTITY4 = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
        private val ROTATION_90 = buildRotationMatrix(90)
        private val ROTATION_180 = buildRotationMatrix(180)
        private val ROTATION_270 = buildRotationMatrix(270)

        private fun buildRotationMatrix(degrees: Int): FloatArray {
            val m = FloatArray(16)
            Matrix.setIdentityM(m, 0)
            // Column-major: m[0] m[4] m[12] is the first output row (u), m[1] m[5] m[13] the second (v).
            when (degrees) {
                90 -> { m[0] = 0f; m[4] = -1f; m[12] = 1f; m[1] = 1f; m[5] = 0f; m[13] = 0f }   // u' = 1 - v, v' = u
                180 -> { m[0] = -1f; m[12] = 1f; m[5] = -1f; m[13] = 1f }                       // u' = 1 - u, v' = 1 - v
                270 -> { m[0] = 0f; m[4] = 1f; m[12] = 0f; m[1] = -1f; m[5] = 0f; m[13] = 1f }  // u' = v, v' = 1 - u
            }
            return m
        }

        private fun cachedRotationMatrix(degrees: Int): FloatArray = when (degrees) {
            90 -> ROTATION_90
            180 -> ROTATION_180
            270 -> ROTATION_270
            else -> IDENTITY4
        }

        /** Display uv -> upright-buffer uv for a buffer that needs [degrees] clockwise to stand up. */
        fun rotationMatrix(degrees: Int): FloatArray = cachedRotationMatrix(degrees).copyOf()
    }
}
