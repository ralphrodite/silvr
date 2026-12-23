package app.silvr.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Rational
import android.util.Size
import android.view.Surface
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import app.silvr.capture.Shot
import app.silvr.capture.mirrorTiffOrientation
import app.silvr.film.CameraColor
import app.silvr.film.DngColor
import app.silvr.film.IlluminantCalibration
import app.silvr.film.LabWhiteBalance
import app.silvr.film.VideoAspect
import app.silvr.film.VideoStocks
import app.silvr.gl.ViewfinderRenderer
import app.silvr.sound.ShutterTiming
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.roundToInt
import kotlin.math.roundToLong

enum class FlashMode { Off, Auto, On }

private typealias ActiveCapture = CaptureCoordinator<Image, TotalCaptureResult>

data class CameraUi(
    val ready: Boolean = false,
    val front: Boolean = false,
    val hasFrontAndBack: Boolean = true,
    val hasFlash: Boolean = false,
    val minZoom: Float = 1f,
    val maxZoom: Float = 1f,
    val zoom: Float = 1f,
    /** Exposure compensation range in EV and the current value. */
    val evMin: Float = -2f,
    val evMax: Float = 2f,
    val evStep: Float = 1f / 3f,
    val ev: Float = 0f,
    /**
     * The part of [ev] that goes to the film rather than the sensor ([ExposureSplit]): plus
     * compensation on a RAW shot without the flash. The viewfinder previews it and a new shot
     * takes it as its rating.
     */
    val filmEv: Float = 0f,
    /** Shots are captured as RAW (DNG) plus the camera's JPEG. */
    val raw: Boolean = false,
    /** RAW HDR: RAW only (no JPEG to process per frame), ready for fast bursts. */
    val hdr: Boolean = false,
    /** The ISO range manual frames use (SENSOR_INFO_SENSITIVITY_RANGE within RAW HDR's cap); 0 before a bind. */
    val minIso: Int = 0,
    val maxIso: Int = 0,
    /** SENSOR_INFO_EXPOSURE_TIME_RANGE in ns; 0 when the camera doesn't say. */
    val minExposureNs: Long = 0L,
    val maxExposureNs: Long = 0L,
    /**
     * How soon one full-size RAW can follow another, in ns ([LongExposure.plan]); 0 without RAW
     * or when the camera doesn't say.
     */
    val shortestRawFrameNs: Long = 0L,
)

/** Live hardware metering, AWB illuminant, face, and focus snapshot for the stock advisor. */
data class CameraTelemetry(
    val exposureNs: Long = 0L,
    val iso: Int = 0,
    val aperture: Float = 1.8f,
    val ambientKelvin: Int? = null,
    val offPlanckianTint: Float = 0f,
    val faceCount: Int = 0,
    val focusDiopters: Float? = null,
    val wbLocked: Boolean = false,
    val timestampMs: Long = 0L,
)

/** Live state of production RAW video recording ([CameraController.videoRecording]). */
sealed interface VideoRecordingState {
    data object Idle : VideoRecordingState
    data object Starting : VideoRecordingState
    data class Recording(
        val shotId: String,
        val elapsedMs: Long,
        val framesWritten: Int,
        val bytesWritten: Long,
        val remainingSeconds: Long,
        val lowStorage: Boolean,
        val criticalStorage: Boolean,
        val hasAudio: Boolean,
        val fps: Int,
        val deviceRotationDegrees: Int = 0,
    ) : VideoRecordingState
    data object Stopping : VideoRecordingState
}

/** Final outcome of a production RAW video recording session. */
data class RecordedClipResult(
    val shot: Shot,
    val framesWritten: Int,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val fps: Int,
    val exifOrientation: Int,
    val firstFrameTimestampNs: Long?,
    val hasAudio: Boolean,
    val audioStartNs: Long?,
    val droppedFrames: Int,
    val stoppedByStorageLimit: Boolean,
    val failure: String?,
    /** The mic's sample rate on the camera's clock, for the mux's drift correction; null if unmeasured. */
    val audioRateHz: Double? = null,
)

class CameraController(private val context: Context, private val renderer: ViewfinderRenderer) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val cameraThread = HandlerThread("SilvrCamera").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val cameraDispatcher = cameraHandler.asCoroutineDispatcher("SilvrCamera")
    private val cameraExecutor = Executor { cameraHandler.post(it) }
    private val ioPool = Executors.newFixedThreadPool(2) { task ->
        Thread(task, "SilvrCaptureIo").apply { isDaemon = true }
    }
    private val lifecycleScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val bindMutex = Mutex()

    private data class BindConfig(
        val owner: LifecycleOwner,
        val front: Boolean,
        val raw: Boolean,
        val preferRawOnly: Boolean,
        val videoMode: Boolean = false,
    )

    private class ActiveVideoSession(
        val shot: Shot,
        val fps: Int,
        val exifOrientation: Int,
        val recorder: RawRecorder,
        val audio: AudioClipRecorder?,
        val restoreBind: BindConfig?,
        val onFinished: (RecordedClipResult?) -> Unit,
    )

    private var desiredBind: BindConfig? = null
    private var observedLifecycle: Lifecycle? = null
    @Volatile private var cameraDevice: CameraDevice? = null
    @Volatile private var captureSession: CameraCaptureSession? = null
    private var cameraChars: CameraCharacteristics? = null
    @Volatile private var previewSurface: Surface? = null
    @Volatile private var rawReader: ImageReader? = null
    @Volatile private var jpegReader: ImageReader? = null

    /** The adb video test while one runs ([startVideoTest]): binds take the video session instead. */
    @Volatile private var videoTest: VideoTest.Run? = null
    /** The video session's stream size once bound; null when the bind didn't find one. */
    @Volatile private var videoStreamSize: Size? = null
    private var videoEncoder: app.silvr.gl.VideoEncoder? = null
    /** What was bound before the video test, restored when it ends. */
    private var videoRestoreBind: BindConfig? = null
    private var videoTimer: kotlinx.coroutines.Job? = null
    private val videoMutex = Mutex()

    /** The adb RAW recording test's frame rate while one runs ([startRawTest]). */
    @Volatile private var rawTest: Int? = null
    /** Production RAW video recording's frame rate while active ([startVideoRecording]). */
    @Volatile private var rawRecordFps: Int? = null
    /** Where RAW video frames go (adb test or production recording); set once its session is bound. */
    @Volatile private var rawRecorder: RawRecorder? = null
    /** Active production RAW video session, guarded by [videoMutex]. */
    @Volatile private var activeVideoRecording: ActiveVideoSession? = null
    /**
     * True from the moment [startVideoRecording] claims the camera until [stopVideoRecordingNow] has
     * given it back: still captures are refused meanwhile, since a recording rebinds the camera and
     * takes every RAW frame.
     */
    @Volatile private var recordingClaimsCamera = false
    /**
     * Counts [startVideoRecording]'s claims (main thread), so a start that gives up clears only its
     * own claim, never one a start queued behind it has made since.
     */
    private var recordingClaim = 0
    /**
     * Recording stops asked for so far ([stopVideoRecordingNow], main thread). A start that finds
     * a newer stop than its [stopMark] gives up: it was stopped (the shutter again, HOME, another
     * screen) while it waited for the camera, the mutex, a still or a rebind.
     */
    private val stopRequests = MutableStateFlow(0)
    /** Whether the latest stop asked to rebind the camera (false when the activity is leaving). */
    @Volatile private var stopRebinds = true

    /**
     * The stops asked for so far. A caller that decides to record before it can call
     * [startVideoRecording] (it writes the clip's record first) takes this then and passes it on,
     * so a stop in between still counts.
     */
    val stopMark: Int get() = stopRequests.value

    /**
     * MP4 bytes the clips still waiting to develop will write (the develop queue's
     * `pendingMp4Bytes`), which a recording's storage reserve keeps free on top of its own.
     */
    @Volatile var pendingClipBytes: () -> Long = { 0L }
    /** True when bound for video mode (back camera only, 1× zoom locked, 12-slot RAW reader). */
    @Volatile private var videoModeActive = false

    private var front = false
    private var rawActive = false
    private var rawOnly = false
    private var hasFlashUnit = false
    private var sensorOrientation = 90
    private var activeArray: Rect? = null
    private var lensShadingMapSupported = false
    private var faceDetectSimple = false
    private var maxAfRegions = 0
    private var maxAeRegions = 0
    private var evRange = android.util.Range(0, 0)
    private var evIndex = 0
    private var minZoom = 1f
    private var maxZoom = 1f
    private var currentZoom = 1f
    private var afRegions: Array<MeteringRectangle>? = null
    private var aeRegions: Array<MeteringRectangle>? = null
    private var tapFocusModeActive = false
    private val focusResetRunnable = Runnable { resetTapFocus() }

    @Volatile private var targetRotation: Int = Surface.ROTATION_0
    private var wbKelvin: Int? = null
    private var calibration: Calibration? = null
    private var minIso = MIN_ISO
    private var maxHdrIso = MAX_HDR_ISO
    /** The bound camera's advertised top ISO (SENSOR_INFO_SENSITIVITY_RANGE); 0 when it doesn't say. */
    @Volatile private var advertisedMaxIso = 0
    /** SENSOR_INFO_EXPOSURE_TIME_RANGE in ns, (0, 0) when the camera doesn't say. */
    private var minExposureNs = 0L
    private var maxExposureNs = 0L
    /** SENSOR_INFO_MAX_FRAME_DURATION in ns; 0 when the camera doesn't say. */
    private var maxFrameDurationNs = 0L
    /** The bound RAW stream's minimum frame duration in ns ([CameraUi.shortestRawFrameNs]). */
    @Volatile private var shortestRawFrameNs = 0L
    private var precaptureSkipAfter = PrecaptureSequence.SKIPPED_PRECAPTURE_RESULTS
    /** Frames handed to [ioPool] and still being written: each holds its reader's Image until done. */
    private val pendingWrites: MutableSet<CompletableDeferred<Unit>> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private var ois = false
    private var oisLogged = false
    @Volatile private var manualSensorSupported = false
    @Volatile private var zoomRatioSupported = false
    /** The bound camera's TONEMAP_AVAILABLE_TONE_MAP_MODES, for the one-time preview tone log. */
    private var toneModes: IntArray? = null
    /** How the preview asks for a plain sRGB tone curve on the bound camera ([PreviewTone]). */
    @Volatile private var previewTone = PreviewTone.Mode.PresetSrgb
    /** The curve for the contrast-curve modes of [PreviewTone]; built once per bind. */
    @Volatile private var srgbTonemap: TonemapCurve? = null
    /** A `debug.*` property set from adb, or null when unset (debug.* properties can't be set by apps). */
    private fun debugProperty(name: String): String? = runCatching {
        val proc = Runtime.getRuntime().exec(arrayOf("getprop", name))
        try {
            proc.inputStream.bufferedReader().use { it.readText().trim() }
        } finally {
            runCatching { proc.waitFor(200, java.util.concurrent.TimeUnit.MILLISECONDS) }
            proc.destroy()
        }
    }.getOrNull()?.ifEmpty { null }

    /** `debug.silvr.preview_tone`, read once per camera screen (see [PreviewTone.override]). */
    private val previewToneProperty: String? by lazy { debugProperty("debug.silvr.preview_tone") }
    @Volatile private var meteredExposureNs = 0L
    @Volatile private var meteredIso = 0
    @Volatile private var latestAeState = CaptureResult.CONTROL_AE_STATE_INACTIVE
    @Volatile private var lensAperture = 1.8f
    @Volatile private var lastTelemetryPushMs = 0L
    @Volatile private var bracketing = false
    @Volatile private var afSettled = false
    @Volatile private var settledFocus: Float? = null
    @Volatile private var rgbFromCamera: FloatArray? = null
    private var lastCcm: FloatArray? = null
    /** The camera's grey the viewfinder's Lab cast was last worked out from, and that cast. */
    private var lastNeutral: FloatArray? = null
    private var lastCast: FloatArray? = null

    /**
     * Which Lab white balance cast the viewfinder previews, so it shows the warmth the develop
     * keeps: a colour negative's lab print, a slide's or black-and-white film's whole cast, or
     * none. A locked white balance develops without a cast, so it shows none either.
     */
    @Volatile var viewfinderCast: ViewfinderCast = ViewfinderCast.Negative
        set(value) {
            if (field == value) return
            field = value
            cameraHandler.post { lastCcm = null }
        }

    private val captureLock = Any()
    @Volatile private var activeCapture: ActiveCapture? = null
    /** The AE precapture sequence a flash capture waits for; read and fed on the camera thread. */
    @Volatile private var aePrecaptureWaiter: PrecaptureWaiter? = null

    private class PrecaptureWaiter(skipAfter: Int) {
        val sequence = PrecaptureSequence(skipAfter)
        val done = CompletableDeferred<Unit>()
    }

    /**
     * One AE precapture sequence followed through capture results, which arrive in frame order.
     * Results of frames already in flight when the trigger went out still carry the old state
     * (often CONVERGED), so nothing counts until the trigger's own result. From then on the
     * sequence is done once AE has been in PRECAPTURE and settled (CONVERGED, FLASH_REQUIRED or
     * LOCKED). Camera2 lets a device skip the transient PRECAPTURE state, so a device that
     * reports a settled state for [skipAfter] results in a row without it is done too, rather
     * than waiting out the timeout; [skipAfter] covers the frames the camera's pipeline may still
     * report stale states for ([skipAfterFor]). A device with no AE state is done at once.
     */
    internal class PrecaptureSequence(private val skipAfter: Int = SKIPPED_PRECAPTURE_RESULTS) {
        private var triggered = false
        private var precapturing = false
        private var settledInARow = 0

        /** Feeds one result's AE state ([fromTrigger]: the trigger request's own); true once done. */
        fun onResult(aeState: Int?, fromTrigger: Boolean): Boolean {
            if (fromTrigger) triggered = true
            if (!triggered) return false
            if (aeState == null) return true
            if (aeState == CaptureResult.CONTROL_AE_STATE_PRECAPTURE) {
                precapturing = true
                settledInARow = 0
                return false
            }
            val settled = aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                aeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
                aeState == CaptureResult.CONTROL_AE_STATE_LOCKED
            if (!settled) {
                settledInARow = 0
                return false
            }
            if (precapturing) return true
            settledInARow++
            return settledInARow >= skipAfter
        }

        /** The trigger frame failed (its result is lost): the trigger may still have run, so later results count. */
        fun onTriggerFailed() {
            triggered = true
        }

        companion object {
            const val SKIPPED_PRECAPTURE_RESULTS = 4

            /** [skipAfter] for a camera reporting REQUEST_PIPELINE_MAX_DEPTH [pipelineDepth] (0: unknown). */
            fun skipAfterFor(pipelineDepth: Int): Int = maxOf(SKIPPED_PRECAPTURE_RESULTS, pipelineDepth + 1)
        }
    }

    private val _ui = MutableStateFlow(CameraUi())
    val ui: StateFlow<CameraUi> = _ui.asStateFlow()
    private val _telemetry = MutableStateFlow(CameraTelemetry())
    val telemetry: StateFlow<CameraTelemetry> = _telemetry.asStateFlow()
    private val _videoRecording = MutableStateFlow<VideoRecordingState>(VideoRecordingState.Idle)
    val videoRecording: StateFlow<VideoRecordingState> = _videoRecording.asStateFlow()
    private val _captureActive = MutableStateFlow(false)
    /**
     * True while a still capture, RAW HDR burst, or RAW video recording is actively using the
     * camera pipeline. Background clip develop pauses between frames while this is true.
     */
    val captureActive: StateFlow<Boolean> = _captureActive.asStateFlow()

    var flash: FlashMode = FlashMode.Off
        set(value) {
            if (field == value) return
            field = value
            // Whether the flash may fire decides where plus compensation goes ([ExposureSplit]).
            _ui.update { it.copy(filmEv = filmEvFor(it.evStep)) }
            cameraHandler.post { applyPreviewRepeating() }
        }

    /**
     * Shutter priority's speed in ns, or null for auto exposure (docs/plan-film-exposure.md,
     * section 2). Stills only: video mode and a flash that may fire ignore it. The viewfinder keeps
     * metering on auto exposure; the still is taken at this speed with the gain from the meter.
     */
    @Volatile var shutterPriorityNs: Long? = null

    /** The speed shutter priority holds for the next still, within the camera's range, or null. */
    private fun activeShutterNs(): Long? {
        val ns = shutterPriorityNs ?: return null
        if (!manualSensorSupported || videoModeActive || (hasFlashUnit && !front && flash != FlashMode.Off)) return null
        return if (maxExposureNs > 0L) ns.coerceIn(minExposureNs, maxExposureNs) else ns
    }

    /** The next still's exposure time: shutter priority's speed when it holds one, else the meter's. */
    fun nextExposureNs(): Long = activeShutterNs() ?: meteredExposureNs

    /**
     * How the held speed is taken when it is a handheld long exposure, or null: shutter priority
     * holds a speed slower than 1/15 s and RAW is bound ([LongExposure.plan]). Then any RAW shot,
     * HDR, Night or plain RAW, is a burst of that many frames (the plan's decision 1a), on a tripod
     * too (decision 2a).
     */
    fun longExposurePlan(): LongExposurePlan? {
        if (!rawActive || rawReader == null) return null
        val timeNs = activeShutterNs() ?: return null
        return LongExposure.plan(timeNs, shortestRawFrameNs).takeIf { it.stacked }
    }

    /**
     * A manual frame longer than a preview frame needs a frame duration at least as long, or the
     * camera may shorten the exposure to fit (nothing set it before shutter priority).
     */
    private fun applyFrameDuration(builder: CaptureRequest.Builder, timeNs: Long) {
        if (timeNs <= PREVIEW_FRAME_NS) return
        val duration = if (maxFrameDurationNs > 0L) timeNs.coerceAtMost(maxFrameDurationNs) else timeNs
        builder.set(CaptureRequest.SENSOR_FRAME_DURATION, duration)
    }

    /** Still captures under way, a flash shot's precapture included; leaving the app waits for them. */
    private val capturesInFlight = MutableStateFlow(0)

    private fun updateCaptureActive() {
        _captureActive.value = capturesInFlight.value > 0 ||
            activeVideoRecording != null ||
            rawTest != null ||
            videoTest != null
    }

    private val ownerObserver = object : DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) {
            lifecycleScope.launch {
                // Any active recording ends cleanly with the screen before the camera closes.
                stopVideoRecordingNow("app left the camera", rebind = false)
                stopVideoTestNow("app left the camera", rebind = false)
                // Closing the camera under a shot the shutter already took (Home pressed during a
                // flash shot's precapture, or mid-burst) would lose it: let it finish first.
                awaitCapturesDone(capturesInFlight, LEAVE_CAPTURE_WAIT_MS)
                bindMutex.withLock {
                    // Back in the app while the shot finished: the camera stays open.
                    if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@withLock
                    releaseHardwareLocked(clearDesiredBind = false)
                    _ui.value = _ui.value.copy(ready = false)
                }
            }
        }

        override fun onStart(owner: LifecycleOwner) {
            val cfg = desiredBind ?: return
            if (cfg.owner === owner && cameraDevice == null) {
                lifecycleScope.launch {
                    runCatching { rebindIfClosed(owner) }
                        .onFailure { Log.w(TAG, "rebind onStart failed", it) }
                }
            }
        }
    }

    /**
     * Binds [owner]'s [desiredBind] again unless the camera is open by the time [bindMutex] is
     * free. Attaching the observer inside [bind] replays ON_START to it while that bind still holds
     * the mutex and is opening the camera itself: rebinding then would open the camera twice at
     * every launch. [desiredBind] is read under the mutex, not when ON_START came: a recording that
     * gave the stills their setup back meanwhile ([restoreStillsCamera]) changed it.
     */
    private suspend fun rebindIfClosed(owner: LifecycleOwner) {
        val cfg = bindMutex.withLock { desiredBind?.takeIf { it.owner === owner && cameraDevice == null } } ?: return
        bind(cfg.owner, cfg.front, cfg.raw, cfg.preferRawOnly, keepEv = _ui.value.ev, videoMode = cfg.videoMode)
    }

    /**
     * Gives the stills their camera setup back after a recording, or after a start that gave up:
     * at once when [rebind] asks, or when the activity is already back on screen with the camera
     * still open in the recording's setup. Otherwise [desiredBind] waits for the next start
     * ([rebindIfClosed]). Never after an unbind, which cleared [desiredBind].
     */
    private suspend fun restoreStillsCamera(restore: BindConfig, rebind: Boolean) {
        val bindNow = bindMutex.withLock {
            if (desiredBind == null) return
            desiredBind = restore
            rebind || (cameraDevice != null && restore.owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        }
        if (bindNow) bind(restore.owner, restore.front, restore.raw, restore.preferRawOnly, keepEv = _ui.value.ev, videoMode = restore.videoMode)
    }

    /**
     * Binds the Camera2 device directly. With [raw] + [preferRawOnly], configures `PREVIEW` +
     * `RAW_SENSOR` so [captureHdr] can submit all manual exposures in a single `captureBurst()`.
     * With [videoMode], enforces back camera, `1×` zoom lock, RAW-only stream, and 12-frame
     * `ImageReader` slack so [startVideoRecording] begins without rebinding.
     */
    suspend fun bind(
        owner: LifecycleOwner,
        front: Boolean,
        raw: Boolean,
        preferRawOnly: Boolean = true,
        keepEv: Float = 0f,
        videoMode: Boolean = false,
    ) {
        bindMutex.withLock {
            val effectiveFront = if (videoMode) false else front
            val effectiveRaw = if (videoMode) true else raw
            val effectivePreferRawOnly = if (videoMode) true else preferRawOnly
            val cfg = BindConfig(owner, effectiveFront, effectiveRaw, effectivePreferRawOnly, videoMode)
            desiredBind = cfg
            attachLifecycleObserver(owner)
            releaseHardwareLocked(clearDesiredBind = false)

            if (!owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                _ui.value = _ui.value.copy(ready = false)
                return
            }

            val camId = selectCameraId(effectiveFront)
            if (camId == null) {
                Log.w(TAG, "No ${if (effectiveFront) "front" else "back"} camera found")
                _ui.value = _ui.value.copy(ready = false)
                return
            }
            val chars = runCatching { manager.getCameraCharacteristics(camId) }
                .onFailure { Log.w(TAG, "Failed to read characteristics for camera $camId", it) }
                .getOrNull()
            if (chars == null) {
                _ui.value = _ui.value.copy(ready = false)
                return
            }
            val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (streamMap == null) {
                Log.w(TAG, "Camera $camId has no stream configuration map")
                _ui.value = _ui.value.copy(ready = false)
                return
            }

            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
            val aeModes = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)
            val manualSensor = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps &&
                (aeModes == null || CameraMetadata.CONTROL_AE_MODE_OFF in aeModes)
            val rawSupported = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps
            val rawSizes = if (rawSupported) streamMap.getOutputSizes(ImageFormat.RAW_SENSOR)?.toList().orEmpty() else emptyList()
            val canRaw = rawSupported && rawSizes.isNotEmpty()
            // The adb video test's session has one stream, the viewfinder's, at the video size.
            val video = videoTest
            val useRaw = effectiveRaw && canRaw && video == null
            val useRawOnly = useRaw && effectivePreferRawOnly
            val useJpeg = !useRawOnly && video == null

            val sOrient = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val pSizes = streamMap.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
            val videoSize = video?.let { v ->
                VideoTest.streamSize(pSizes.map { it.width to it.height }, v.mode)?.let { Size(it.first, it.second) }
                    ?: null.also { Log.w(TAG, "video test: camera $camId has no ${v.mode.streamWidth}x${v.mode.height} stream") }
            }
            val previewSize = videoSize ?: pickPreviewSize(pSizes)
            // Read adb debug properties off the main thread so bind() never blocks UI rendering.
            val (previewHdrProp, hlgGainProp, previewToneProp) = withContext(Dispatchers.IO) {
                Triple(
                    if (video == null) debugProperty("debug.silvr.preview_hdr") else null,
                    debugProperty("debug.silvr.hlg_gain"),
                    previewToneProperty,
                )
            }
            // HLG10 viewfinder source: the video test's own flag, or debug.silvr.preview_hdr for stills.
            val hlgAsked = if (video != null) video.hdr else PreviewHdr.parse(previewHdrProp)
            val tenBit = Build.VERSION.SDK_INT >= 33 &&
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT in caps
            if (hlgAsked != null && !tenBit) Log.w(TAG, "preview hdr: camera $camId has no 10-bit output; staying sRGB")
            val hlg = hlgAsked?.takeIf { tenBit }
            val previewStreams = VideoTest.previewStreams(video = videoSize != null, hlg = hlg != null)
            var previewStream = previewStreams.last()
            val rawSize = if (useRaw) rawSizes.maxByOrNull { it.width * it.height } else null
            val jpegSize = if (useJpeg) {
                val jSizes = streamMap.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
                pickJpegSize(jSizes)
            } else {
                null
            }

            var actualRaw = useRaw
            var actualRawOnly = useRawOnly
            var opened: CameraDevice? = null
            var surfPrepared = false
            var rReader: ImageReader? = null
            var jReader: ImageReader? = null
            var fjReader: ImageReader? = null
            var finalSession: CameraCaptureSession? = null
            var committed = false
            try {
                opened = openCameraDevice(camId)
                if (opened == null) {
                    _ui.value = _ui.value.copy(ready = false)
                    return
                }

                val surf = renderer.prepareCameraSurface(previewSize.width, previewSize.height, effectiveFront, sOrient)
                surfPrepared = true
                rReader = rawSize?.let { sz ->
                    // RAW video keeps up to four frames binning and needs slack beyond them.
                    val rawSlack = if (rawTest != null || videoMode) 12 else 6
                    ImageReader.newInstance(sz.width, sz.height, ImageFormat.RAW_SENSOR, rawSlack).apply {
                        setOnImageAvailableListener({ reader -> takeRawImages(reader) }, cameraHandler)
                    }
                }
                jReader = jpegSize?.let { sz ->
                    ImageReader.newInstance(sz.width, sz.height, ImageFormat.JPEG, 2).apply {
                        setOnImageAvailableListener({ reader ->
                            val img = runCatching { reader.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
                            val cap = activeCapture
                            if (cap != null) cap.onJpegImage(img) else img.close()
                        }, cameraHandler)
                    }
                }

                var configured: CameraCaptureSession? = null
                for ((i, candidate) in previewStreams.withIndex()) {
                    configured = configureSession(opened, surf, rReader, jReader, candidate)
                    if (configured != null) {
                        previewStream = candidate
                        break
                    }
                    previewStreams.getOrNull(i + 1)?.let { next ->
                        Log.w(TAG, "session refused with preview ${candidate.describe()}${if (rReader != null) " and RAW" else ""}; trying ${next.describe()}")
                    }
                }
                val finalRawReader: ImageReader?
                val finalJpegReader: ImageReader?
                if (configured != null) {
                    finalSession = configured
                    finalRawReader = rReader
                    finalJpegReader = jReader
                } else if (useRaw) {
                    Log.w(TAG, "RAW session refused on camera $camId, falling back to JPEG")
                    val oldR = rReader
                    val oldJ = jReader
                    rReader = null
                    jReader = null
                    closeOnCameraThread(null, null, oldR, oldJ)
                    val fallbackJpeg = pickJpegSize(streamMap.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty())
                    fjReader = ImageReader.newInstance(fallbackJpeg.width, fallbackJpeg.height, ImageFormat.JPEG, 2).apply {
                        setOnImageAvailableListener({ reader ->
                            val img = runCatching { reader.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
                            val cap = activeCapture
                            if (cap != null) cap.onJpegImage(img) else img.close()
                        }, cameraHandler)
                    }
                    val fallbackSession = configureSession(opened, surf, null, fjReader, PreviewStream())
                    if (fallbackSession == null) {
                        Log.w(TAG, "Couldn't create Camera2 capture session for $camId")
                        _ui.value = _ui.value.copy(ready = false)
                        return
                    }
                    finalSession = fallbackSession
                    finalRawReader = null
                    finalJpegReader = fjReader
                    actualRaw = false
                    actualRawOnly = false
                } else {
                    Log.w(TAG, "Couldn't create Camera2 capture session for $camId")
                    _ui.value = _ui.value.copy(ready = false)
                    return
                }

                cameraDevice = opened
                captureSession = finalSession
                cameraChars = chars
                previewSurface = surf
                rawReader = finalRawReader
                jpegReader = finalJpegReader
                videoStreamSize = videoSize
                committed = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "bind failed for $camId", e)
                _ui.value = _ui.value.copy(ready = false)
                return
            } finally {
                if (!committed) {
                    closeOnCameraThread(finalSession, opened, rReader, jReader, fjReader)
                    if (surfPrepared) renderer.releaseCameraSurface()
                }
            }
            this.front = effectiveFront
            videoModeActive = videoMode
            rawActive = actualRaw
            rawOnly = actualRawOnly
            manualSensorSupported = manualSensor
            sensorOrientation = sOrient
            activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            maxAeRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
            afRegions = null
            aeRegions = null
            tapFocusModeActive = false
            afSettled = false
            settledFocus = null
            meteredExposureNs = 0L
            meteredIso = 0

            ois = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
            oisLogged = false
            toneModes = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
            previewTone = PreviewTone.override(previewToneProp) ?: PreviewTone.choose(toneModes)
            srgbTonemap = when (previewTone) {
                PreviewTone.Mode.ContrastCurveSrgb -> {
                    val curve = PreviewTone.srgbCurve(PreviewTone.curvePoints(chars.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS)))
                    TonemapCurve(curve, curve, curve)
                }
                PreviewTone.Mode.ContrastCurveIdentity -> PreviewTone.identityCurve.let { TonemapCurve(it, it, it) }
                else -> null
            }
            faceDetectSimple = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
                ?.contains(CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE) == true
            lensShadingMapSupported = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)
                ?.contains(CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON) == true
            hasFlashUnit = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true

            evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: android.util.Range(0, 0)
            val evStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat()?.takeIf { it > 0f } ?: (1f / 3f)
            // A rebind of the same camera (back from another app) keeps its EV: published as 0, the
            // camera screen would save that 0 as the locked EV.
            evIndex = (keepEv / evStep).roundToInt().coerceIn(evRange.lower, evRange.upper)

            zoomRatioSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null
            val zoomPair = if (videoMode) 1f to 1f else readZoomRange(chars)
            minZoom = zoomPair.first
            maxZoom = zoomPair.second
            currentZoom = 1f.coerceIn(minZoom, maxZoom)

            val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            hdrIsoBounds(isoRange?.lower, isoRange?.upper).let { (lo, hi) ->
                minIso = lo
                maxHdrIso = hi
            }
            advertisedMaxIso = isoRange?.upper ?: 0
            val timeRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            minExposureNs = timeRange?.lower ?: 0L
            maxExposureNs = timeRange?.upper ?: 0L
            maxFrameDurationNs = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) ?: 0L
            precaptureSkipAfter = PrecaptureSequence.skipAfterFor(
                chars.get(CameraCharacteristics.REQUEST_PIPELINE_MAX_DEPTH)?.toInt() ?: 0,
            )
            lensAperture = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 1.8f

            calibration = runCatching { readCalibration(chars) }.getOrNull()
            lastCcm = null
            renderer.cameraColor = CameraColor.IDENTITY
            renderer.hlgGain = PreviewHdr.gain(hlgGainProp) ?: app.silvr.film.Hlg.referenceWhiteGain.toFloat()
            renderer.sourceHlg = if (previewStream.hlg) hlg else null
            when {
                previewStream.hlg -> Log.i(TAG, "preview hdr: HLG10 stream, read through ${hlg}, gain ${renderer.hlgGain}")
                hlg != null -> Log.w(TAG, "preview hdr: the camera refused HLG10${if (actualRaw) " with RAW" else ""}; the viewfinder stays sRGB")
            }
            rgbFromCamera = runCatching { sensorColor(chars) }.onFailure { Log.w(TAG, "no sensor colour", it) }.getOrNull()
            runCatching { logCameraFacts(chars) }

            var hasBack = false
            var hasFrontCam = false
            for (id in runCatching { manager.cameraIdList }.getOrDefault(emptyArray())) {
                val facing = runCatching {
                    manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
                }.getOrNull()
                when (facing) {
                    CameraCharacteristics.LENS_FACING_BACK -> hasBack = true
                    CameraCharacteristics.LENS_FACING_FRONT -> hasFrontCam = true
                }
            }

            shortestRawFrameNs = if (actualRaw && rawSize != null) {
                runCatching { streamMap.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, rawSize) }.getOrDefault(0L)
            } else {
                0L
            }
            Log.i(
                TAG,
                "bound Camera2 id=$camId (${if (effectiveFront) "front" else "back"}, videoMode=$videoMode): " +
                    "RAW=$actualRaw (rawOnly=$actualRawOnly, manual=$manualSensor, ${rawSize?.width ?: 0}x${rawSize?.height ?: 0}, " +
                    "shortest frame ${shortestRawFrameNs / 1000} µs), " +
                    "preview=${previewSize.width}x${previewSize.height} (${previewStream.describe()}), zoom=$minZoom-$maxZoom",
            )

            _ui.value = CameraUi(
                ready = true,
                front = effectiveFront,
                hasFrontAndBack = hasBack && hasFrontCam,
                hasFlash = hasFlashUnit,
                minZoom = minZoom,
                maxZoom = maxZoom,
                zoom = currentZoom,
                evMin = evRange.lower * evStep,
                evMax = evRange.upper * evStep,
                evStep = evStep,
                ev = evIndex * evStep,
                filmEv = filmEvFor(evStep),
                raw = actualRaw,
                hdr = actualRawOnly && manualSensor,
                minIso = minIso,
                maxIso = maxHdrIso,
                minExposureNs = minExposureNs,
                maxExposureNs = maxExposureNs,
                shortestRawFrameNs = shortestRawFrameNs,
            )

            applyPreviewRepeating()
        }
    }

    private suspend fun attachLifecycleObserver(owner: LifecycleOwner) = withContext(Dispatchers.Main.immediate) {
        val next = owner.lifecycle
        if (observedLifecycle === next) return@withContext
        observedLifecycle?.removeObserver(ownerObserver)
        observedLifecycle = next
        next.addObserver(ownerObserver)
    }

    @SuppressLint("MissingPermission")
    private suspend fun openCameraDevice(cameraId: String): CameraDevice? = suspendCancellableCoroutine { done ->
        var completed = false
        val stateCb = object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (!completed) {
                    completed = true
                    if (done.isActive) {
                        done.resume(camera, onCancellation = { _, c, _ -> runCatching { c.close() } })
                    } else {
                        runCatching { camera.close() }
                    }
                } else {
                    runCatching { camera.close() }
                }
            }

            override fun onDisconnected(camera: CameraDevice) {
                handleCameraLost(camera)
                if (!completed) {
                    completed = true
                    if (done.isActive) done.resume(null)
                }
            }

            override fun onError(camera: CameraDevice, error: Int) {
                Log.w(TAG, "CameraDevice onError($error) for $cameraId")
                handleCameraLost(camera)
                if (!completed) {
                    completed = true
                    if (done.isActive) done.resume(null)
                }
            }
        }
        try {
            manager.openCamera(cameraId, stateCb, cameraHandler)
        } catch (e: Exception) {
            Log.w(TAG, "openCamera($cameraId) failed", e)
            if (!completed) {
                completed = true
                if (done.isActive) done.resume(null)
            }
        }
    }

    private fun handleCameraLost(camera: CameraDevice) {
        runCatching { camera.close() }
        if (cameraDevice === camera) {
            val session = captureSession
            val raw = rawReader
            val jpeg = jpegReader
            cameraDevice = null
            captureSession = null
            rawReader = null
            jpegReader = null
            previewSurface = null
            cameraHandler.removeCallbacks(focusResetRunnable)
            aePrecaptureWaiter?.done?.complete(Unit)
            aePrecaptureWaiter = null
            synchronized(captureLock) {
                activeCapture?.fail()
            }
            closeNow(session, null)
            _ui.update { it.copy(ready = false) }
            if (activeVideoRecording != null) {
                lifecycleScope.launch { stopVideoRecordingNow("camera disconnected", rebind = false) }
            }
            if (pendingWrites.isEmpty()) {
                closeNow(null, null, raw, jpeg)
            } else if (raw != null || jpeg != null) {
                lifecycleScope.launch {
                    withContext(NonCancellable) {
                        withTimeoutOrNull(FRAME_WRITE_DRAIN_MS) { ArrayList(pendingWrites).forEach { it.await() } }
                    }
                    closeOnCameraThread(null, null, raw, jpeg)
                }
            }
        }
    }

    private suspend fun configureSession(
        device: CameraDevice,
        preview: Surface,
        raw: ImageReader?,
        jpeg: ImageReader?,
        stream: PreviewStream,
    ): CameraCaptureSession? = suspendCancellableCoroutine { done ->
        val outputs = buildList {
            add(
                OutputConfiguration(preview).apply {
                    if (stream.videoUseCase && Build.VERSION.SDK_INT >= 33) {
                        streamUseCase = CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_VIDEO_RECORD.toLong()
                    }
                    if (stream.hlg && Build.VERSION.SDK_INT >= 33) {
                        dynamicRangeProfile = android.hardware.camera2.params.DynamicRangeProfiles.HLG10
                    }
                },
            )
            if (raw != null) add(OutputConfiguration(raw.surface))
            if (jpeg != null) add(OutputConfiguration(jpeg.surface))
        }
        var resumed = false
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (!resumed) {
                    resumed = true
                    if (done.isActive) {
                        done.resume(session, onCancellation = { _, s, _ -> runCatching { s.close() } })
                    } else {
                        runCatching { session.close() }
                    }
                } else {
                    runCatching { session.close() }
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                runCatching { session.close() }
                if (!resumed) {
                    resumed = true
                    if (done.isActive) done.resume(null)
                }
            }
        }
        try {
            device.createCaptureSession(
                SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    outputs,
                    cameraExecutor,
                    callback,
                ),
            )
        } catch (e: Exception) {
            Log.w(TAG, "createCaptureSession failed", e)
            if (!resumed) {
                resumed = true
                if (done.isActive) done.resume(null)
            }
        }
    }

    private fun toneModeName(mode: Int): String = when (mode) {
        CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE -> "contrast curve"
        CameraMetadata.TONEMAP_MODE_FAST -> "fast"
        CameraMetadata.TONEMAP_MODE_HIGH_QUALITY -> "high quality"
        CameraMetadata.TONEMAP_MODE_GAMMA_VALUE -> "gamma"
        CameraMetadata.TONEMAP_MODE_PRESET_CURVE -> "preset curve"
        else -> "$mode"
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            if (request.tag !== PRECAPTURE_TRIGGER) return
            Log.w(TAG, "AE precapture trigger frame failed (reason ${failure.reason}); following AE from the next frames")
            aePrecaptureWaiter?.sequence?.onTriggerFailed()
        }

        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            rawRecorder?.onResult(result)
            val af = result.get(CaptureResult.CONTROL_AF_STATE)
            val settled = af == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED ||
                af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
            if (settled) result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { settledFocus = it }
            if (!bracketing) afSettled = settled

            val aeReported = result.get(CaptureResult.CONTROL_AE_STATE)
            val ae = aeReported ?: CaptureResult.CONTROL_AE_STATE_INACTIVE
            latestAeState = ae
            val waiter = aePrecaptureWaiter
            if (waiter != null && waiter.sequence.onResult(aeReported, fromTrigger = request.tag === PRECAPTURE_TRIGGER)) {
                aePrecaptureWaiter = null
                waiter.done.complete(Unit)
            }

            if (!oisLogged) {
                oisLogged = true
                Log.i(TAG, "OIS: ${if (ois) "requested" else "not available"}, applied ${result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)}")
                // The viewfinder takes the preview as plain sRGB of the scene and puts the film on
                // top: a camera that ignores the sRGB request shows its own tone curve under the film
                // (a suspect for RAW develops' shadows looking brighter than the viewfinder's).
                val asked = when (previewTone) {
                    PreviewTone.Mode.PresetSrgb -> "preset sRGB"
                    PreviewTone.Mode.ContrastCurveSrgb -> "sRGB contrast curve (${srgbTonemap?.getPointCount(TonemapCurve.CHANNEL_GREEN) ?: 0} points)"
                    PreviewTone.Mode.ContrastCurveIdentity -> "identity contrast curve (adb override)"
                    PreviewTone.Mode.CameraDefault -> "nothing (camera default)"
                }
                Log.i(
                    TAG,
                    "preview tone: asked $asked, camera offers ${toneModes?.joinToString(prefix = "[", postfix = "]") { toneModeName(it) } ?: "?"}, " +
                        "applied ${result.get(CaptureResult.TONEMAP_MODE)?.let { toneModeName(it) } ?: "?"}" +
                        " (preset ${result.get(CaptureResult.TONEMAP_PRESET_CURVE)?.let { if (it == CameraMetadata.TONEMAP_PRESET_CURVE_SRGB) "sRGB" else "$it" } ?: "?"}), " +
                        "noise reduction ${result.get(CaptureResult.NOISE_REDUCTION_MODE) ?: "?"}",
                )
            }
            if (bracketing) return
            result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let {
                updateViewfinderColor(it, result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT))
            }
            val expNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.also { meteredExposureNs = it } ?: meteredExposureNs
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)?.also { meteredIso = it } ?: meteredIso
            val nowMs = SystemClock.elapsedRealtime()
            if (nowMs - lastTelemetryPushMs >= TELEMETRY_INTERVAL_MS && expNs > 0L && iso > 0) {
                lastTelemetryPushMs = nowMs
                val faces = result.get(CaptureResult.STATISTICS_FACES)?.size ?: 0
                val focusD = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
                val lockedWb = wbKelvin != null
                val est = if (!lockedWb) {
                    val gains = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
                    val cal = calibration
                    if (gains != null && cal != null) {
                        cal.estimateKelvinAndTint(
                            gains.red,
                            (gains.greenEven + gains.greenOdd) * 0.5f,
                            gains.blue,
                        )
                    } else null
                } else null
                _telemetry.value = CameraTelemetry(
                    exposureNs = expNs,
                    iso = iso,
                    aperture = lensAperture,
                    ambientKelvin = est?.first,
                    offPlanckianTint = est?.second ?: 0f,
                    faceCount = faces,
                    focusDiopters = focusD,
                    wbLocked = lockedWb,
                    timestampMs = nowMs,
                )
            }
        }
    }

    private fun buildBaseRequest(template: Int): CaptureRequest.Builder? {
        val device = cameraDevice ?: return null
        val builder = runCatching { device.createCaptureRequest(template) }
            .onFailure { Log.w(TAG, "createCaptureRequest($template) failed", it) }
            .getOrNull() ?: return null
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        if (ois) builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
        applyZoom(builder)
        applyWhiteBalance(builder)
        return builder
    }

    private fun applyPreviewRepeating() {
        val session = captureSession ?: return
        val builder = previewRequest() ?: return
        runCatching { session.setRepeatingRequest(builder.build(), previewCallback, cameraHandler) }
            .onFailure { Log.w(TAG, "setRepeatingRequest failed", it) }
    }

    /** The viewfinder's request as it repeats: exposure compensation, flash mode, AF mode and tap regions. */
    private fun previewRequest(): CaptureRequest.Builder? {
        val surf = previewSurface ?: return null
        val video = videoTest?.takeIf { videoStreamSize != null }
        val rawFps = (rawRecordFps ?: rawTest)?.takeIf { rawRecorder != null }
        val rawTarget = rawReader?.surface?.takeIf { rawFps != null }
        val recording = video != null || rawTarget != null
        val builder = buildBaseRequest(if (recording) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW) ?: return null
        builder.addTarget(surf)
        if (rawTarget != null && rawFps != null) {
            // RAW video capture: every frame to the RAW reader at a locked rate with antibanding
            // and the lens-shading map in each result for per-frame DNG metadata.
            builder.addTarget(rawTarget)
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, android.util.Range(rawFps, rawFps))
            builder.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO)
            if (lensShadingMapSupported) {
                builder.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
            }
        }
        if (video != null) {
            // The video test: a locked frame rate and the camera's own stabilisation, as a recording would use.
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, android.util.Range(video.mode.fps, video.mode.fps))
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
        }
        if (faceDetectSimple) builder.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE)
        val curve = srgbTonemap
        when {
            previewTone == PreviewTone.Mode.PresetSrgb -> {
                builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_PRESET_CURVE)
                builder.set(CaptureRequest.TONEMAP_PRESET_CURVE, CaptureRequest.TONEMAP_PRESET_CURVE_SRGB)
            }
            (previewTone == PreviewTone.Mode.ContrastCurveSrgb || previewTone == PreviewTone.Mode.ContrastCurveIdentity) && curve != null -> {
                builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
                builder.set(CaptureRequest.TONEMAP_CURVE, curve)
            }
            // Neither offered: the camera's own tone mapping stays.
        }
        builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, sensorEvIndex())
        builder.set(CaptureRequest.CONTROL_AE_MODE, activeAeMode())
        builder.set(
            CaptureRequest.CONTROL_AF_MODE,
            when {
                tapFocusModeActive -> CaptureRequest.CONTROL_AF_MODE_AUTO
                recording -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                else -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            },
        )
        afRegions?.let { builder.set(CaptureRequest.CONTROL_AF_REGIONS, it) }
        aeRegions?.let { builder.set(CaptureRequest.CONTROL_AE_REGIONS, it) }
        return builder
    }

    // region adb video test (docs/plan-video-test.md)

    /**
     * Records [seconds] of [mode] from the back camera through the viewfinder's film pass (or the
     * camera's own image when [film] is false) into `Android/data/app.silvr/files/video-test/` on shared
     * storage (adb can pull it from a non-debuggable build), logging frames, GPU time
     * and heat every second (tag SilvrVideo). The normal session comes back when it ends.
     */
    internal fun startVideoTest(mode: VideoTest.Mode, seconds: Int, film: Boolean, hdr: app.silvr.gl.HlgSource? = null) {
        lifecycleScope.launch {
            videoMutex.withLock {
                if (videoTest != null || rawTest != null || activeVideoRecording != null) {
                    Log.w(TAG, "video test: a recording or test is already running")
                    return@withLock
                }
                if (withTimeoutOrNull(VIDEO_READY_WAIT_MS) { ui.first { it.ready } } == null) {
                    Log.w(TAG, "video test: the camera isn't open; open Silvr's camera screen first")
                    return@withLock
                }
                val restore = desiredBind ?: return@withLock
                val chars = cameraChars
                val ranges = chars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    ?.map { it.lower to it.upper }.orEmpty()
                if (!VideoTest.lockedRangeOffered(ranges, mode.fps)) {
                    Log.w(TAG, "video test: the camera doesn't list [${mode.fps}, ${mode.fps}] among $ranges; asking anyway")
                }
                videoRestoreBind = restore
                videoTest = VideoTest.Run(mode, film, hdr)
                updateCaptureActive()
                bind(restore.owner, front = false, restore.raw, restore.preferRawOnly, keepEv = _ui.value.ev)
                val size = videoStreamSize
                if (size == null || captureSession == null) {
                    Log.w(TAG, "video test: the video session didn't bind")
                    endVideoTestLocked(rebind = true)
                    return@withLock
                }
                val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
                // App-specific external storage: no permission, and adb pulls it without run-as.
                val dir = File(context.getExternalFilesDir(null) ?: context.cacheDir, "video-test").apply { mkdirs() }
                val file = File(dir, "${mode.label}-${if (film) "film" else "nofilm"}-$stamp.mp4")
                val encoder = runCatching {
                    // The renderer stores the upright (portrait) picture turned 90° anticlockwise, so it plays turned 90°.
                    app.silvr.gl.VideoEncoder(size.width, size.height, mode.fps, VideoTest.bitrate(mode), 90, file)
                }.onFailure { Log.w(TAG, "video test: encoder setup failed", it) }.getOrNull()
                if (encoder == null) {
                    endVideoTestLocked(rebind = true)
                    return@withLock
                }
                videoEncoder = encoder
                if (!renderer.startVideo(encoder, mode.fps, film, "${mode.label} ${if (film) "film" else "no film"}")) {
                    endVideoTestLocked(rebind = true)
                    return@withLock
                }
                Log.i(TAG, "video test: recording ${mode.label}, film=$film, for $seconds s")
                videoTimer = lifecycleScope.launch {
                    kotlinx.coroutines.delay(seconds * 1000L)
                    lifecycleScope.launch { stopVideoTestNow("time up", rebind = true) }
                }
            }
        }
    }

    /**
     * Records [seconds] of RAW at [fps] from the back camera's ordinary RAW session: every frame
     * binned 2×2, packed to 10 bits and written to `Android/data/app.silvr/files/raw-test/`
     * ([RawRecorder], docs/plan-video-test.md test 3). The viewfinder keeps its live film look.
     */
    internal fun startRawTest(fps: Int, seconds: Int) {
        lifecycleScope.launch {
            videoMutex.withLock {
                if (videoTest != null || rawTest != null || activeVideoRecording != null) {
                    Log.w(TAG, "raw test: a recording or test is already running")
                    return@withLock
                }
                if (withTimeoutOrNull(VIDEO_READY_WAIT_MS) { ui.first { it.ready } } == null) {
                    Log.w(TAG, "raw test: the camera isn't open; open Silvr's camera screen first")
                    return@withLock
                }
                val restore = desiredBind ?: return@withLock
                videoRestoreBind = restore
                rawTest = fps
                updateCaptureActive()
                bind(restore.owner, front = false, raw = true, preferRawOnly = true, keepEv = _ui.value.ev)
                val reader = rawReader
                val chars = cameraChars
                if (reader == null || chars == null || captureSession == null) {
                    Log.w(TAG, "raw test: the RAW session didn't bind")
                    endVideoTestLocked(rebind = true)
                    return@withLock
                }
                val white = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023
                val bitShift = RawBin.shiftTo10Bit(white)
                if (bitShift > 0) {
                    Log.i(TAG, "raw test: scaling white level $white (>>$bitShift) into 10-bit clip")
                }
                val pattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
                val black = IntArray(4) { i -> pattern?.getOffsetForIndex(i % 2, i / 2) ?: 64 }
                val cfa = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
                val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
                val dir = File(context.getExternalFilesDir(null) ?: context.cacheDir, "raw-test").apply { mkdirs() }
                val binnedW = RawBin.binnedWidth(reader.width)
                val binnedH = RawBin.binnedHeight(reader.height)
                val needed = RawBin.packedBytes(binnedW * binnedH).toLong() * fps * seconds
                val free = StorageMonitor.availableBytes(dir)
                if (free < 2 * needed) {
                    Log.w(TAG, "raw test: ${free / 1_000_000} MB free, needs twice ${needed / 1_000_000} MB; not recording")
                    endVideoTestLocked(rebind = true)
                    return@withLock
                }
                val recorder = runCatching {
                    RawRecorder(
                        context, File(dir, "raw$fps-$stamp.slvraw"), reader.width, reader.height, fps, cfa, black, white,
                        isoCeiling = advertisedMaxIso, colour = clipColour(chars), label = "raw$fps",
                    )
                }.onFailure { Log.w(TAG, "raw test: recorder setup failed", it) }.getOrNull()
                if (recorder == null) {
                    endVideoTestLocked(rebind = true)
                    return@withLock
                }
                rawRecorder = recorder
                cameraHandler.post { applyPreviewRepeating() }
                Log.i(TAG, "raw test: recording RAW at $fps fps for $seconds s")
                videoTimer = lifecycleScope.launch {
                    kotlinx.coroutines.delay(seconds * 1000L)
                    lifecycleScope.launch { stopVideoTestNow("time up", rebind = true) }
                }
            }
        }
    }

    /** The bound camera's colour data and orientation, for a RAW clip's header (so it develops without a template DNG). */
    private fun clipColour(chars: CameraCharacteristics, orientationOverride: Int? = null): RawClip.Colour {
        fun matrix(key: CameraCharacteristics.Key<ColorSpaceTransform>): IntArray =
            IntArray(18).also { out -> chars.get(key)?.copyElements(out, 0) }
        return RawClip.Colour(
            colorMatrix1 = matrix(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1),
            colorMatrix2 = matrix(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2),
            forwardMatrix1 = matrix(CameraCharacteristics.SENSOR_FORWARD_MATRIX1),
            forwardMatrix2 = matrix(CameraCharacteristics.SENSOR_FORWARD_MATRIX2),
            calibration1 = matrix(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1),
            calibration2 = matrix(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2),
            illuminant1 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) ?: 0,
            illuminant2 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() ?: 0,
            orientation = orientationOverride ?: exifOrientationFor(captureOrientationDegrees()),
            make = Build.MANUFACTURER,
            model = Build.MODEL,
        )
    }

    /** Ends the video test early (`--es silvr.video stop`). */
    fun stopVideoTest() {
        lifecycleScope.launch { stopVideoTestNow("stopped from adb", rebind = true) }
    }

    private suspend fun stopVideoTestNow(reason: String, rebind: Boolean) {
        if (videoTest == null && rawTest == null) return
        videoMutex.withLock {
            if (videoTest == null && rawTest == null) return@withLock
            Log.i(TAG, "${if (rawTest != null) "raw" else "video"} test: stopping ($reason)")
            endVideoTestLocked(rebind)
        }
    }

    /** Stops the recording, finishes the file, and puts back the session the test replaced. Holds [videoMutex]. */
    private suspend fun endVideoTestLocked(rebind: Boolean) {
        videoTimer?.cancel()
        videoTimer = null
        rawRecorder?.let { recorder ->
            // Frames stop going to the RAW reader first; any still in flight are closed unprocessed.
            rawTest = null
            cameraHandler.post { applyPreviewRepeating() }
            val rawSummary = withContext(Dispatchers.IO) { recorder.finish() }
            Log.i(RawRecorder.TAG, rawSummary)
            Log.i(RawRecorder.TAG, "raw test file: ${recorder.file.path}, ${recorder.file.length()} bytes")
        }
        rawRecorder = null
        rawTest = null
        val summary = renderer.stopVideo()
        if (summary != null) Log.i("SilvrVideo", summary)
        videoEncoder?.let { encoder ->
            val clean = withContext(Dispatchers.IO) { encoder.finish() }
            Log.i(
                "SilvrVideo",
                "video test file: ${encoder.file?.path}, ${encoder.file?.length() ?: 0} bytes, finished cleanly=$clean" +
                    (encoder.failure?.let { ", encoder failure: $it" } ?: ""),
            )
        }
        videoEncoder = null
        videoTest = null
        updateCaptureActive()
        val restore = videoRestoreBind
        videoRestoreBind = null
        if (restore != null) {
            if (rebind) {
                bind(restore.owner, restore.front, restore.raw, restore.preferRawOnly, keepEv = _ui.value.ev, videoMode = restore.videoMode)
            } else {
                bindMutex.withLock { desiredBind = restore }
            }
        }
    }

    // endregion

    // region Production RAW video capture (docs/plan-video-mode.md)

    /**
     * Starts production 10-bit binned RAW video recording into [shot]'s folder (`raw.slvraw` +
     * optional `audio.pcm`) on the back camera at locked [fps] (`24` or `30`) and `1×` zoom.
     *
     * Automatically stops when free space reaches [StorageMonitor.reserveBytes] or when the camera
     * stops, invoking [onFinished] with the final [RecordedClipResult] (or `null` if recording
     * could not start).
     */
    fun startVideoRecording(
        shot: Shot,
        fps: Int,
        aspect: VideoAspect,
        recordAudio: Boolean,
        stopMark: Int = this.stopMark,
        onStartSettled: (Boolean) -> Unit = {},
        onFinished: (RecordedClipResult?) -> Unit = {},
    ) {
        val stopsAtCall = stopMark
        lifecycleScope.launch {
            var started = false
            var settled = false
            fun settleStart(enteringStarting: Boolean) {
                if (!settled) {
                    settled = true
                    onStartSettled(enteringStarting)
                }
            }
            var claim = 0
            try {
                videoMutex.withLock {
                    if (videoTest != null || rawTest != null || activeVideoRecording != null) {
                        Log.w(TAG, "video capture: already recording")
                        return@withLock
                    }
                    // The camera may still be opening; a stop meanwhile ends the wait at once.
                    val ready = withTimeoutOrNull(VIDEO_READY_WAIT_MS) {
                        combine(ui, stopRequests) { u, stops -> u.ready || stops != stopsAtCall }.first { it }
                    }
                    if (stopRequests.value != stopsAtCall) {
                        Log.i(TAG, "video capture: stopped before it started")
                        return@withLock
                    }
                    if (ready == null) {
                        Log.w(TAG, "video capture: camera isn't ready")
                        return@withLock
                    }
                    _videoRecording.value = VideoRecordingState.Starting
                    settleStart(true)
                    // No new still from here on; one already under way (a flash shot's precapture,
                    // a RAW HDR burst) finishes first, since rebinding or taking the RAW frames
                    // under it would lose it.
                    recordingClaimsCamera = true
                    claim = ++recordingClaim
                    if (!awaitCapturesDone(capturesInFlight, LEAVE_CAPTURE_WAIT_MS)) {
                        Log.w(TAG, "video capture: a still capture is still running; not recording")
                        return@withLock
                    }
                    // Stopped (the shutter again, or the app left) while a still finished.
                    if (stopRequests.value != stopsAtCall) {
                        Log.i(TAG, "video capture: stopped before it started")
                        return@withLock
                    }
                    val needsRebind = front || !rawActive || !rawOnly || rawReader == null || !videoModeActive || currentZoom != 1f
                    val restore = if (needsRebind) desiredBind else null
                    if (needsRebind) {
                        val owner = restore?.owner ?: return@withLock
                        bind(owner, front = false, raw = true, preferRawOnly = true, keepEv = _ui.value.ev, videoMode = true)
                    }
                    if (stopRequests.value != stopsAtCall) {
                        Log.i(TAG, "video capture: stopped before it started")
                        // Give the stills their camera back the way the stop asked.
                        restore?.let { restoreStillsCamera(it, stopRebinds) }
                        return@withLock
                    }
                    val reader = rawReader
                    val chars = cameraChars
                    if (reader == null || chars == null || captureSession == null) {
                        Log.w(TAG, "video capture: RAW video session didn't bind")
                        restore?.let { bind(it.owner, it.front, it.raw, it.preferRawOnly, keepEv = _ui.value.ev, videoMode = it.videoMode) }
                        _videoRecording.value = VideoRecordingState.Idle
                        return@withLock
                    }
                    val white = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023
                    val bitShift = RawBin.shiftTo10Bit(white)
                    if (bitShift > 0) {
                        Log.i(TAG, "video capture: scaling sensor white level $white (>>$bitShift) into 10-bit clip")
                    }
                    val binnedW = RawBin.binnedWidth(reader.width)
                    val binnedH = RawBin.binnedHeight(reader.height)
                    if (binnedW < 4 || binnedH < 2) {
                        Log.w(TAG, "video capture: RAW size ${reader.width}x${reader.height} is too small to bin")
                        restore?.let { bind(it.owner, it.front, it.raw, it.preferRawOnly, keepEv = _ui.value.ev, videoMode = it.videoMode) }
                        _videoRecording.value = VideoRecordingState.Idle
                        return@withLock
                    }
                    val snapRotation = targetRotation
                    val recordedDeviceRotation = fromSurfaceRotation(snapRotation)
                    val rawOrient = exifOrientationFor(captureOrientationDegrees(snapRotation))
                    val effectiveOrient = aspect.effectiveExifOrientation(rawOrient)
                    val rotated90 = effectiveOrient == ExifInterface.ORIENTATION_ROTATE_90 ||
                        effectiveOrient == ExifInterface.ORIENTATION_ROTATE_270 ||
                        effectiveOrient == ExifInterface.ORIENTATION_TRANSPOSE ||
                        effectiveOrient == ExifInterface.ORIENTATION_TRANSVERSE
                    val orientedW = if (rotated90) binnedH else binnedW
                    val orientedH = if (rotated90) binnedW else binnedH
                    val (outW, outH) = aspect.outputSize(orientedW, orientedH)
                    val bitrateBps = VideoStocks.bitrateFor(outW, outH, fps)
                    val pattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
                    val black = IntArray(4) { i -> pattern?.getOffsetForIndex(i % 2, i / 2) ?: 64 }
                    val cfa = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
                    val tsSource = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
                    val timebase = AudioSync.timebaseForCameraTimestampSource(tsSource)
                    val clipColourData = clipColour(chars, orientationOverride = effectiveOrient)
                    val rawFile = File(shot.dir, "raw.slvraw")
                    val audioFile = File(shot.dir, "audio.pcm")

                    class SetupResult(
                        val avail: Long,
                        val pendingBytes: Long,
                        val recorder: RawRecorder?,
                        val audioRecorder: AudioClipRecorder?,
                        val lowSpace: Boolean,
                    )

                    val setup = withContext(Dispatchers.IO) {
                        val avail = StorageMonitor.availableBytes(shot.dir)
                        val pendingBytes = runCatching { pendingClipBytes() }.getOrDefault(0L)
                        if (StorageMonitor.shouldAutoStop(avail, 0L, bitrateBps, recordAudio, pendingBytes)) {
                            return@withContext SetupResult(avail, pendingBytes, null, null, lowSpace = true)
                        }
                        val audioRecorder = if (recordAudio) {
                            AudioClipRecorder(context, audioFile, timebase).takeIf { it.start() }
                        } else {
                            null
                        }
                        val hasAudio = audioRecorder != null
                        val recorder = runCatching {
                            RawRecorder(
                                context = context,
                                file = rawFile,
                                width = reader.width,
                                height = reader.height,
                                fps = fps,
                                cfa = cfa,
                                black = black,
                                white = white,
                                isoCeiling = advertisedMaxIso,
                                colour = clipColourData,
                                label = shot.id,
                                mp4BitrateBps = bitrateBps,
                                includeAudio = hasAudio,
                                pendingMp4Bytes = pendingClipBytes,
                                onProgress = { p ->
                                    _videoRecording.update { cur ->
                                        if (cur is VideoRecordingState.Recording && cur.shotId == shot.id) {
                                            cur.copy(
                                                elapsedMs = p.elapsedMs,
                                                framesWritten = p.framesWritten,
                                                bytesWritten = p.bytesWritten,
                                                remainingSeconds = p.remainingSeconds,
                                                lowStorage = p.lowStorage,
                                                criticalStorage = p.criticalStorage,
                                            )
                                        } else {
                                            cur
                                        }
                                    }
                                },
                                onLowStorageStop = { stopVideoRecording("storage reserve reached") },
                            )
                        }.onFailure {
                            Log.w(TAG, "video capture: RawRecorder setup failed", it)
                            runCatching { audioRecorder?.stop() }
                            runCatching { audioFile.delete() }
                        }.getOrNull()
                        SetupResult(avail, pendingBytes, recorder, if (recorder != null) audioRecorder else null, lowSpace = false)
                    }

                    if (setup.lowSpace) {
                        Log.w(TAG, "video capture: free space ${setup.avail / 1_000_000} MB is at or below reserve")
                        restore?.let { bind(it.owner, it.front, it.raw, it.preferRawOnly, keepEv = _ui.value.ev, videoMode = it.videoMode) }
                        _videoRecording.value = VideoRecordingState.Idle
                        return@withLock
                    }
                    val recorder = setup.recorder
                    val audioRecorder = setup.audioRecorder
                    if (recorder == null) {
                        restore?.let { bind(it.owner, it.front, it.raw, it.preferRawOnly, keepEv = _ui.value.ev, videoMode = it.videoMode) }
                        _videoRecording.value = VideoRecordingState.Idle
                        return@withLock
                    }
                    if (stopRequests.value != stopsAtCall || captureSession == null || cameraDevice == null || rawReader !== reader) {
                        Log.i(TAG, "video capture: aborted during setup (stopped=${stopRequests.value != stopsAtCall}, cameraLost=${captureSession == null || cameraDevice == null})")
                        withContext(NonCancellable + Dispatchers.IO) {
                            runCatching { audioRecorder?.stop() }
                            runCatching { recorder.finishWithResult() }
                            runCatching { rawFile.delete() }
                            runCatching { audioFile.delete() }
                        }
                        if (stopRequests.value != stopsAtCall) {
                            restore?.let { restoreStillsCamera(it, stopRebinds) }
                        }
                        _videoRecording.value = VideoRecordingState.Idle
                        return@withLock
                    }

                    val hasAudio = audioRecorder != null
                    val rawRate = StorageMonitor.bytesPerSecond(binnedW, binnedH, fps, hasAudio)
                    val initialRem = StorageMonitor.remainingSeconds(setup.avail, rawRate, 0L, bitrateBps, hasAudio, setup.pendingBytes)
                    val session = ActiveVideoSession(
                        shot = shot,
                        fps = fps,
                        exifOrientation = effectiveOrient,
                        recorder = recorder,
                        audio = audioRecorder,
                        restoreBind = restore,
                        onFinished = onFinished,
                    )
                    activeVideoRecording = session
                    rawRecorder = recorder
                    rawRecordFps = fps
                    updateCaptureActive()
                    _videoRecording.value = VideoRecordingState.Recording(
                        shotId = shot.id,
                        elapsedMs = 0L,
                        framesWritten = 0,
                        bytesWritten = 0L,
                        remainingSeconds = initialRem,
                        lowStorage = initialRem <= StorageMonitor.LOW_REMAINING_SECONDS,
                        criticalStorage = initialRem <= StorageMonitor.CRITICAL_REMAINING_SECONDS,
                        hasAudio = hasAudio,
                        fps = fps,
                        deviceRotationDegrees = recordedDeviceRotation,
                    )
                    cameraHandler.post { applyPreviewRepeating() }
                    Log.i(TAG, "video capture: recording ${shot.id} at $fps fps, aspect=${aspect.label}, orient=$effectiveOrient, audio=$hasAudio")
                    started = true
                }
            } finally {
                settleStart(false)
                // Runs after the mutex is released, so a start queued behind this one may already
                // have claimed the camera: leave its claim and its Starting state alone.
                if (!started) {
                    if (claim != 0 && claim == recordingClaim) {
                        recordingClaimsCamera = false
                        if (activeVideoRecording == null) _videoRecording.value = VideoRecordingState.Idle
                    }
                    onFinished(null)
                }
            }
        }
    }

    /** Stops the active production RAW video recording cleanly and invokes its completion callback. */
    fun stopVideoRecording(reason: String = "user") {
        lifecycleScope.launch { stopVideoRecordingNow(reason, rebind = true) }
    }

    /** Stops the active production RAW video recording and waits for `.slvraw` and `audio.pcm` to flush. */
    suspend fun stopVideoRecordingNow(reason: String, rebind: Boolean): RecordedClipResult? {
        // Any start still on its way gives up instead of recording after this stop.
        stopRebinds = rebind
        stopRequests.update { it + 1 }
        if (activeVideoRecording == null) {
            if (_videoRecording.value == VideoRecordingState.Starting) Log.i(TAG, "video capture: stop while starting ($reason)")
            return null
        }
        return videoMutex.withLock {
            val active = activeVideoRecording ?: return null
            Log.i(TAG, "video capture: stopping ${active.shot.id} ($reason)")
            _videoRecording.value = VideoRecordingState.Stopping
            rawRecordFps = null
            rawRecorder = null
            cameraHandler.post { applyPreviewRepeating() }
            try {
                val (rawResult, audioResult) = withContext(Dispatchers.IO) {
                    val audio = active.audio?.stop()
                    val raw = active.recorder.finishWithResult()
                    raw to audio
                }
                Log.i(RawRecorder.TAG, rawResult.summary)
                activeVideoRecording = null
                updateCaptureActive()
                _videoRecording.value = VideoRecordingState.Idle
                val clipResult = RecordedClipResult(
                    shot = active.shot,
                    framesWritten = rawResult.framesWritten,
                    durationMs = rawResult.durationMs,
                    width = rawResult.width,
                    height = rawResult.height,
                    fps = active.fps,
                    exifOrientation = active.exifOrientation,
                    firstFrameTimestampNs = rawResult.firstFrameTimestampNs,
                    hasAudio = audioResult?.hasAudio == true,
                    audioStartNs = audioResult?.audioStartNs,
                    droppedFrames = rawResult.droppedFrames,
                    stoppedByStorageLimit = rawResult.stoppedByStorageLimit,
                    failure = rawResult.failure,
                    audioRateHz = audioResult?.measuredRateHz,
                )
                // The clip is recorded: hand it on now, before the rebind, which a closing
                // activity's release may cancel.
                runCatching { active.onFinished(clipResult) }.onFailure { Log.w(TAG, "video capture: ${active.shot.id}'s completion failed", it) }
                val restore = active.restoreBind
                if (restore != null) {
                    try {
                        restoreStillsCamera(restore, rebind)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // The clip is recorded either way: it already went to develop.
                        Log.w(TAG, "video capture: rebinding after ${active.shot.id} failed", e)
                    }
                }
                clipResult
            } finally {
                // Whatever failed above, the camera is the stills' again.
                if (activeVideoRecording === active) {
                    activeVideoRecording = null
                    updateCaptureActive()
                    _videoRecording.value = VideoRecordingState.Idle
                }
                recordingClaimsCamera = false
            }
        }
    }

    // endregion

    private fun activeAeMode(): Int {
        if (!hasFlashUnit || front) return CaptureRequest.CONTROL_AE_MODE_ON
        return when (flash) {
            FlashMode.Off -> CaptureRequest.CONTROL_AE_MODE_ON
            FlashMode.Auto -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
            FlashMode.On -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
        }
    }

    /** API 30+ zooms with CONTROL_ZOOM_RATIO when supported (3A regions then in post-zoom coordinates), else a crop region. */
    private fun usesZoomRatio(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && zoomRatioSupported && maxZoom > minZoom

    private fun applyZoom(builder: CaptureRequest.Builder) {
        if (usesZoomRatio()) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoom)
            return
        }
        val array = activeArray ?: return
        val r = zoomCropRegion(array.width(), array.height(), currentZoom)
        builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(r[0], r[1], r[2], r[3]))
    }

    private fun resetTapFocus() {
        afRegions = null
        aeRegions = null
        tapFocusModeActive = false
        applyPreviewRepeating()
    }

    /**
     * Undoes the phone's colour matrix for this frame and applies the RAW's, when it changes,
     * then Lab white balance's cast from the camera's grey ([neutral], what the DNG records as
     * `AsShotNeutral`), the same one the develop puts back.
     */
    private fun updateViewfinderColor(t: ColorSpaceTransform, neutral: Array<Rational>?) {
        val rgb = rgbFromCamera ?: return
        val ccm = FloatArray(9) { i -> t.getElement(i % 3, i / 3).toFloat() }
        val grey = neutral?.takeIf { it.size >= 3 }?.let { n -> FloatArray(3) { n[it].toFloat() } }
        val greyMoved = grey == null || lastNeutral == null ||
            (0 until 3).any { kotlin.math.abs(grey[it] - lastNeutral!![it]) > NEUTRAL_EPSILON }
        if (lastCcm?.contentEquals(ccm) == true && !greyMoved) return
        val first = lastCcm == null
        lastCcm = ccm
        if (greyMoved) {
            lastNeutral = grey
            lastCast = labCast(grey)
        }
        val correction = CameraColor.correction(rgb, ccm).let { c -> lastCast?.let { CameraColor.multiply(it, c) } ?: c }
        renderer.cameraColor = correction
        if (first) Log.i(TAG, "viewfinder colour: CCM ${ccm.joinToString { "%.3f".format(it) }} → correction ${correction.joinToString { "%.3f".format(it) }}")
    }

    /** The viewfinder's Lab cast for the camera's grey [neutral]; null for none. */
    private fun labCast(neutral: FloatArray?): FloatArray? {
        if (wbKelvin != null || neutral == null) return null
        val color = DngColor(neutral, calibration ?: return null)
        val cast = when (viewfinderCast) {
            ViewfinderCast.Off -> null
            ViewfinderCast.Negative -> LabWhiteBalance.forNegative(color)
            ViewfinderCast.FilmBalance -> LabWhiteBalance.forFilmBalance(color)
        } ?: return null
        return LabWhiteBalance.castMatrix(cast)
    }

    /**
     * Logs the camera's colour and RAW facts the develop doesn't use yet (film-look report change
     * 9): whether its per-unit calibration differs from identity (negs, through rawler, ignores
     * the DNG's CameraCalibration and ForwardMatrix), whether lens shading is already in the RAW,
     * and how far it boosts gain after the RAW.
     */
    private fun logCameraFacts(chars: CameraCharacteristics) {
        fun matrix(t: ColorSpaceTransform?) =
            t?.let { m -> (0 until 9).joinToString(" ") { "%.3f".format(m.getElement(it % 3, it / 3).toFloat()) } } ?: "none"
        Log.i(
            TAG,
            "camera facts: hardware level ${chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)}, " +
                // Shutter priority's speeds and the film-exposure plan's table (docs/plan-film-exposure.md).
                "exposure time ${chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)} ns, " +
                "ISO ${chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)}, " +
                "max frame duration ${chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION)} ns, " +
                "lens shading in RAW ${chars.get(CameraCharacteristics.SENSOR_INFO_LENS_SHADING_APPLIED)}, " +
                "post-RAW boost range ${chars.get(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE)}, " +
                "calibration1 [${matrix(chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1))}], " +
                "calibration2 [${matrix(chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2))}], " +
                "forward1 [${matrix(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1))}], " +
                "forward2 [${matrix(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2))}]",
        )
    }

    private fun sensorColor(chars: CameraCharacteristics): FloatArray? {
        readCalibration(chars)?.let { return it.ccm(6504) }
        val daylight = CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D65
        val illuminant1 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)
        val illuminant2 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt()
        val t1 = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)
        val t2 = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)
        val t = when {
            illuminant1 == daylight && t1 != null -> t1
            illuminant2 == daylight && t2 != null -> t2
            else -> t2 ?: t1
        } ?: return null
        return CameraColor.rgbFromCamera(FloatArray(9) { i -> t.getElement(i % 3, i / 3).toFloat() })
    }

    /**
     * The user's exposure compensation. Minus compensation is hardware compensation, real light;
     * plus compensation on a RAW shot without the flash goes to the film instead
     * ([CameraUi.filmEv], [ExposureSplit]), so the highlights the sensor keeps roll off on the
     * negative. Anything else (camera JPEG, flash, video) stays hardware compensation.
     */
    fun setExposure(ev: Float) {
        val ui = _ui.value
        val index = (ev / ui.evStep).roundToInt()
        val clamped = index.coerceIn(evRange.lower, evRange.upper)
        evIndex = clamped
        _ui.value = ui.copy(ev = clamped * ui.evStep, filmEv = filmEvFor(ui.evStep))
        cameraHandler.post { applyPreviewRepeating() }
    }

    /** Whether plus compensation goes to the film on the bound camera now ([ExposureSplit]). */
    private fun plusOnFilm(): Boolean = ExposureSplit.plusOnFilm(
        rawBound = rawActive,
        videoMode = videoModeActive,
        flashMayFire = hasFlashUnit && !front && flash != FlashMode.Off,
    )

    /** The compensation index the sensor gets: the user's, less what goes to the film. */
    private fun sensorEvIndex(): Int = ExposureSplit.sensorIndex(evIndex, plusOnFilm())

    /** The film's share of the user's compensation in EV, at [step] EV per index. */
    private fun filmEvFor(step: Float): Float = ExposureSplit.filmIndex(evIndex, plusOnFilm()) * step

    fun setZoom(ratio: Float) {
        if (videoModeActive || activeVideoRecording != null) return
        val ui = _ui.value
        val r = ratio.coerceIn(ui.minZoom, ui.maxZoom)
        currentZoom = r
        _ui.value = ui.copy(zoom = r)
        cameraHandler.post { applyPreviewRepeating() }
    }

    /** Focus and meter at a point given in the viewfinder's normalized coordinates (0..1, top-left). */
    @JvmOverloads
    fun focus(x: Float, y: Float, aspectPortrait: Float = SENSOR_PORTRAIT_ASPECT) {
        val array = activeArray ?: return
        val session = captureSession ?: return
        if (previewSurface == null) return
        val orient = ((sensorOrientation % 360) + 360) % 360
        val sensorAspect = if (array.width() > 0 && array.height() > 0) {
            if (orient == 90 || orient == 270) array.height().toFloat() / array.width().toFloat()
            else array.width().toFloat() / array.height().toFloat()
        } else {
            SENSOR_PORTRAIT_ASPECT
        }
        val (su, sv) = mapViewfinderToSensor(x, y, aspectPortrait, front, sensorAspect, orient)
        // 3A regions are relative to the active array: (0, 0) is its top-left, whatever its offset on the sensor.
        val r = focusRegion(su, sv, 0, 0, array.width(), array.height(), currentZoom, usesZoomRatio())
        val rect = MeteringRectangle(r[0], r[1], r[2], r[3], 800)

        cameraHandler.post {
            cameraHandler.removeCallbacks(focusResetRunnable)
            afRegions = if (maxAfRegions > 0) arrayOf(rect) else null
            aeRegions = if (maxAeRegions > 0) arrayOf(rect) else null
            tapFocusModeActive = true
            applyPreviewRepeating()
            // Build the AF trigger from previewRequest() so an active RAW video recording keeps
            // rawTarget, locked fps, antibanding, and lens-shading metadata without dropping a frame.
            previewRequest()?.let { trigger ->
                trigger.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                trigger.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                runCatching { session.capture(trigger.build(), previewCallback, cameraHandler) }
            }
            cameraHandler.postDelayed(focusResetRunnable, 4_000L)
        }
    }

    /** Device rotation for the next capture, from an orientation listener (portrait UI is locked). */
    fun setTargetRotation(rotation: Int) {
        targetRotation = rotation
    }

    /**
     * Captures a single frame ([Shot]) using the active Camera2 session. [onExposureEnd] runs on
     * the camera thread when the frame's exposure ends (its start plus the metered exposure time),
     * for the shutter's closing sound; it doesn't run if the frame never starts.
     */
    fun capture(shot: Shot, onExposureEnd: () -> Unit = {}, onResult: (Boolean) -> Unit) {
        val session = captureSession
        val chars = cameraChars
        if (session == null || chars == null) {
            onResult(false)
            return
        }
        if (recordingClaimsCamera) {
            Log.w(TAG, "capture: a recording holds the camera")
            onResult(false)
            return
        }
        val wantRaw = rawActive && rawReader != null
        val wantJpeg = !rawOnly && jpegReader != null
        if (!wantRaw && !wantJpeg) {
            onResult(false)
            return
        }
        val isoCeiling = advertisedMaxIso
        capturesInFlight.update { it + 1 }
        updateCaptureActive()
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                captureSingle(shot, session, chars, wantRaw, wantJpeg, isoCeiling, onExposureEnd, onResult)
            } finally {
                capturesInFlight.update { it - 1 }
                updateCaptureActive()
            }
        }
    }

    /** [capture]'s work: flash metering when the flash will fire, then the frame. */
    private suspend fun captureSingle(
        shot: Shot,
        session: CameraCaptureSession,
        chars: CameraCharacteristics,
        wantRaw: Boolean,
        wantJpeg: Boolean,
        isoCeiling: Int,
        onExposureEnd: () -> Unit,
        onResult: (Boolean) -> Unit,
    ) {
        var delivered = false
        try {
            val needFlashPrecapture = hasFlashUnit && !front && (flash == FlashMode.On || (flash == FlashMode.Auto && latestAeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED))
            if (needFlashPrecapture) runAePrecapture()

            // Shutter priority (never with the flash): the chosen speed, the gain from the meter.
            val held = activeShutterNs()?.takeIf { !needFlashPrecapture }?.let {
                ShutterPriority.exposure(meteredExposureNs, meteredIso, it, minIso, maxHdrIso)
            }
            if (held != null) {
                Log.i(TAG, "${shot.id}: shutter priority ${held.timeNs / 1000} µs at ISO ${held.iso}, metered ${meteredExposureNs / 1000} µs at ISO $meteredIso (%+.2f EV off the meter)".format(held.errorEv))
            }
            val slot = singleShotSlot(
                shot, wantRaw, wantJpeg, mirror = front,
                timeNs = held?.timeNs ?: meteredExposureNs,
                iso = held?.iso ?: meteredIso,
            )
            slot.rawPart?.delete()
            slot.jpegPart?.delete()

            val req = buildBaseRequest(CameraDevice.TEMPLATE_STILL_CAPTURE) ?: return
            req.setTag(slot)
            if (wantRaw) {
                rawReader?.surface?.let { req.addTarget(it) }
                if (lensShadingMapSupported) {
                    req.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                }
            }
            if (wantJpeg) {
                jpegReader?.surface?.let { req.addTarget(it) }
                req.set(CaptureRequest.JPEG_ORIENTATION, captureOrientationDegrees())
                req.set(CaptureRequest.JPEG_QUALITY, 98.toByte())
            }
            if (held != null) {
                req.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                req.set(CaptureRequest.SENSOR_EXPOSURE_TIME, held.timeNs)
                req.set(CaptureRequest.SENSOR_SENSITIVITY, held.iso)
                applyFrameDuration(req, held.timeNs)
            } else {
                req.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, sensorEvIndex())
                req.set(CaptureRequest.CONTROL_AE_MODE, activeAeMode())
            }
            if (tapFocusModeActive) {
                afRegions?.let { req.set(CaptureRequest.CONTROL_AF_REGIONS, it) }
                aeRegions?.let { req.set(CaptureRequest.CONTROL_AE_REGIONS, it) }
            }

            val capturedIso = AtomicInteger(slot.iso)
            val capturedBoost = AtomicInteger(0)
            val coordinator = newCapture(
                chars = chars,
                exifOrientation = exifOrientationFor(captureOrientationDegrees()),
                totalSlots = 1,
                onSlotDone = { s, result ->
                    result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { capturedIso.set(it) }
                    result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST)?.let { capturedBoost.set(it) }
                    if (held != null) {
                        // A camera may shorten a long manual exposure: the log shows whether it did.
                        val rTime = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: s.timeNs
                        Log.i(TAG, "${shot.id}: shutter priority asked ${s.timeNs / 1000}µs/ISO${s.iso} actual ${rTime / 1000}µs/ISO${capturedIso.get()}")
                    }
                },
            )
            val ok = executeCaptureRequests(session, listOf(req.build()), coordinator, CAPTURE_TIMEOUT_MS, onExposureEnd)
            if (needFlashPrecapture) {
                cameraHandler.post { applyPreviewRepeating() }
            }
            if (ok && wantRaw) recordSensorGain(shot, capturedIso.get(), isoCeiling, capturedBoost.get())
            delivered = true
            onResult(ok && shot.source != null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "captureSingle failed", e)
        } finally {
            if (!delivered) onResult(false)
        }
    }

    /**
     * Notes on [shot] the gain the camera applied after the RAW for it: the POCO's front camera
     * reports ISO 3072 in a dim room against a range of 50–800, and the gain past 800 is the
     * ISP's, on the preview and the camera's JPEG but not in the RAW, which then develops about
     * 2 EV darker than the viewfinder. Android's own name for such gain is
     * CONTROL_POST_RAW_SENSITIVITY_BOOST ([boost], 100 = none; 0 when not reported): only
     * SENSOR_SENSITIVITY reaches the RAW. The larger of the two counts, so a camera that folds
     * the boost into its reported ISO isn't corrected twice. RAW HDR frames stay within the range.
     */
    private fun recordSensorGain(shot: Shot, iso: Int, isoCeiling: Int, boost: Int) {
        val gainEv = postRawGainEv(iso, isoCeiling, boost)
        Log.i(TAG, "${shot.id}: ISO $iso (advertised top $isoCeiling), post-RAW boost ${if (boost > 0) "$boost" else "not reported"}")
        if (gainEv <= 0f) return
        shot.update { it.copy(sensorGainEv = gainEv) }
        Log.i(TAG, "${shot.id}: gain after the RAW; it develops ${"+%.2f".format(gainEv)} EV brighter to match")
    }

    /**
     * Runs the AE precapture sequence (flash metering) and waits until it has finished, or
     * [PRECAPTURE_TIMEOUT_MS]. See [PrecaptureSequence] for when it counts as finished.
     */
    private suspend fun runAePrecapture() {
        val session = captureSession ?: return
        val waiter = PrecaptureWaiter(precaptureSkipAfter)
        cameraHandler.post {
            // The preview's own settings (AF mode, regions, EV), so the trigger frame doesn't reset tap focus.
            val b = previewRequest()
            if (b == null) {
                waiter.done.complete(Unit)
                return@post
            }
            b.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            b.setTag(PRECAPTURE_TRIGGER)
            aePrecaptureWaiter = waiter
            runCatching { session.capture(b.build(), previewCallback, cameraHandler) }.onFailure {
                Log.w(TAG, "AE precapture trigger failed", it)
                if (aePrecaptureWaiter === waiter) aePrecaptureWaiter = null
                waiter.done.complete(Unit)
            }
        }
        if (withTimeoutOrNull(PRECAPTURE_TIMEOUT_MS) { waiter.done.await() } == null) {
            Log.w(TAG, "AE precapture didn't finish in $PRECAPTURE_TIMEOUT_MS ms; capturing anyway")
        }
        cameraHandler.post { if (aePrecaptureWaiter === waiter) aePrecaptureWaiter = null }
    }

    /**
     * Whether RAW HDR can run now: RAW is bound and metered within manual ISO bounds, or shutter
     * priority holds a speed.
     */
    val hdrReady: Boolean get() = rawActive && manualSensorSupported && rawReader != null && meteredExposureNs > 0 &&
        // Shutter priority holds the ISO within range itself, and the film takes what it can't reach.
        (activeShutterNs() != null || meteredIso in 1..maxHdrIso)

    /**
     * Captures the multi-frame HDR/stack RAW sequence via a single Camera2 `captureBurst()`,
     * embedding manual per-frame `(timeNs, iso)` directly into each request and keeping
     * `STATISTICS_LENS_SHADING_MAP_MODE_ON` so `DngCreator` writes `OpcodeList2` (`GainMap`).
     * A handheld long exposure ([longExposurePlan]) is a burst too, of short frames at the meter;
     * [onFrame]'s `longExposure` says which, so negs merges it as one.
     */
    suspend fun captureHdr(
        shot: Shot,
        forceNightStack: Boolean = false,
        /** Runs on the camera thread when the last frame's exposure ends: the burst is over. */
        onExposureEnd: () -> Unit = {},
        onFrame: (frame: File, timeNs: Long, iso: Int, longExposure: Boolean) -> Unit = { _, _, _, _ -> },
    ): List<String>? {
        val session = captureSession ?: return null
        val chars = cameraChars ?: return null
        val rReader = rawReader ?: return null
        if (!hdrReady) return null
        if (recordingClaimsCamera) {
            Log.w(TAG, "RAW HDR: a recording holds the camera")
            return null
        }

        val t0 = meteredExposureNs
        val iso0 = meteredIso
        val brackets = mutableListOf<String>()
        val started = System.currentTimeMillis()
        bracketing = true
        capturesInFlight.update { it + 1 }
        updateCaptureActive()
        var completed = false
        try {
            val fullPlan = hdrBurstPlan(t0, iso0, forceNightStack)
            // A held speed slower than a sharp handheld frame: short frames that add up to it.
            val long = longExposurePlan()
            val longExposure = long != null
            // Shutter priority: every frame at the chosen speed (or a long exposure's frame
            // length), the gain from the meter.
            val held = activeShutterNs()?.let { ShutterPriority.exposure(t0, iso0, long?.frameNs ?: it, minIso, maxHdrIso) }
            val plan = when {
                long != null -> List(long.frames) { 0 to LongExposure.frameName(it) }
                held != null -> ShutterPriority.burstPlan(fullPlan)
                else -> fullPlan
            }
            // Named from the plan itself, so the log can't fall behind it.
            val kind = when {
                long != null -> "long exposure of ${long.frames} frames for ${activeShutterNs()?.div(1000)} µs"
                forceNightStack -> "forced night stack"
                fullPlan.size >= 4 -> "dim light"
                else -> "good light"
            }
            val frames = plan.joinToString(", ") { (ev, _) -> if (ev > 0) "+$ev" else "$ev" }
            val priority = held?.let { ", shutter priority ${it.timeNs / 1000} µs at ISO ${it.iso} (%+.2f EV off the meter)".format(it.errorEv) } ?: ""
            Log.i(TAG, "RAW HDR captureBurst: metered ${t0 / 1000} µs at ISO $iso0, $kind: frames $frames EV$priority")
            val heldFocus = if (afSettled) settledFocus else null
            val slots = burstSlots(
                shot, plan, held?.timeNs ?: t0, held?.iso ?: iso0, minIso, maxHdrIso,
                wantJpeg = !rawOnly && jpegReader != null,
                mirror = front,
                minExposureNs = if (minExposureNs > 0L) minExposureNs else MIN_EXPOSURE_NS,
                maxExposureNs = maxExposureNs,
            )
            brackets += slots.drop(1).mapNotNull { it.rawTarget?.name }
            val requests = ArrayList<CaptureRequest>(slots.size)

            for (slot in slots) {
                slot.rawPart?.delete()
                slot.jpegPart?.delete()
                val builder = buildBaseRequest(CameraDevice.TEMPLATE_STILL_CAPTURE) ?: return null
                builder.setTag(slot)
                builder.addTarget(rReader.surface)
                if (slot.jpegPart != null) {
                    jpegReader?.surface?.let { builder.addTarget(it) }
                    builder.set(CaptureRequest.JPEG_ORIENTATION, captureOrientationDegrees())
                    builder.set(CaptureRequest.JPEG_QUALITY, 98.toByte())
                }
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, slot.timeNs)
                builder.set(CaptureRequest.SENSOR_SENSITIVITY, slot.iso)
                applyFrameDuration(builder, slot.timeNs)
                if (lensShadingMapSupported) {
                    builder.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                }
                if (heldFocus != null) {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, heldFocus)
                } else {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                }
                requests += builder.build()
            }

            var lastShutter = started
            val coordinator = newCapture(
                chars = chars,
                exifOrientation = exifOrientationFor(captureOrientationDegrees()),
                totalSlots = slots.size,
                onSlotDone = { s, actualRes ->
                    val rTime = actualRes.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: s.timeNs
                    val rIso = actualRes.get(CaptureResult.SENSOR_SENSITIVITY) ?: s.iso
                    val rBoost = actualRes.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST)
                    s.rawTarget?.let { onFrame(it, s.timeNs, s.iso, longExposure) }
                    val now = System.currentTimeMillis()
                    Log.i(
                        TAG,
                        "burst frame ${s.index + 1}: ${if (s.ev >= 0) "+" else ""}${s.ev} EV " +
                            "asked ${s.timeNs / 1000}µs/ISO${s.iso} actual ${rTime / 1000}µs/ISO$rIso" +
                            "${rBoost?.let { " boost $it" } ?: ""}, " +
                            "${if (heldFocus != null) "focus %.2f D".format(heldFocus) else "AF"}, " +
                            "shutter +${s.shutterAtMs - lastShutter} ms, disk +${now - s.shutterAtMs} ms",
                    )
                    lastShutter = s.shutterAtMs
                },
            )
            val ok = executeCaptureRequests(
                session = session,
                requests = requests,
                coordinator = coordinator,
                timeoutMs = FRAME_TIMEOUT_MS * requests.size,
                onLastExposureEnd = onExposureEnd,
            )
            if (!ok) {
                Log.w(TAG, "captureBurst timed out or failed")
                return null
            }
            Log.i(TAG, "RAW HDR captureBurst (${requests.size} frames): ${System.currentTimeMillis() - started} ms")
            completed = true
            return brackets
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "HDR captureBurst failed", e)
            return null
        } finally {
            if (!completed) discardIncompleteBurstBrackets(shot.dir, brackets)
            withContext(NonCancellable) {
                cameraHandler.post { applyPreviewRepeating() }
                bracketing = false
            }
            capturesInFlight.update { it - 1 }
            updateCaptureActive()
        }
    }

    private suspend fun executeCaptureRequests(
        session: CameraCaptureSession,
        requests: List<CaptureRequest>,
        coordinator: ActiveCapture,
        timeoutMs: Long,
        onLastExposureEnd: (() -> Unit)? = null,
    ): Boolean {
        val lastIndex = requests.size - 1
        synchronized(captureLock) {
            activeCapture?.cancelAndClose()
            activeCapture = coordinator
        }
        val callback = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureStarted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                timestamp: Long,
                frameNumber: Long,
            ) {
                (request.tag as? CaptureSlot)?.let { slot ->
                    slot.shutterAtMs = System.currentTimeMillis()
                    coordinator.onStarted(timestamp, slot)
                    // The last frame's exposure ends its exposure time after it starts.
                    if (onLastExposureEnd != null && slot.index == lastIndex) {
                        cameraHandler.postDelayed({ onLastExposureEnd() }, ShutterTiming.exposureMs(slot.timeNs))
                    }
                }
            }

            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult,
            ) {
                val slot = request.tag as? CaptureSlot ?: return
                val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: slot.sensorTimestamp
                coordinator.onResult(ts, slot, result)
            }

            override fun onCaptureFailed(
                session: CameraCaptureSession,
                request: CaptureRequest,
                failure: CaptureFailure,
            ) {
                Log.w(TAG, "Camera2 frame capture failed: reason=${failure.reason}")
                coordinator.fail()
            }
        }
        return try {
            if (requests.size == 1) {
                session.capture(requests[0], callback, cameraHandler)
            } else {
                session.captureBurst(requests, callback, cameraHandler)
            }
            withTimeoutOrNull(timeoutMs) { coordinator.done.await() } == true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "executeCaptureRequests threw", e)
            false
        } finally {
            withContext(NonCancellable) {
                synchronized(captureLock) {
                    if (activeCapture === coordinator) activeCapture = null
                }
                coordinator.cancelAndClose()
                coordinator.awaitPendingWrites()
            }
        }
    }

    /**
     * Hands every RAW frame waiting in [reader] to the capture or recording taking them, on the
     * camera thread. The reader calls back once per frame, and a frame that arrives while all its
     * images are held (each until written) can't be taken then and gets no second call: a long
     * exposure's 16 frames at 20 a second can outrun the disk. So this also runs whenever a
     * capture closes an image.
     */
    private fun takeRawImages(reader: ImageReader) {
        while (true) {
            // Null when no frame waits; IllegalStateException while every image is held.
            val img = runCatching { reader.acquireNextImage() }.getOrNull() ?: return
            val cap = activeCapture
            val recorder = rawRecorder
            when {
                cap != null -> cap.onRawImage(img)
                recorder != null -> recorder.onImage(img)
                else -> img.close()
            }
        }
    }

    /** A capture on this camera: [CaptureCoordinator] over Camera2's images and results. */
    private fun newCapture(
        chars: CameraCharacteristics,
        exifOrientation: Int,
        totalSlots: Int,
        onSlotDone: (CaptureSlot, TotalCaptureResult) -> Unit,
    ) = ActiveCapture(
        totalSlots = totalSlots,
        io = ioPool,
        pendingWrites = pendingWrites,
        timestampOf = { it.timestamp },
        close = { image ->
            image.close()
            // A frame may be waiting for the image just freed ([takeRawImages]).
            rawReader?.let { reader -> cameraHandler.post { takeRawImages(reader) } }
        },
        writeParts = { slot, raw, jpeg, result -> writeFrameParts(chars, exifOrientation, slot, raw, jpeg, result) },
        onSlotDone = onSlotDone,
    )

    /** Encodes a frame into [slot]'s `.part` files: the RAW as a DNG, the JPEG as the camera made it (mirrored for the front camera). */
    private fun writeFrameParts(
        chars: CameraCharacteristics,
        exifOrientation: Int,
        slot: CaptureSlot,
        raw: Image?,
        jpeg: Image?,
        result: TotalCaptureResult,
    ) {
        if (raw != null && slot.rawPart != null) {
            DngCreator(chars, result).use { dng ->
                dng.setOrientation(exifOrientation)
                slot.rawPart.outputStream().buffered(256 * 1024).use { out ->
                    dng.writeImage(out, raw)
                }
            }
        }
        if (jpeg != null && slot.jpegPart != null) {
            val buf = jpeg.planes[0].buffer
            val bytes = ByteArray(buf.remaining())
            buf.get(bytes)
            slot.jpegPart.writeBytes(bytes)
            if (slot.mirror) {
                runCatching {
                    ExifInterface(slot.jpegPart).apply {
                        flipHorizontally()
                        saveAttributes()
                    }
                }
            }
        }
    }

    /** Matches CameraX's relative capture orientation calculation in degrees `(0, 90, 180, 270)`. */
    private fun captureOrientationDegrees(surfaceRotation: Int = targetRotation): Int {
        val surfaceDeg = when (surfaceRotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return if (!front) {
            (sensorOrientation - surfaceDeg + 360) % 360
        } else {
            (sensorOrientation + surfaceDeg) % 360
        }
    }

    private fun exifOrientationFor(degrees: Int): Int = when (((degrees % 360) + 360) % 360) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    fun unbind() {
        lifecycleScope.launch { unbindNow() }
    }

    private suspend fun unbindNow() {
        stopVideoRecordingNow("camera unbound", rebind = false)
        stopVideoTestNow("camera unbound", rebind = false)
        bindMutex.withLock {
            observedLifecycle?.removeObserver(ownerObserver)
            observedLifecycle = null
            releaseHardwareLocked(clearDesiredBind = true)
            _ui.value = _ui.value.copy(ready = false)
        }
    }

    /**
     * Unbinds, then stops the camera thread, the capture I/O pool and this controller's coroutines
     * for good. Call once, when the activity that owns it is destroyed. [then] runs on the main
     * thread once the camera device is closed.
     */
    fun release(then: () -> Unit = {}) {
        lifecycleScope.launch {
            try {
                unbindNow()
            } finally {
                cameraThread.quitSafely()
                // Unbinding waited for the frames being written; with the camera closed, no more come.
                ioPool.shutdown()
                then()
                lifecycleScope.cancel()
            }
        }
    }

    private suspend fun releaseHardwareLocked(clearDesiredBind: Boolean) {
        if (clearDesiredBind) desiredBind = null
        synchronized(captureLock) {
            activeCapture?.cancelAndClose()
            activeCapture = null
        }
        val session = captureSession
        val device = cameraDevice
        val raw = rawReader
        val jpeg = jpegReader
        // Cleared first, so the camera thread's callbacks stop sending requests to what is closing.
        captureSession = null
        cameraDevice = null
        rawReader = null
        jpegReader = null
        previewSurface = null
        withContext(NonCancellable + cameraDispatcher) {
            cameraHandler.removeCallbacks(focusResetRunnable)
            // A flash capture waiting on precapture goes on, and finds no session.
            aePrecaptureWaiter?.done?.complete(Unit)
            aePrecaptureWaiter = null
            closeNow(session, device)
        }
        // A frame already being written holds its reader's Image, which closing the reader would
        // close under it: a photo taken just before leaving the app would be lost.
        withContext(NonCancellable) {
            if (withTimeoutOrNull(FRAME_WRITE_DRAIN_MS) { ArrayList(pendingWrites).forEach { it.await() } } == null) {
                Log.w(TAG, "frames still writing after $FRAME_WRITE_DRAIN_MS ms; closing the camera's readers anyway")
            }
        }
        closeOnCameraThread(null, null, raw, jpeg)
        renderer.releaseCameraSurface()
    }

    /**
     * Closes [session], [device] and [readers] on the camera thread, and returns once they're
     * closed: CameraDevice.close() blocks until the camera has shut down (keep it off the main
     * thread), and the readers' listeners run on that thread.
     */
    private suspend fun closeOnCameraThread(session: CameraCaptureSession?, device: CameraDevice?, vararg readers: ImageReader?) =
        withContext(NonCancellable + cameraDispatcher) { closeNow(session, device, *readers) }

    /** [closeOnCameraThread]'s work, in order; on the camera thread only. */
    private fun closeNow(session: CameraCaptureSession?, device: CameraDevice?, vararg readers: ImageReader?) {
        session?.let { runCatching { it.close() }.onFailure { e -> Log.w(TAG, "capture session close failed", e) } }
        device?.let { runCatching { it.close() }.onFailure { e -> Log.w(TAG, "camera close failed", e) } }
        readers.forEach { r -> r?.let { runCatching { it.close() }.onFailure { e -> Log.w(TAG, "image reader close failed", e) } } }
    }

    private fun selectCameraId(front: Boolean): String? {
        val wantedFacing = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val allIds = runCatching { manager.cameraIdList }.getOrNull() ?: return null
        val ids = allIds.filter { id ->
            runCatching {
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == wantedFacing
            }.getOrDefault(false)
        }
        if (ids.isEmpty()) return null
        if (front) return ids.first()
        val withMinZoom = ids.mapNotNull { id ->
            runCatching { id to readZoomRange(manager.getCameraCharacteristics(id)).first }.getOrNull()
        }
        if (withMinZoom.isEmpty()) return ids.first()
        Log.i(TAG, "back cameras: " + withMinZoom.joinToString { "${it.first} (from ${it.second}×)" })
        return withMinZoom.minByOrNull { it.second }?.first
    }

    private fun readZoomRange(chars: CameraCharacteristics): Pair<Float, Float> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { range ->
                return range.lower to range.upper
            }
        }
        val maxDigital = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)?.takeIf { it >= 1f } ?: 1f
        return 1f to maxDigital
    }

    private fun pickPreviewSize(sizes: List<Size>): Size {
        val ratio43 = sizes.filter { it.height > 0 && abs(it.width.toFloat() / it.height - 4f / 3f) < 0.05f }
        val pool = ratio43.ifEmpty { sizes }
        return pool.filter { it.width >= 1440 && it.height >= 1080 }.minByOrNull { it.width * it.height }
            ?: pool.maxByOrNull { it.width * it.height }
            ?: Size(1440, 1080)
    }

    private fun pickJpegSize(sizes: List<Size>): Size {
        val ratio43 = sizes.filter { it.height > 0 && abs(it.width.toFloat() / it.height - 4f / 3f) < 0.05f }
        val pool = ratio43.ifEmpty { sizes }
        return pool.filter { it.width <= 4096 && it.height <= 3072 }.maxByOrNull { it.width * it.height }
            ?: pool.minByOrNull { it.width * it.height }
            ?: Size(4096, 3072)
    }

    fun setWhiteBalance(kelvin: Int?) {
        wbKelvin = kelvin
        if (kelvin == null) {
            lastCcm = null
        } else {
            val cal = calibration
            val rgb = rgbFromCamera
            if (cal != null && rgb != null) {
                val ccm = cal.ccm(kelvin)
                lastCcm = ccm
                renderer.cameraColor = CameraColor.correction(rgb, ccm)
            }
        }
        cameraHandler.post { applyPreviewRepeating() }
    }

    private fun applyWhiteBalance(builder: CaptureRequest.Builder) {
        val kelvin = wbKelvin
        if (kelvin == null) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_FAST)
            return
        }
        val cal = calibration ?: return
        val gains = cal.gains(kelvin)
        val ccm = cal.ccm(kelvin)
        builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
        builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
        builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, RggbChannelVector(gains[0], 1f, 1f, gains[2]))
        builder.set(
            CaptureRequest.COLOR_CORRECTION_TRANSFORM,
            ColorSpaceTransform(IntArray(18) { i -> if (i % 2 == 0) (ccm[i / 2] * 10000f).roundToInt() else 10000 }),
        )
    }

    internal typealias Calibration = IlluminantCalibration

    private fun readCalibration(chars: CameraCharacteristics): Calibration? {
        fun matrix(t: ColorSpaceTransform?) = t?.let { m -> FloatArray(9) { i -> m.getElement(i % 3, i / 3).toFloat() } }
        val k1 = IlluminantCalibration.kelvinForIlluminantCode(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)) ?: return null
        val k2 = IlluminantCalibration.kelvinForIlluminantCode(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt()) ?: return null
        val m1 = matrix(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)) ?: return null
        val m2 = matrix(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)) ?: return null
        return IlluminantCalibration.ordered(k1, m1, k2, m2)
    }

    companion object {
        private const val TAG = "CameraController"
        /** How long a video test waits for the camera screen to have the camera open. */
        private const val VIDEO_READY_WAIT_MS = 10_000L
        private const val MAX_HANDHELD_NS = 66_666_667L
        /** A 30 fps preview frame: manual exposures longer than this set their own frame duration. */
        private const val PREVIEW_FRAME_NS = 33_333_333L
        internal const val MIN_EXPOSURE_NS = 60_000L
        private const val MIN_ISO = 72
        private const val MAX_HDR_ISO = 6400
        /** How far the camera's grey moves before the viewfinder's Lab cast is worked out again. */
        private const val NEUTRAL_EPSILON = 0.004f
        private const val DIM_EXPOSURE_NS = 33_333_333L
        private const val DIM_ISO = 1600
        private const val FRAME_TIMEOUT_MS = 6000L
        private const val CAPTURE_TIMEOUT_MS = 10_000L
        private const val MIN_DNG_BYTES = 64L
        private const val MIN_JPEG_BYTES = 4L
        private const val JPEG_EOI_SCAN_BYTES = 16
        private const val SENSOR_PORTRAIT_ASPECT = 3f / 4f
        private const val TELEMETRY_INTERVAL_MS = 250L
        /**
         * How long a flash shot waits for AE precapture. The POCO X7 Pro's flash metering in a dim
         * room reports PRECAPTURE for about 33 frames (1.1–1.6 s) before CONVERGED, and its HAL
         * allows up to 60 preflash frames; 1.2 s cut it short on every flash shot (2026-11-18).
         */
        private const val PRECAPTURE_TIMEOUT_MS = 3_000L
        /**
         * How long leaving the app waits for a shot already under way (a flash shot's precapture,
         * a RAW HDR burst) before it closes the camera anyway, and how long starting a recording
         * waits for one before giving up.
         */
        private const val LEAVE_CAPTURE_WAIT_MS = PRECAPTURE_TIMEOUT_MS + 5_000L
        /** How long releasing the camera waits for frames still being written (a 4-frame burst takes well under 1 s). */
        private const val FRAME_WRITE_DRAIN_MS = 3_000L

        /**
         * RAW HDR's ISO range, (min, max), from the sensor's SENSOR_INFO_SENSITIVITY_RANGE ([lower],
         * [upper]; null when it doesn't say): the sensor's own, with the top capped at [MAX_HDR_ISO]
         * and never below the bottom.
         */
        internal fun hdrIsoBounds(lower: Int?, upper: Int?): Pair<Int, Int> {
            val min = lower ?: MIN_ISO
            return min to (upper ?: MAX_HDR_ISO).coerceAtMost(MAX_HDR_ISO).coerceAtLeast(min)
        }

        /**
         * Stops of gain a frame at [iso] got past the camera's advertised top ISO [isoCeiling]
         * (SENSOR_INFO_SENSITIVITY_RANGE's upper end; 0 when unknown): gain the ISP applies to the
         * preview but the RAW lacks. 0 within the range.
         */
        internal fun gainBeyondRangeEv(iso: Int, isoCeiling: Int): Float =
            if (isoCeiling > 0 && iso > isoCeiling) log2(iso.toFloat() / isoCeiling) else 0f

        /**
         * Stops of gain applied after the RAW: past the advertised ISO range ([gainBeyondRangeEv]),
         * or the reported post-RAW sensitivity boost ([boost], 100 = none), whichever is larger.
         */
        internal fun postRawGainEv(iso: Int, isoCeiling: Int, boost: Int): Float {
            val boostEv = if (boost > 100) log2(boost / 100f) else 0f
            return maxOf(gainBeyondRangeEv(iso, isoCeiling), boostEv)
        }

        /** Tags the AE precapture trigger request, to find its result among the preview's. */
        private val PRECAPTURE_TRIGGER = Any()

        /** Active-array-relative SCALER_CROP_REGION `(0, 0)..(arrayWidth, arrayHeight)` for [zoom]. */
        internal fun zoomCropRegion(arrayWidth: Int, arrayHeight: Int, zoom: Float): IntArray {
            val w = arrayWidth.coerceAtLeast(1)
            val h = arrayHeight.coerceAtLeast(1)
            if (zoom <= 1.001f) return intArrayOf(0, 0, w, h)
            val cw = (w / zoom).roundToInt().coerceIn(1, w)
            val ch = (h / zoom).roundToInt().coerceIn(1, h)
            val left = ((w - cw) / 2).coerceIn(0, w - cw)
            val top = ((h - ch) / 2).coerceIn(0, h - ch)
            return intArrayOf(left, top, left + cw, top + ch)
        }

        /**
         * The tap-to-focus metering rectangle, as (left, top, width, height), for a point at sensor
         * fractions ([su], [sv]) of what the viewfinder shows; [arrayLeft]..: the active array.
         * With [zoomRatio] (CONTROL_ZOOM_RATIO, API 30+) Camera2 takes 3A regions in post-zoom
         * coordinates: the whole active array already stands for the zoomed view, so [zoom] is not
         * applied again. With crop-region zoom (API 29) the view is the centred 1/[zoom] of the array.
         */
        internal fun focusRegion(
            su: Float,
            sv: Float,
            arrayLeft: Int,
            arrayTop: Int,
            arrayWidth: Int,
            arrayHeight: Int,
            zoom: Float,
            zoomRatio: Boolean,
        ): IntArray {
            val cropZoom = if (zoomRatio) 1f else zoom.coerceAtLeast(1f)
            val right = arrayLeft + arrayWidth
            val bottom = arrayTop + arrayHeight
            val halfW = (arrayWidth / (2f * cropZoom)).roundToInt()
            val halfH = (arrayHeight / (2f * cropZoom)).roundToInt()
            val cropLeft = (arrayLeft + arrayWidth / 2 - halfW).coerceIn(arrayLeft, right - 2)
            val cropTop = (arrayTop + arrayHeight / 2 - halfH).coerceIn(arrayTop, bottom - 2)
            val cropW = (halfW * 2).coerceAtMost(right - cropLeft)
            val cropH = (halfH * 2).coerceAtMost(bottom - cropTop)
            val cx = (cropLeft + su * cropW).roundToInt()
            val cy = (cropTop + sv * cropH).roundToInt()
            val rw = (cropW * 0.12f).roundToInt().coerceAtLeast(32)
            val rh = (cropH * 0.12f).roundToInt().coerceAtLeast(32)
            val left = (cx - rw / 2).coerceIn(arrayLeft, (right - rw).coerceAtLeast(arrayLeft))
            val top = (cy - rh / 2).coerceIn(arrayTop, (bottom - rh).coerceAtLeast(arrayTop))
            return intArrayOf(left, top, rw.coerceAtMost(arrayWidth), rh.coerceAtMost(arrayHeight))
        }

        internal fun discardErroredParts(
            rawPart: File?,
            jpegPart: File?,
            errors: Int,
            savedCount: Int,
            savedPaths: Set<String>,
        ) {
            if (errors <= 0) return
            if (savedCount == 0) {
                rawPart?.delete()
                jpegPart?.delete()
                return
            }
            if (savedPaths.isNotEmpty()) {
                if (rawPart != null && rawPart.absolutePath !in savedPaths) rawPart.delete()
                if (jpegPart != null && jpegPart.absolutePath !in savedPaths) jpegPart.delete()
            }
        }

        internal fun discardIncompleteBurstBrackets(shotDir: File, bracketNames: Collection<String>) {
            for (name in bracketNames) {
                if (name == "raw.dng" || name == "camera.jpg") continue
                File(shotDir, name).delete()
                File(shotDir, "$name.part").delete()
            }
        }

        internal fun isCompleteCaptureFile(file: File, isRaw: Boolean): Boolean {
            if (!file.isFile) return false
            val len = file.length()
            if (isRaw) {
                if (len < MIN_DNG_BYTES) return false
                val validTiff = runCatching {
                    RandomAccessFile(file, "r").use { raf ->
                        val header = ByteArray(8)
                        raf.readFully(header)
                        val le = header[0] == 'I'.code.toByte() && header[1] == 'I'.code.toByte() &&
                            header[2] == 42.toByte() && header[3] == 0.toByte()
                        val be = header[0] == 'M'.code.toByte() && header[1] == 'M'.code.toByte() &&
                            header[2] == 0.toByte() && header[3] == 42.toByte()
                        if (!le && !be) return@use false
                        val ifd0 = if (le) {
                            (header[4].toLong() and 0xFFL) or
                                ((header[5].toLong() and 0xFFL) shl 8) or
                                ((header[6].toLong() and 0xFFL) shl 16) or
                                ((header[7].toLong() and 0xFFL) shl 24)
                        } else {
                            ((header[4].toLong() and 0xFFL) shl 24) or
                                ((header[5].toLong() and 0xFFL) shl 16) or
                                ((header[6].toLong() and 0xFFL) shl 8) or
                                (header[7].toLong() and 0xFFL)
                        }
                        if (ifd0 < 8L || ifd0 + 2L > len) return@use false
                        raf.seek(ifd0)
                        val b0 = raf.read()
                        val b1 = raf.read()
                        if (b0 < 0 || b1 < 0) return@use false
                        val count = if (le) (b0 or (b1 shl 8)) else ((b0 shl 8) or b1)
                        ifd0 + 2L + count * 12L <= len
                    }
                }.getOrDefault(false)
                if (!validTiff) return false
                return runCatching {
                    app.silvr.capture.readDngBaselineExposure(file)
                    true
                }.getOrDefault(false)
            }
            if (len < MIN_JPEG_BYTES) return false
            return runCatching {
                RandomAccessFile(file, "r").use { raf ->
                    if (raf.read() != 0xFF || raf.read() != 0xD8) return@use false
                    val tailLen = minOf(len, JPEG_EOI_SCAN_BYTES.toLong()).toInt()
                    raf.seek(len - tailLen)
                    val tail = ByteArray(tailLen)
                    raf.readFully(tail)
                    for (i in tail.size - 2 downTo 0) {
                        if ((tail[i].toInt() and 0xFF) == 0xFF && (tail[i + 1].toInt() and 0xFF) == 0xD9) {
                            return@use true
                        }
                    }
                    false
                }
            }.getOrDefault(false)
        }

        internal fun finalizeCapturedOutputs(
            rawPart: File?,
            rawTarget: File,
            jpegPart: File?,
            jpegTarget: File?,
            mirror: Boolean,
        ): Boolean {
            var promoted = false
            if (rawPart != null) {
                if (isCompleteCaptureFile(rawPart, isRaw = true)) {
                    if (rawPart.renameTo(rawTarget) || (rawTarget.delete() && rawPart.renameTo(rawTarget))) {
                        if (mirror) mirrorTiffOrientation(rawTarget)
                        promoted = true
                    } else {
                        rawPart.delete()
                    }
                } else {
                    rawPart.delete()
                }
            }
            if (jpegPart != null && jpegTarget != null) {
                if (isCompleteCaptureFile(jpegPart, isRaw = false)) {
                    if (jpegPart.renameTo(jpegTarget) || (jpegTarget.delete() && jpegPart.renameTo(jpegTarget))) {
                        promoted = true
                    } else {
                        jpegPart.delete()
                    }
                } else {
                    jpegPart.delete()
                }
            } else {
                jpegPart?.delete()
            }
            return promoted
        }

        @JvmOverloads
        internal fun mapViewfinderToSensor(
            x: Float,
            y: Float,
            aspectPortrait: Float = SENSOR_PORTRAIT_ASPECT,
            front: Boolean = false,
            sensorAspect: Float = SENSOR_PORTRAIT_ASPECT,
            sensorOrientation: Int = if (front) 270 else 90,
        ): Pair<Float, Float> {
            val safeAspect = aspectPortrait.coerceAtLeast(0.1f)
            val safeSensor = sensorAspect.coerceAtLeast(0.1f)
            val sx = if (safeAspect < safeSensor) safeAspect / safeSensor else 1f
            val sy = if (safeAspect < safeSensor) 1f else safeSensor / safeAspect
            val ux = (0.5f + (x.coerceIn(0f, 1f) - 0.5f) * sx).coerceIn(0f, 1f)
            val uy = (0.5f + (y.coerceIn(0f, 1f) - 0.5f) * sy).coerceIn(0f, 1f)
            val mx = if (front) 1f - ux else ux
            return when (((sensorOrientation % 360) + 360) % 360) {
                0 -> mx to uy
                180 -> (1f - mx) to (1f - uy)
                270 -> (1f - uy) to mx
                else -> uy to (1f - mx)
            }
        }

        /**
         * One bracket's (exposure ns, ISO): [ev] stops from the metered [t0] at [iso0], shutter
         * first up to a handheld limit, then ISO, kept within the bound camera's [minIso]..[maxHdrIso]
         * and [minExposureNs]..[maxExposureNs] (no defaults for ISO: a call without the camera's own
         * bounds asked some sensors for ISOs they lack).
         */
        @JvmOverloads
        internal fun bracketExposure(
            t0: Long,
            iso0: Int,
            ev: Int,
            minIso: Int,
            maxHdrIso: Int,
            minExposureNs: Long = MIN_EXPOSURE_NS,
            maxExposureNs: Long = 0L,
        ): Pair<Long, Int> {
            val effectiveMin = minExposureNs.coerceAtLeast(1L)
            val target = t0 * Math.pow(2.0, ev.toDouble())
            val handheldCap = maxOf(t0, MAX_HANDHELD_NS)
            val maxTime = if (maxExposureNs > 0L) minOf(handheldCap, maxExposureNs).coerceAtLeast(effectiveMin)
            else handheldCap.coerceAtLeast(effectiveMin)
            val time = target.roundToLong().coerceIn(effectiveMin, maxTime)
            val iso = (iso0 * target / time).roundToInt().coerceIn(minIso, maxHdrIso)
            return time to iso
        }

        @JvmOverloads
        internal fun hdrBurstPlan(
            t0: Long,
            iso0: Int,
            forceNightStack: Boolean = false,
        ): List<Pair<Int, String>> {
            val stack = forceNightStack || (t0 >= DIM_EXPOSURE_NS && iso0 >= DIM_ISO)
            // Both are bursts at one exposure plus a short frame for the highlights, as HDR+ and
            // Indigo do: negative film has stops of room over grey, so no frame goes brighter
            // than metered (a +2 EV frame only invites ghosts). Good light needs fewer frames.
            return if (stack) listOf(0 to "", 0 to "stack-2", 0 to "stack-3", -2 to "stack-highlight-m2")
            else listOf(0 to "", 0 to "stack-2", -2 to "stack-highlight-m2")
        }
    }
}

/** The Lab white balance cast the viewfinder previews ([CameraController.viewfinderCast]). */
enum class ViewfinderCast { Off, Negative, FilmBalance }
