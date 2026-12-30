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
import android.hardware.camera2.MultiResolutionImageReader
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
import androidx.annotation.RequiresApi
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
import kotlinx.coroutines.delay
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

private class CapturedImage(
    val image: Image,
    val sourceReader: ImageReader? = null,
    val physicalCameraId: String? = null,
)

private typealias ActiveCapture = CaptureCoordinator<CapturedImage, TotalCaptureResult>

data class CameraUi(
    val ready: Boolean = false,
    val front: Boolean = false,
    val hasFrontAndBack: Boolean = true,
    val hasFlash: Boolean = false,
    val minZoom: Float = 1f,
    val maxZoom: Float = 1f,
    val zoom: Float = 1f,
    /** Nominal optical zoom of the active physical lens relative to the 1× main lens (e.g. 0.5, 1, 3, 5). */
    val opticalZoom: Float = 1f,
    /** Sensor-local digital crop factor applied on top of the active physical lens (`zoom / opticalZoom`, `>= 1f`). */
    val digitalZoom: Float = 1f,
    /** Discrete zoom stops for the viewfinder pill, incorporating discovered physical lenses and telephoto stops. */
    val zoomStops: List<Float> = emptyList(),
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
        val targetZoom: Float = 1f,
        val targetLens: CameraLens? = null,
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
    /** Active sensor's characteristics (the bound physical sub-camera when pinned, else the opened camera). */
    @Volatile private var cameraChars: CameraCharacteristics? = null
    /** Opened CameraDevice's own characteristics (logical camera when logical, else same as [cameraChars]). */
    @Volatile private var deviceChars: CameraCharacteristics? = null
    /** Cached physical sub-camera characteristics for the opened logical device (used by DngCreator and live switching). */
    @Volatile private var physicalCharsMap: Map<String, CameraCharacteristics> = emptyMap()
    @Volatile private var previewSurface: Surface? = null
    @Volatile private var rawReader: ImageReader? = null
    /** API 31+ multi-resolution RAW reader handle (typed as AutoCloseable so API 29–30 verifies cleanly). */
    @Volatile private var multiResRawHandle: MultiResRawHandle? = null
    @Volatile private var jpegReader: ImageReader? = null

    /** Discovered rear camera array topology (logical + physical sub-cameras + standalone lenses). */
    @Volatile private var backTopology: BackCameraTopology? = null
    /** Currently bound rear lens descriptor, or null on front camera / single legacy fallback. */
    @Volatile private var boundLens: CameraLens? = null
    /** True when the opened CameraDevice is a logical multi-camera. */
    @Volatile private var boundDeviceIsLogical = false
    /** Physical sub-camera ID pinned via `OutputConfiguration.setPhysicalCameraId` (Tier 3), else null. */
    @Volatile private var boundPhysicalId: String? = null
    /** True when preview itself is pinned to [boundPhysicalId] (Tier 3a), false when preview is logical (Tier 3b). */
    @Volatile private var boundPhysicalPreview = false
    /** Live active physical camera ID reported by `LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID` or [boundPhysicalId]. */
    @Volatile private var activePhysicalId: String? = null
    /** Nominal optical magnification of the active physical lens (`0.5`, `1`, `3`, `5`, ...). */
    @Volatile private var activeOpticalZoom = 1f
    /** Physical request keys supported by the opened logical device for `setPhysicalCameraKey`. */
    @Volatile private var physicalRequestKeys: Set<CaptureRequest.Key<*>> = emptySet()
    /** Zoom ratio range of the pinned physical sub-camera, if advertised. */
    @Volatile private var physicalZoomRange: Pair<Float, Float>? = null
    /** Logical camera IDs whose HAL rejected `MultiResolutionImageReader(RAW_SENSOR)` at session creation. */
    private val multiResRawFailedDevices = HashSet<String>()
    /** Lens keys whose HAL rejected physical `RAW_SENSOR` sessions so future switches degrade cleanly. */
    private val physicalRawFailedKeys = HashSet<String>()
    /** Debounced lens-rebind job for continuous pinch crossings in per-lens mode. */
    private var lensSwitchJob: kotlinx.coroutines.Job? = null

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

    @Volatile private var front = false
    @Volatile private var rawActive = false
    @Volatile private var rawOnly = false
    @Volatile private var hasFlashUnit = false
    @Volatile private var sensorOrientation = 90
    /** Active sensor's active array (used for physical crop calculations). */
    @Volatile private var activeArray: Rect? = null
    /** Opened CameraDevice's active array (used for 3A metering regions and logical crop fallback). */
    @Volatile private var deviceActiveArray: Rect? = null
    @Volatile private var lensShadingMapSupported = false
    private var faceDetectSimple = false
    private var maxAfRegions = 0
    private var maxAeRegions = 0
    private var evRange = android.util.Range(0, 0)
    private var evIndex = 0
    /** Overall rear/front display zoom bounds exposed to the UI. */
    @Volatile private var minZoom = 1f
    @Volatile private var maxZoom = 1f
    /** Opened CameraDevice's native zoom bounds (logical zoom space for logical devices, sensor space for standalone). */
    @Volatile private var deviceMinZoom = 1f
    @Volatile private var deviceMaxZoom = 1f
    /** Current display zoom shown in the UI (e.g. `0.5`, `1`, `2`, `5`, `10`). */
    @Volatile private var currentZoom = 1f
    private var afRegions: Array<MeteringRectangle>? = null
    private var aeRegions: Array<MeteringRectangle>? = null
    private var tapFocusModeActive = false
    private val focusResetRunnable = Runnable { resetTapFocus() }

    @Volatile private var targetRotation: Int = Surface.ROTATION_0
    @Volatile private var wbKelvin: Int? = null
    @Volatile private var calibration: Calibration? = null
    @Volatile private var minIso = MIN_ISO
    @Volatile private var maxHdrIso = MAX_HDR_ISO
    /** The bound camera's advertised top ISO (SENSOR_INFO_SENSITIVITY_RANGE); 0 when it doesn't say. */
    @Volatile private var advertisedMaxIso = 0
    /** SENSOR_INFO_EXPOSURE_TIME_RANGE in ns, (0, 0) when the camera doesn't say. */
    @Volatile private var minExposureNs = 0L
    @Volatile private var maxExposureNs = 0L
    /** SENSOR_INFO_MAX_FRAME_DURATION in ns; 0 when the camera doesn't say. */
    @Volatile private var maxFrameDurationNs = 0L
    /** The bound RAW stream's minimum frame duration in ns ([CameraUi.shortestRawFrameNs]). */
    @Volatile private var shortestRawFrameNs = 0L
    private var precaptureSkipAfter = PrecaptureSequence.SKIPPED_PRECAPTURE_RESULTS
    /** Frames handed to [ioPool] and still being written: each holds its reader's Image until done. */
    private val pendingWrites: MutableSet<CompletableDeferred<Unit>> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    @Volatile private var ois = false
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
    private val colorMemo = app.silvr.film.ViewfinderColorMemo(NEUTRAL_EPSILON)

    /**
     * Which Lab white balance cast the viewfinder previews, so it shows the warmth the develop
     * keeps: a colour negative's lab print, a slide's or black-and-white film's whole cast, or
     * none. A locked white balance develops without a cast, so it shows none either.
     */
    @Volatile var viewfinderCast: ViewfinderCast = ViewfinderCast.Negative
        set(value) {
            if (field == value) return
            field = value
            cameraHandler.post { colorMemo.reset() }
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
        if (!rawActive || rawCaptureSurface() == null) return null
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
        bind(
            owner = cfg.owner,
            front = cfg.front,
            raw = cfg.raw,
            preferRawOnly = cfg.preferRawOnly,
            keepEv = _ui.value.ev,
            videoMode = cfg.videoMode,
            targetZoom = cfg.targetZoom,
            requestedLens = cfg.targetLens,
        )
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
        if (bindNow) {
            bind(
                owner = restore.owner,
                front = restore.front,
                raw = restore.raw,
                preferRawOnly = restore.preferRawOnly,
                keepEv = _ui.value.ev,
                videoMode = restore.videoMode,
                targetZoom = restore.targetZoom,
                requestedLens = restore.targetLens,
            )
        }
    }

    /**
     * Binds the Camera2 device directly. With [raw] + [preferRawOnly], configures `PREVIEW` +
     * `RAW_SENSOR` (or `MultiResolutionImageReader` on API 31+ logical multi-cameras, or
     * `OutputConfiguration.setPhysicalCameraId` / standalone lens IDs for ultra-wide & telephoto)
     * so single shots and [captureHdr] bursts capture true physical RAW from every lens.
     * With [videoMode], enforces back camera, `1×` zoom lock, single-resolution RAW-only stream,
     * and 12-frame `ImageReader` slack so [startVideoRecording] begins without rebinding.
     */
    suspend fun bind(
        owner: LifecycleOwner,
        front: Boolean,
        raw: Boolean,
        preferRawOnly: Boolean = true,
        keepEv: Float = 0f,
        videoMode: Boolean = false,
        targetZoom: Float = 1f,
        requestedLens: CameraLens? = null,
    ) {
        lensSwitchJob?.cancel()
        lensSwitchJob = null
        bindMutex.withLock {
            val effectiveFront = if (videoMode) false else front
            val effectiveRaw = if (videoMode) true else raw
            val effectivePreferRawOnly = if (videoMode) true else preferRawOnly
            val video = videoTest
            val lockSingleMain = effectiveFront || videoMode || video != null || rawTest != null

            val topo = if (!effectiveFront) {
                backTopology ?: probeBackCameraTopology()?.also { backTopology = it }
            } else {
                null
            }
            val initialDisplayZoom = when {
                lockSingleMain -> 1f
                topo != null -> targetZoom.coerceIn(topo.minZoom, topo.maxZoom)
                else -> targetZoom.coerceAtLeast(0.1f)
            }
            val chosenLens: CameraLens? = when {
                effectiveFront -> null
                lockSingleMain -> topo?.lenses?.firstOrNull { it.isMain } ?: topo?.lenses?.firstOrNull()
                requestedLens != null -> requestedLens
                topo != null -> CameraLenses.selectLensForZoom(topo.lenses, initialDisplayZoom)
                else -> null
            }
            val cfg = BindConfig(
                owner = owner,
                front = effectiveFront,
                raw = effectiveRaw,
                preferRawOnly = effectivePreferRawOnly,
                videoMode = videoMode,
                targetZoom = initialDisplayZoom,
                targetLens = chosenLens,
            )
            desiredBind = cfg
            attachLifecycleObserver(owner)
            releaseHardwareLocked(clearDesiredBind = false)

            if (!owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                _ui.value = _ui.value.copy(ready = false)
                return
            }

            // Decide binding tier for back stills:
            //   Tier 1: Logical camera + API 31+ MultiResolutionImageReader(RAW_SENSOR) (seamless zoom)
            //   Logical JPEG: Logical camera in JPEG mode when zoom lies inside its optical+digital range
            //   Tier 2: Standalone directly-openable rear lens ID (openCameraId, physicalId == null)
            //   Tier 3: Logical camera + OutputConfiguration.setPhysicalCameraId(physicalId)
            val tryMultiResRaw = !lockSingleMain &&
                effectiveRaw &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                topo != null &&
                topo.supportsMultiResRaw &&
                topo.logicalCameraId != null &&
                topo.logicalCameraId !in multiResRawFailedDevices &&
                (chosenLens == null || chosenLens.coveredByMultiResRaw)

            val useLogicalJpeg = !lockSingleMain &&
                !effectiveRaw &&
                topo != null &&
                topo.logicalCameraId != null &&
                initialDisplayZoom in (topo.logicalMinZoom - 0.02f)..(topo.logicalMaxZoom + 0.02f)

            var camId: String? = when {
                effectiveFront -> selectCameraId(front = true)
                lockSingleMain -> topo?.primaryCameraId ?: selectCameraId(front = false)
                tryMultiResRaw -> topo.logicalCameraId
                useLogicalJpeg -> topo.logicalCameraId
                chosenLens != null -> chosenLens.openCameraId
                else -> topo?.primaryCameraId ?: selectCameraId(front = false)
            }
            if (camId == null) {
                Log.w(TAG, "No ${if (effectiveFront) "front" else "back"} camera found")
                _ui.value = _ui.value.copy(ready = false)
                return
            }

            var effectivePhysicalId: String? = when {
                effectiveFront || lockSingleMain || tryMultiResRaw || useLogicalJpeg -> null
                else -> chosenLens?.physicalId
            }

            var devChars = runCatching { manager.getCameraCharacteristics(camId) }
                .onFailure { Log.w(TAG, "Failed to read characteristics for camera $camId", it) }
                .getOrNull()
            if (devChars == null) {
                _ui.value = _ui.value.copy(ready = false)
                return
            }
            var physMap = loadPhysicalCharsMap(devChars)
            val deviceStreamMap = devChars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (deviceStreamMap == null) {
                Log.w(TAG, "Camera $camId has no stream configuration map")
                _ui.value = _ui.value.copy(ready = false)
                return
            }

            // Read adb debug properties off the main thread so bind() never blocks UI rendering.
            val (previewHdrProp, hlgGainProp, previewToneProp) = withContext(Dispatchers.IO) {
                Triple(
                    if (video == null) debugProperty("debug.silvr.preview_hdr") else null,
                    debugProperty("debug.silvr.hlg_gain"),
                    previewToneProperty,
                )
            }
            val hlgAsked = if (video != null) video.hdr else PreviewHdr.parse(previewHdrProp)

            var opened: CameraDevice? = null
            var surfPrepared = false
            var surf: Surface? = null
            var rReader: ImageReader? = null
            var mrHandle: MultiResRawHandle? = null
            var jReader: ImageReader? = null
            var fjReader: ImageReader? = null
            var finalSession: CameraCaptureSession? = null
            var finalRawReader: ImageReader? = null
            var finalMultiRes: MultiResRawHandle? = null
            var finalJpegReader: ImageReader? = null
            var finalPhysicalId: String? = null
            var finalPhysicalPreview = false
            var actualRaw = false
            var actualRawOnly = false
            var finalPreviewStream = PreviewStream()
            var finalPreviewSize = Size(1440, 1080)
            var finalRawSize: Size? = null
            var finalVideoSize: Size? = null
            var finalHlg: app.silvr.gl.HlgSource? = null
            var committed = false

            try {
                opened = openCameraDevice(camId)
                if (opened == null) {
                    _ui.value = _ui.value.copy(ready = false)
                    return
                }

                // --- Tier 1: Seamless API 31+ MultiResolutionImageReader(RAW_SENSOR) ---
                if (tryMultiResRaw) {
                    val devCaps = devChars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
                    val devOrient = devChars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                    val pSizes = deviceStreamMap.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
                    val pSize = pickPreviewSize(pSizes)
                    val tenBit = Build.VERSION.SDK_INT >= 33 &&
                        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT in devCaps
                    val hlg = hlgAsked?.takeIf { tenBit }
                    val streams = VideoTest.previewStreams(video = false, hlg = hlg != null)

                    val candidateSurf = renderer.prepareCameraSurface(pSize.width, pSize.height, false, devOrient)
                    surfPrepared = true
                    surf = candidateSurf

                    val rawSlack = 5
                    val candidateMr = Api31MultiRes.createRawReader(
                        chars = devChars,
                        maxImages = rawSlack,
                        executor = cameraExecutor,
                    ) { reader, physId -> takeRawImages(reader, physId) }

                    val wantJpeg = !effectivePreferRawOnly
                    val candidateJpeg = if (wantJpeg) {
                        val jsz = pickJpegSize(deviceStreamMap.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty())
                        newJpegReader(jsz)
                    } else {
                        null
                    }
                    mrHandle = candidateMr
                    jReader = candidateJpeg

                    var configured: CameraCaptureSession? = null
                    if (candidateMr != null) {
                        for ((i, candStream) in streams.withIndex()) {
                            configured = configureSession(
                                device = opened,
                                preview = candidateSurf,
                                raw = null,
                                jpeg = candidateJpeg,
                                stream = candStream,
                                multiResRaw = candidateMr,
                            )
                            if (configured != null) {
                                finalPreviewStream = candStream
                                break
                            }
                            streams.getOrNull(i + 1)?.let { next ->
                                Log.w(TAG, "multi-res RAW session refused with preview ${candStream.describe()}; trying ${next.describe()}")
                            }
                        }
                    }

                    if (configured != null && candidateMr != null) {
                        finalSession = configured
                        finalMultiRes = candidateMr
                        finalJpegReader = candidateJpeg
                        actualRaw = true
                        actualRawOnly = effectivePreferRawOnly
                        finalPreviewSize = pSize
                        finalRawSize = chosenLens?.physicalId?.let { candidateMr.streamSizes[it] }
                            ?: candidateMr.streamSizes.values.maxByOrNull { it.width.toLong() * it.height.toLong() }
                        finalHlg = hlg
                    } else {
                        Log.w(TAG, "MultiResolutionImageReader RAW refused on camera $camId; falling back to per-lens binding")
                        multiResRawFailedDevices += camId
                        val oldMr = mrHandle
                        val oldJ = jReader
                        mrHandle = null
                        jReader = null
                        closeOnCameraThread(null, null, oldJ)
                        oldMr?.let { runCatching { it.close() } }

                        // If the requested lens is a different standalone camera ID, switch devices cleanly.
                        if (chosenLens != null && chosenLens.openCameraId != camId) {
                            closeOnCameraThread(null, opened)
                            opened = null
                            camId = chosenLens.openCameraId
                            effectivePhysicalId = chosenLens.physicalId
                            devChars = runCatching { manager.getCameraCharacteristics(camId) }.getOrNull() ?: return
                            physMap = loadPhysicalCharsMap(devChars)
                            opened = openCameraDevice(camId) ?: return
                        } else {
                            effectivePhysicalId = chosenLens?.physicalId
                        }
                    }
                }

                // --- Tier 2 (Standalone / Logical Main) & Tier 3 (setPhysicalCameraId) ---
                if (finalSession == null) {
                    val activeDev = opened
                    val activeDevStreamMap = devChars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
                    val devCaps = devChars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
                    val devOrient = devChars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                    val devPreviewSizes = activeDevStreamMap.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
                    val devVideoSize = video?.let { v ->
                        VideoTest.streamSize(devPreviewSizes.map { it.width to it.height }, v.mode)?.let { Size(it.first, it.second) }
                            ?: null.also { Log.w(TAG, "video test: camera $camId has no ${v.mode.streamWidth}x${v.mode.height} stream") }
                    }
                    val devPreviewSize = devVideoSize ?: pickPreviewSize(devPreviewSizes)

                    val physId = effectivePhysicalId
                    val physChars = physId?.let { physMap[it] }
                    val physStreamMap = physChars?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)

                    if (physId != null && physChars != null && physStreamMap != null) {
                        val physCaps = physChars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
                        val physOrient = physChars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: devOrient
                        val physPreviewSizes = physStreamMap.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
                        val physPreviewSize = if (physPreviewSizes.isNotEmpty()) pickPreviewSize(physPreviewSizes) else devPreviewSize
                        val physRawSupported = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW in physCaps
                        val physRawSizes = if (physRawSupported) physStreamMap.getOutputSizes(ImageFormat.RAW_SENSOR)?.toList().orEmpty() else emptyList()
                        val lensKey = chosenLens?.key ?: "$camId:$physId"
                        val canPhysRaw = physRawSupported && physRawSizes.isNotEmpty() && lensKey !in physicalRawFailedKeys
                        val useRaw = effectiveRaw && canPhysRaw && video == null
                        val useRawOnly = useRaw && effectivePreferRawOnly
                        val useJpeg = !useRawOnly && video == null
                        val physRawSize = if (useRaw) physRawSizes.maxByOrNull { it.width * it.height } else null
                        val physJpegSizes = physStreamMap.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
                        val physJpegSize = if (useJpeg && physJpegSizes.isNotEmpty()) pickJpegSize(physJpegSizes) else null

                        val tenBitPhys = Build.VERSION.SDK_INT >= 33 &&
                            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT in physCaps
                        val hlgPhys = hlgAsked?.takeIf { tenBitPhys }
                        val physStreams = VideoTest.previewStreams(video = false, hlg = hlgPhys != null)

                        // Tier 3a: Full physical session (preview + RAW [+ JPEG] all pinned to physId).
                        if (physPreviewSizes.isNotEmpty()) {
                            val pSurf = renderer.prepareCameraSurface(physPreviewSize.width, physPreviewSize.height, false, physOrient)
                            surfPrepared = true
                            surf = pSurf
                            rReader = physRawSize?.let { sz -> newRawReader(sz, slack = 6, physicalId = physId) }
                            jReader = physJpegSize?.let { sz -> newJpegReader(sz) }

                            var configured: CameraCaptureSession? = null
                            for (candStream in physStreams) {
                                configured = configureSession(
                                    device = activeDev,
                                    preview = pSurf,
                                    raw = rReader,
                                    jpeg = jReader,
                                    stream = candStream,
                                    previewPhysicalId = physId,
                                    rawPhysicalId = physId,
                                    jpegPhysicalId = physId,
                                )
                                if (configured != null) {
                                    finalPreviewStream = candStream
                                    break
                                }
                            }
                            if (configured != null) {
                                finalSession = configured
                                finalRawReader = rReader
                                finalJpegReader = jReader
                                finalPhysicalId = physId
                                finalPhysicalPreview = true
                                actualRaw = rReader != null
                                actualRawOnly = useRawOnly && rReader != null
                                finalPreviewSize = physPreviewSize
                                finalRawSize = physRawSize
                                finalHlg = hlgPhys
                            } else {
                                Log.w(TAG, "Full physical session refused for $camId:$physId; trying hybrid logical preview + physical RAW")
                                val oldJ = jReader
                                jReader = null
                                closeOnCameraThread(null, null, oldJ)
                            }
                        }

                        // Tier 3b: Hybrid session (logical preview + physical RAW [+ optional logical JPEG]).
                        if (finalSession == null && useRaw && physRawSize != null) {
                            val lSurf = renderer.prepareCameraSurface(devPreviewSize.width, devPreviewSize.height, false, devOrient)
                            surfPrepared = true
                            surf = lSurf
                            if (rReader == null) rReader = newRawReader(physRawSize, slack = 6, physicalId = physId)
                            jReader = if (useJpeg) {
                                newJpegReader(pickJpegSize(activeDevStreamMap.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()))
                            } else {
                                null
                            }
                            val tenBitDev = Build.VERSION.SDK_INT >= 33 &&
                                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT in devCaps
                            val hlgDev = hlgAsked?.takeIf { tenBitDev }
                            val devStreams = VideoTest.previewStreams(video = false, hlg = hlgDev != null)
                            var configured: CameraCaptureSession? = null
                            for (candStream in devStreams) {
                                configured = configureSession(
                                    device = activeDev,
                                    preview = lSurf,
                                    raw = rReader,
                                    jpeg = jReader,
                                    stream = candStream,
                                    previewPhysicalId = null,
                                    rawPhysicalId = physId,
                                    jpegPhysicalId = null,
                                )
                                if (configured != null) {
                                    finalPreviewStream = candStream
                                    break
                                }
                            }
                            if (configured != null) {
                                finalSession = configured
                                finalRawReader = rReader
                                finalJpegReader = jReader
                                finalPhysicalId = physId
                                finalPhysicalPreview = false
                                actualRaw = true
                                actualRawOnly = useRawOnly
                                finalPreviewSize = devPreviewSize
                                finalRawSize = physRawSize
                                finalHlg = hlgDev
                            } else {
                                Log.w(TAG, "Hybrid physical RAW session refused for $camId:$physId; falling back to logical JPEG")
                                physicalRawFailedKeys += lensKey
                                val oldR = rReader
                                val oldJ = jReader
                                rReader = null
                                jReader = null
                                closeOnCameraThread(null, null, oldR, oldJ)
                            }
                        }

                        // Tier 3c: Logical JPEG fallback when physical RAW/preview failed.
                        if (finalSession == null) {
                            val lSurf = renderer.prepareCameraSurface(devPreviewSize.width, devPreviewSize.height, false, devOrient)
                            surfPrepared = true
                            surf = lSurf
                            val fallbackJpeg = pickJpegSize(activeDevStreamMap.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty())
                            fjReader = newJpegReader(fallbackJpeg)
                            val fallbackSession = configureSession(activeDev, lSurf, null, fjReader, PreviewStream())
                            if (fallbackSession == null) {
                                Log.w(TAG, "Couldn't create Camera2 capture session for $camId")
                                _ui.value = _ui.value.copy(ready = false)
                                return
                            }
                            finalSession = fallbackSession
                            finalRawReader = null
                            finalJpegReader = fjReader
                            finalPhysicalId = null
                            finalPhysicalPreview = false
                            actualRaw = false
                            actualRawOnly = false
                            finalPreviewStream = PreviewStream()
                            finalPreviewSize = devPreviewSize
                            finalRawSize = null
                            finalHlg = null
                        }
                    } else {
                        // Standard standalone camera / logical main / front camera / video mode.
                        val rawSupported = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW in devCaps
                        val rawSizes = if (rawSupported) activeDevStreamMap.getOutputSizes(ImageFormat.RAW_SENSOR)?.toList().orEmpty() else emptyList()
                        val canRaw = rawSupported && rawSizes.isNotEmpty()
                        val useRaw = effectiveRaw && canRaw && video == null
                        val useRawOnly = useRaw && effectivePreferRawOnly
                        val useJpeg = !useRawOnly && video == null

                        val tenBit = Build.VERSION.SDK_INT >= 33 &&
                            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT in devCaps
                        if (hlgAsked != null && !tenBit) Log.w(TAG, "preview hdr: camera $camId has no 10-bit output; staying sRGB")
                        val hlg = hlgAsked?.takeIf { tenBit }
                        val previewStreams = VideoTest.previewStreams(video = devVideoSize != null, hlg = hlg != null)
                        val rawSize = if (useRaw) rawSizes.maxByOrNull { it.width * it.height } else null
                        val jpegSize = if (useJpeg) {
                            pickJpegSize(activeDevStreamMap.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty())
                        } else {
                            null
                        }

                        val sSurf = renderer.prepareCameraSurface(devPreviewSize.width, devPreviewSize.height, effectiveFront, devOrient)
                        surfPrepared = true
                        surf = sSurf
                        rReader = rawSize?.let { sz ->
                            val rawSlack = if (rawTest != null || videoMode) 12 else 6
                            newRawReader(sz, slack = rawSlack, physicalId = null)
                        }
                        jReader = jpegSize?.let { sz -> newJpegReader(sz) }

                        var configured: CameraCaptureSession? = null
                        for ((i, candidate) in previewStreams.withIndex()) {
                            configured = configureSession(activeDev, sSurf, rReader, jReader, candidate)
                            if (configured != null) {
                                finalPreviewStream = candidate
                                break
                            }
                            previewStreams.getOrNull(i + 1)?.let { next ->
                                Log.w(TAG, "session refused with preview ${candidate.describe()}${if (rReader != null) " and RAW" else ""}; trying ${next.describe()}")
                            }
                        }

                        if (configured != null) {
                            finalSession = configured
                            finalRawReader = rReader
                            finalJpegReader = jReader
                            actualRaw = useRaw
                            actualRawOnly = useRawOnly
                            finalPreviewSize = devPreviewSize
                            finalRawSize = rawSize
                            finalVideoSize = devVideoSize
                            finalHlg = hlg
                        } else if (useRaw) {
                            Log.w(TAG, "RAW session refused on camera $camId, falling back to JPEG")
                            val oldR = rReader
                            val oldJ = jReader
                            rReader = null
                            jReader = null
                            closeOnCameraThread(null, null, oldR, oldJ)
                            val fallbackJpeg = pickJpegSize(activeDevStreamMap.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty())
                            fjReader = newJpegReader(fallbackJpeg)
                            val fallbackSession = configureSession(activeDev, sSurf, null, fjReader, PreviewStream())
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
                            finalPreviewStream = PreviewStream()
                            finalPreviewSize = devPreviewSize
                            finalRawSize = null
                            finalVideoSize = devVideoSize
                            finalHlg = null
                        } else {
                            Log.w(TAG, "Couldn't create Camera2 capture session for $camId")
                            _ui.value = _ui.value.copy(ready = false)
                            return
                        }
                    }
                }

                val activeSensorChars = finalPhysicalId?.let { physMap[it] } ?: devChars
                cameraDevice = opened
                captureSession = finalSession
                deviceChars = devChars
                cameraChars = activeSensorChars
                physicalCharsMap = physMap
                previewSurface = surf
                rawReader = finalRawReader
                multiResRawHandle = finalMultiRes
                jpegReader = finalJpegReader
                videoStreamSize = finalVideoSize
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
                    mrHandle?.let { runCatching { it.close() } }
                    if (surfPrepared) renderer.releaseCameraSurface()
                }
            }

            val boundChars = cameraChars ?: devChars
            val devCaps = devChars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
            this.front = effectiveFront
            videoModeActive = videoMode
            rawActive = actualRaw
            rawOnly = actualRawOnly
            boundDeviceIsLogical = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA in devCaps
            boundLens = chosenLens
            boundPhysicalId = finalPhysicalId
            boundPhysicalPreview = finalPhysicalPreview
            activePhysicalId = finalPhysicalId
            activeOpticalZoom = when {
                effectiveFront || lockSingleMain -> 1f
                finalPhysicalId != null -> chosenLens?.opticalZoom ?: topo?.opticalZoomByCameraId?.get(finalPhysicalId) ?: 1f
                finalMultiRes != null -> chosenLens?.opticalZoom ?: 1f
                chosenLens != null && !boundDeviceIsLogical -> chosenLens.opticalZoom
                else -> chosenLens?.opticalZoom ?: 1f
            }
            physicalRequestKeys = devChars.availablePhysicalCameraRequestKeys?.toSet().orEmpty()
            physicalZoomRange = finalPhysicalId?.let { physMap[it] }?.let { readZoomRange(it) }

            deviceActiveArray = devChars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            maxAfRegions = devChars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            maxAeRegions = devChars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
            afRegions = null
            aeRegions = null
            tapFocusModeActive = false
            afSettled = false
            settledFocus = null
            meteredExposureNs = 0L
            meteredIso = 0

            oisLogged = false
            toneModes = devChars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
            previewTone = PreviewTone.override(previewToneProp) ?: PreviewTone.choose(toneModes)
            srgbTonemap = when (previewTone) {
                PreviewTone.Mode.ContrastCurveSrgb -> {
                    val curve = PreviewTone.srgbCurve(PreviewTone.curvePoints(devChars.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS)))
                    TonemapCurve(curve, curve, curve)
                }
                PreviewTone.Mode.ContrastCurveIdentity -> PreviewTone.identityCurve.let { TonemapCurve(it, it, it) }
                else -> null
            }
            faceDetectSimple = devChars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
                ?.contains(CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE) == true
            hasFlashUnit = devChars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true

            evRange = devChars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: android.util.Range(0, 0)
            val evStep = devChars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat()?.takeIf { it > 0f } ?: (1f / 3f)
            // A rebind of the same camera (back from another app) keeps its EV: published as 0, the
            // camera screen would save that 0 as the locked EV.
            evIndex = (keepEv / evStep).roundToInt().coerceIn(evRange.lower, evRange.upper)

            zoomRatioSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                devChars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null
            val devZoomPair = if (videoMode) 1f to 1f else readZoomRange(devChars)
            deviceMinZoom = devZoomPair.first
            deviceMaxZoom = devZoomPair.second

            val stops: List<Float>
            if (!effectiveFront && !lockSingleMain && topo != null) {
                minZoom = topo.minZoom
                maxZoom = topo.maxZoom
                currentZoom = initialDisplayZoom.coerceIn(minZoom, maxZoom)
                stops = CameraLenses.buildZoomStops(topo.lenses, minZoom, maxZoom)
            } else {
                minZoom = devZoomPair.first
                maxZoom = devZoomPair.second
                currentZoom = 1f.coerceIn(minZoom, maxZoom)
                stops = if (videoMode) listOf(1f) else CameraLenses.rangeBasedZoomStops(minZoom, maxZoom)
            }

            applySensorCharacteristics(boundChars, rawActive = actualRaw, explicitRawSize = finalRawSize)
            precaptureSkipAfter = PrecaptureSequence.skipAfterFor(
                devChars.get(CameraCharacteristics.REQUEST_PIPELINE_MAX_DEPTH)?.toInt() ?: 0,
            )

            colorMemo.reset()
            renderer.cameraColor = CameraColor.IDENTITY
            renderer.hlgGain = PreviewHdr.gain(hlgGainProp) ?: app.silvr.film.Hlg.referenceWhiteGain.toFloat()
            renderer.sourceHlg = if (finalPreviewStream.hlg) finalHlg else null
            when {
                finalPreviewStream.hlg -> Log.i(TAG, "preview hdr: HLG10 stream, read through $finalHlg, gain ${renderer.hlgGain}")
                finalHlg != null -> Log.w(TAG, "preview hdr: the camera refused HLG10${if (actualRaw) " with RAW" else ""}; the viewfinder stays sRGB")
            }
            runCatching { logCameraFacts(boundChars) }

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

            val digitalZoom = CameraLenses.computeDigitalZoom(
                displayZoom = currentZoom,
                opticalZoom = activeOpticalZoom,
                maxDigitalZoom = chosenLens?.maxDigitalZoom ?: deviceMaxZoom,
            )
            desiredBind = cfg.copy(targetZoom = currentZoom, targetLens = chosenLens)

            val bindModeLabel = when {
                finalMultiRes != null -> "multi-res RAW"
                finalPhysicalId != null && finalPhysicalPreview -> "physical=$finalPhysicalId (preview+RAW)"
                finalPhysicalId != null -> "physical=$finalPhysicalId (logical preview + physical RAW)"
                else -> "direct"
            }
            Log.i(
                TAG,
                "bound Camera2 id=$camId [$bindModeLabel] (${if (effectiveFront) "front" else "back"}, videoMode=$videoMode): " +
                    "RAW=$actualRaw (rawOnly=$actualRawOnly, manual=$manualSensorSupported, " +
                    "${finalRawSize?.width ?: 0}x${finalRawSize?.height ?: 0}, shortest frame ${shortestRawFrameNs / 1000} µs), " +
                    "preview=${finalPreviewSize.width}x${finalPreviewSize.height} (${finalPreviewStream.describe()}), " +
                    "zoom=$currentZoom× (optical=${activeOpticalZoom}×, digital=${digitalZoom}×, range=$minZoom-$maxZoom, stops=$stops)",
            )

            _ui.value = CameraUi(
                ready = true,
                front = effectiveFront,
                hasFrontAndBack = hasBack && hasFrontCam,
                hasFlash = hasFlashUnit,
                minZoom = minZoom,
                maxZoom = maxZoom,
                zoom = currentZoom,
                opticalZoom = activeOpticalZoom,
                digitalZoom = digitalZoom,
                zoomStops = stops,
                evMin = evRange.lower * evStep,
                evMax = evRange.upper * evStep,
                evStep = evStep,
                ev = evIndex * evStep,
                filmEv = filmEvFor(evStep),
                raw = actualRaw,
                hdr = actualRawOnly && manualSensorSupported,
                minIso = minIso,
                maxIso = maxHdrIso,
                minExposureNs = minExposureNs,
                maxExposureNs = maxExposureNs,
                shortestRawFrameNs = shortestRawFrameNs,
            )

            applyPreviewRepeating()
        }
    }

    /** Updates sensor-specific calibration, exposure/ISO bounds, OIS, and aperture from [chars]. */
    private fun applySensorCharacteristics(
        chars: CameraCharacteristics,
        rawActive: Boolean,
        explicitRawSize: Size? = null,
    ) {
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
        val aeModes = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)
        manualSensorSupported = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps &&
            (aeModes == null || CameraMetadata.CONTROL_AE_MODE_OFF in aeModes)
        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        ois = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
        lensShadingMapSupported = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)
            ?.contains(CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON) == true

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
        lensAperture = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 1.8f

        calibration = runCatching { readCalibration(chars) }.getOrNull()
        rgbFromCamera = runCatching { sensorColor(chars) }.onFailure { Log.w(TAG, "no sensor colour", it) }.getOrNull()

        val sMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val rSize = explicitRawSize ?: sMap?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height }
        shortestRawFrameNs = if (rawActive && sMap != null && rSize != null) {
            runCatching { sMap.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, rSize) }.getOrDefault(0L)
        } else {
            0L
        }
    }

    private fun newRawReader(size: Size, slack: Int, physicalId: String?): ImageReader =
        ImageReader.newInstance(size.width, size.height, ImageFormat.RAW_SENSOR, slack).apply {
            setOnImageAvailableListener({ reader -> takeRawImages(reader, physicalId) }, cameraHandler)
        }

    private fun newJpegReader(size: Size): ImageReader =
        ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2).apply {
            setOnImageAvailableListener({ reader ->
                val img = runCatching { reader.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
                val cap = activeCapture
                if (cap != null) cap.onJpegImage(CapturedImage(img, reader, null)) else img.close()
            }, cameraHandler)
        }

    private fun loadPhysicalCharsMap(chars: CameraCharacteristics): Map<String, CameraCharacteristics> {
        val ids = LinkedHashSet<String>()
        runCatching { ids += chars.physicalCameraIds }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ids += Api31MultiRes.rawPhysicalCameraIds(chars)
        }
        if (ids.isEmpty()) return emptyMap()
        val map = LinkedHashMap<String, CameraCharacteristics>(ids.size)
        for (pid in ids) {
            runCatching { manager.getCameraCharacteristics(pid) }.getOrNull()?.let { map[pid] = it }
        }
        return map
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
            val mr = multiResRawHandle
            val jpeg = jpegReader
            cameraDevice = null
            captureSession = null
            rawReader = null
            multiResRawHandle = null
            jpegReader = null
            previewSurface = null
            boundPhysicalId = null
            boundPhysicalPreview = false
            activePhysicalId = null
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
                mr?.let { runCatching { it.close() } }
            } else if (raw != null || jpeg != null || mr != null) {
                lifecycleScope.launch {
                    withContext(NonCancellable) {
                        withTimeoutOrNull(FRAME_WRITE_DRAIN_MS) { ArrayList(pendingWrites).forEach { it.await() } }
                    }
                    closeOnCameraThread(null, null, raw, jpeg)
                    mr?.let { withContext(NonCancellable + cameraDispatcher) { runCatching { it.close() } } }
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
        multiResRaw: MultiResRawHandle? = null,
        previewPhysicalId: String? = null,
        rawPhysicalId: String? = null,
        jpegPhysicalId: String? = null,
    ): CameraCaptureSession? = suspendCancellableCoroutine { done ->
        val outputs = buildList {
            add(
                OutputConfiguration(preview).apply {
                    if (previewPhysicalId != null) setPhysicalCameraId(previewPhysicalId)
                    if (stream.videoUseCase && Build.VERSION.SDK_INT >= 33) {
                        streamUseCase = CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_VIDEO_RECORD.toLong()
                    }
                    if (stream.hlg && Build.VERSION.SDK_INT >= 33) {
                        dynamicRangeProfile = android.hardware.camera2.params.DynamicRangeProfiles.HLG10
                    }
                },
            )
            if (multiResRaw != null) {
                addAll(multiResRaw.outputConfigurations())
            } else if (raw != null) {
                add(
                    OutputConfiguration(raw.surface).apply {
                        if (rawPhysicalId != null) setPhysicalCameraId(rawPhysicalId)
                    },
                )
            }
            if (jpeg != null) {
                add(
                    OutputConfiguration(jpeg.surface).apply {
                        if (jpegPhysicalId != null) setPhysicalCameraId(jpegPhysicalId)
                    },
                )
            }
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

    /** Returns the physical sub-camera's CaptureResult when available, falling back to [result]. */
    private fun physicalCaptureResult(result: TotalCaptureResult, physicalId: String?): CaptureResult {
        if (physicalId == null) return result
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Api31MultiRes.physicalTotalResult(result, physicalId)?.let { return it }
        }
        @Suppress("DEPRECATION")
        result.physicalCameraResults[physicalId]?.let { return it }
        return result
    }

    private fun <T> resultField(result: TotalCaptureResult, physResult: CaptureResult, key: CaptureResult.Key<T>): T? =
        if (physResult !== result) physResult.get(key) ?: result.get(key) else result.get(key)

    /** Tracks seamless logical multi-camera physical sensor switches (`LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID`). */
    private fun handleLogicalActivePhysicalChange(reportedPhys: String) {
        if (reportedPhys == activePhysicalId) return
        activePhysicalId = reportedPhys
        val prevOis = ois
        val physChars = physicalCharsMap[reportedPhys]
        if (physChars != null) {
            cameraChars = physChars
            applySensorCharacteristics(physChars, rawActive = rawActive)
            val kelvin = wbKelvin
            if (kelvin != null) {
                val cal = calibration
                val rgb = rgbFromCamera
                if (cal != null && rgb != null) {
                    val ccm = cal.ccm(kelvin)
                    renderer.cameraColor = CameraColor.correction(rgb, ccm)
                    colorMemo.setManualCcm(ccm)
                } else {
                    colorMemo.reset()
                }
            } else {
                colorMemo.reset()
            }
            if (kelvin != null || ois != prevOis) {
                applyPreviewRepeating()
            }
        }
        val opt = backTopology?.opticalZoomByCameraId?.get(reportedPhys)
        if (opt != null && abs(opt - activeOpticalZoom) > 0.01f) {
            activeOpticalZoom = opt
        }
        val dig = CameraLenses.computeDigitalZoom(currentZoom, activeOpticalZoom)
        _ui.update { cur ->
            if (!cur.ready || cur.front) cur
            else cur.copy(
                opticalZoom = activeOpticalZoom,
                digitalZoom = dig,
                hdr = rawOnly && manualSensorSupported,
                minIso = minIso,
                maxIso = maxHdrIso,
                minExposureNs = minExposureNs,
                maxExposureNs = maxExposureNs,
                shortestRawFrameNs = shortestRawFrameNs,
            )
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            if (request.tag !== PRECAPTURE_TRIGGER) return
            Log.w(TAG, "AE precapture trigger frame failed (reason ${failure.reason}); following AE from the next frames")
            aePrecaptureWaiter?.sequence?.onTriggerFailed()
        }

        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            rawRecorder?.onResult(result)
            if (boundDeviceIsLogical && boundPhysicalId == null && !videoModeActive && !bracketing) {
                result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)?.let { physId ->
                    if (physId != activePhysicalId) handleLogicalActivePhysicalChange(physId)
                }
            }
            val physIdForMeta = boundPhysicalId ?: activePhysicalId
            val physResult = physicalCaptureResult(result, physIdForMeta)

            val af = resultField(result, physResult, CaptureResult.CONTROL_AF_STATE)
            val settled = af == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED ||
                af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
            if (settled) resultField(result, physResult, CaptureResult.LENS_FOCUS_DISTANCE)?.let { settledFocus = it }
            if (!bracketing) afSettled = settled

            val aeReported = resultField(result, physResult, CaptureResult.CONTROL_AE_STATE)
            val ae = aeReported ?: CaptureResult.CONTROL_AE_STATE_INACTIVE
            latestAeState = ae
            val waiter = aePrecaptureWaiter
            if (waiter != null && waiter.sequence.onResult(aeReported, fromTrigger = request.tag === PRECAPTURE_TRIGGER)) {
                aePrecaptureWaiter = null
                waiter.done.complete(Unit)
            }

            if (!oisLogged) {
                oisLogged = true
                Log.i(TAG, "OIS: ${if (ois) "requested" else "not available"}, applied ${resultField(result, physResult, CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)}")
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
            val ccmTransform = resultField(result, physResult, CaptureResult.COLOR_CORRECTION_TRANSFORM)
            val neutralPoint = resultField(result, physResult, CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
            val colorGains = resultField(result, physResult, CaptureResult.COLOR_CORRECTION_GAINS)
            updateViewfinderColor(ccmTransform, neutralPoint, colorGains)
            val expNs = resultField(result, physResult, CaptureResult.SENSOR_EXPOSURE_TIME)?.also { meteredExposureNs = it } ?: meteredExposureNs
            val iso = resultField(result, physResult, CaptureResult.SENSOR_SENSITIVITY)?.also { meteredIso = it } ?: meteredIso
            val nowMs = SystemClock.elapsedRealtime()
            if (nowMs - lastTelemetryPushMs >= TELEMETRY_INTERVAL_MS && expNs > 0L && iso > 0) {
                lastTelemetryPushMs = nowMs
                val faces = result.get(CaptureResult.STATISTICS_FACES)?.size ?: 0
                val focusD = resultField(result, physResult, CaptureResult.LENS_FOCUS_DISTANCE)
                val lockedWb = wbKelvin != null
                val est = if (!lockedWb) {
                    val cal = calibration
                    if (colorGains != null && cal != null) {
                        cal.estimateKelvinAndTint(
                            colorGains.red,
                            (colorGains.greenEven + colorGains.greenOdd) * 0.5f,
                            colorGains.blue,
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
        val physId = boundPhysicalId
        val builder = if (physId != null && physicalRequestKeys.isNotEmpty()) {
            runCatching { device.createCaptureRequest(template, setOf(physId)) }.getOrNull()
                ?: runCatching { device.createCaptureRequest(template) }
                    .onFailure { Log.w(TAG, "createCaptureRequest($template) failed", it) }
                    .getOrNull()
        } else {
            runCatching { device.createCaptureRequest(template) }
                .onFailure { Log.w(TAG, "createCaptureRequest($template) failed", it) }
                .getOrNull()
        } ?: return null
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
                    val needsRebind = front || !rawActive || !rawOnly || rawReader == null || !videoModeActive ||
                        currentZoom != 1f || boundPhysicalId != null || multiResRawHandle != null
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
                        restore?.let { bind(it.owner, it.front, it.raw, it.preferRawOnly, keepEv = _ui.value.ev, videoMode = it.videoMode, targetZoom = it.targetZoom, requestedLens = it.targetLens) }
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
                        restore?.let { bind(it.owner, it.front, it.raw, it.preferRawOnly, keepEv = _ui.value.ev, videoMode = it.videoMode, targetZoom = it.targetZoom, requestedLens = it.targetLens) }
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

    /** API 30+ zooms with CONTROL_ZOOM_RATIO when supported on the opened device (3A regions in post-zoom coordinates), else a crop region. */
    private fun usesZoomRatio(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && zoomRatioSupported && deviceMaxZoom > deviceMinZoom

    /** Active RAW capture Surface, whether single-resolution [ImageReader] or API 31+ [MultiResolutionImageReader]. */
    private fun rawCaptureSurface(): Surface? = multiResRawHandle?.surface ?: rawReader?.surface

    private fun applyZoom(builder: CaptureRequest.Builder) {
        if (boundDeviceIsLogical) {
            val logicalZoom = currentZoom.coerceIn(deviceMinZoom, deviceMaxZoom)
            if (usesZoomRatio()) {
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, logicalZoom)
            } else {
                val array = deviceActiveArray ?: activeArray ?: return
                val r = zoomCropRegion(array.width(), array.height(), logicalZoom)
                builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(r[0], r[1], r[2], r[3]))
            }
            // In Tier 3a (preview + RAW pinned to a physical sub-camera), also apply sensor-local
            // digital zoom via physical request keys when the HAL advertises them.
            val physId = boundPhysicalId
            if (physId != null && boundPhysicalPreview && physicalRequestKeys.isNotEmpty()) {
                val sensorZoom = CameraLenses.computeDigitalZoom(currentZoom, activeOpticalZoom)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && CaptureRequest.CONTROL_ZOOM_RATIO in physicalRequestKeys) {
                    val range = physicalZoomRange
                    val clamped = if (range != null) sensorZoom.coerceIn(range.first, range.second) else sensorZoom
                    runCatching { builder.setPhysicalCameraKey(CaptureRequest.CONTROL_ZOOM_RATIO, clamped, physId) }
                } else if (CaptureRequest.SCALER_CROP_REGION in physicalRequestKeys) {
                    val pArray = activeArray
                    if (pArray != null) {
                        val r = zoomCropRegion(pArray.width(), pArray.height(), sensorZoom)
                        runCatching { builder.setPhysicalCameraKey(CaptureRequest.SCALER_CROP_REGION, Rect(r[0], r[1], r[2], r[3]), physId) }
                    }
                }
            }
            return
        }

        // Standalone camera (Tier 2 discrete UW/Main/Tele lens, front camera, or single-lens device):
        // zoom is sensor-local (`1×` at native optical stop, `2×` at 10× on a 5× telephoto).
        val sensorZoom = CameraLenses.computeDigitalZoom(currentZoom, activeOpticalZoom, deviceMaxZoom)
            .coerceIn(deviceMinZoom, deviceMaxZoom)
        if (usesZoomRatio()) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, sensorZoom)
            return
        }
        val array = deviceActiveArray ?: activeArray ?: return
        val r = zoomCropRegion(array.width(), array.height(), sensorZoom)
        builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(r[0], r[1], r[2], r[3]))
    }

    private fun resetTapFocus() {
        afRegions = null
        aeRegions = null
        tapFocusModeActive = false
        applyPreviewRepeating()
    }

    /**
     * Undoes the phone's colour matrix for this frame and applies the RAW's scene-adapted matrix
     * when it changes, then applies Lab white balance's cast from the camera's grey ([neutral],
     * falling back to [gains] when a HAL omits or stubs `SENSOR_NEUTRAL_COLOR_POINT`). Still runs
     * when a HAL omits `COLOR_CORRECTION_TRANSFORM` so Lab cast is never skipped on front cameras.
     */
    private fun updateViewfinderColor(
        t: ColorSpaceTransform?,
        neutral: Array<Rational>?,
        gains: RggbChannelVector?,
    ) {
        val hasCcm = t != null
        val ccm = colorMemo.ccmScratch
        if (t != null) {
            for (i in 0 until 9) ccm[i] = t.getElement(i % 3, i / 3).toFloat()
        }
        val ns = colorMemo.neutralScratch
        val neutralSource = resolveViewfinderNeutral(
            neutralR = neutral?.getOrNull(0)?.toFloat(),
            neutralG = neutral?.getOrNull(1)?.toFloat(),
            neutralB = neutral?.getOrNull(2)?.toFloat(),
            gainR = gains?.red,
            gainGe = gains?.greenEven,
            gainGo = gains?.greenOdd,
            gainB = gains?.blue,
            out = ns,
        )
        val hasNeutral = neutralSource != NeutralSource.None
        if (!hasCcm && !hasNeutral) return
        val first = colorMemo.isFirst
        val correction = colorMemo.update(
            rgbFromCamera = rgbFromCamera,
            hasCcm = hasCcm,
            hasNeutral = hasNeutral,
            computeCast = ::labCast,
            computeSceneRgb = ::sceneRgbFromCamera,
        ) ?: return
        renderer.cameraColor = correction
        if (first) {
            val sceneK = if (hasNeutral) calibration?.let { LabWhiteBalance.sceneKelvin(DngColor(ns, it)) } else null
            val ccmSummary = if (hasCcm) ccm.joinToString { "%.3f".format(it) } else "none"
            val neutralSummary = if (hasNeutral) "${ns.joinToString { "%.3f".format(it) }} ($neutralSource)" else "none"
            Log.i(
                TAG,
                "viewfinder colour (${if (front) "front" else "back"}): CCM [$ccmSummary], " +
                    "neutral [$neutralSummary], sceneK=${sceneK?.roundToInt() ?: "?"}, " +
                    "correction [${correction.joinToString { "%.3f".format(it) }}]",
            )
        }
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

    /** Scene-CCT Bradford-adapted sRGB-from-camera matrix matching `negs`/`rawler` in auto/Lab WB. */
    private fun sceneRgbFromCamera(neutral: FloatArray): FloatArray? {
        if (wbKelvin != null) return null
        val cal = calibration ?: return null
        val sceneK = LabWhiteBalance.sceneKelvin(DngColor(neutral, cal)) ?: return null
        return cal.developedRgbFromCamera(sceneK)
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
            "camera facts (${if (front) "front" else "back"}): hardware level ${chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)}, " +
                // Shutter priority's speeds and the film-exposure plan's table (docs/plan-film-exposure.md).
                "exposure time ${chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)} ns, " +
                "ISO ${chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)}, " +
                "max frame duration ${chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION)} ns, " +
                "lens shading in RAW ${chars.get(CameraCharacteristics.SENSOR_INFO_LENS_SHADING_APPLIED)}, " +
                "post-RAW boost range ${chars.get(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE)}, " +
                "illuminants ${chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)}/${chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt()}, " +
                "colorMatrix1 [${matrix(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1))}], " +
                "colorMatrix2 [${matrix(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2))}], " +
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

    /**
     * Whether moving to [targetZoom] requires rebinding to a different physical rear lens (false
     * for single-lens cameras, front camera, seamless `MultiResolutionImageReader` RAW sessions,
     * seamless logical JPEG zoom, and digital zoom within the currently bound lens).
     */
    fun needsLensSwitch(targetZoom: Float): Boolean {
        if (front || videoModeActive || activeVideoRecording != null) return false
        val topo = backTopology ?: return false
        if (topo.lenses.size <= 1) return false
        val clamped = targetZoom.coerceIn(minZoom, maxZoom)
        val targetLens = CameraLenses.selectLensForZoom(topo.lenses, clamped, boundLens, useHysteresis = false) ?: return false
        return requiresSessionRebindForLens(topo, targetLens, clamped)
    }

    private fun requiresSessionRebindForLens(
        topo: BackCameraTopology,
        targetLens: CameraLens,
        displayZoom: Float,
    ): Boolean {
        // Seamless Tier 1 MultiResolutionImageReader covers all its physical RAW lenses without rebinding.
        if (multiResRawHandle != null && targetLens.coveredByMultiResRaw) return false
        // Seamless logical JPEG covers everything inside the logical camera's zoom ratio range.
        val cfg = desiredBind
        if (cfg != null && !cfg.raw && boundDeviceIsLogical && boundPhysicalId == null &&
            displayZoom in (topo.logicalMinZoom - 0.02f)..(topo.logicalMaxZoom + 0.02f)
        ) {
            return false
        }
        val current = boundLens ?: return false
        return targetLens.key != current.key
    }

    @JvmOverloads
    fun setZoom(ratio: Float, immediate: Boolean = false) {
        if (videoModeActive || activeVideoRecording != null) return
        val ui = _ui.value
        val r = ratio.coerceIn(ui.minZoom, ui.maxZoom)
        val topo = if (!front) backTopology else null
        val targetLens = if (topo != null && topo.lenses.size > 1) {
            CameraLenses.selectLensForZoom(topo.lenses, r, boundLens, useHysteresis = !immediate)
        } else {
            boundLens
        }
        if (topo != null && targetLens != null && requiresSessionRebindForLens(topo, targetLens, r)) {
            currentZoom = r
            if (immediate) {
                val nextDig = CameraLenses.computeDigitalZoom(r, targetLens.opticalZoom, targetLens.maxDigitalZoom)
                _ui.value = ui.copy(zoom = r, opticalZoom = targetLens.opticalZoom, digitalZoom = nextDig)
                scheduleLensSwitch(targetLens, r, delayMs = 0L)
            } else {
                // Keep the currently bound sensor digitally zooming during continuous pinch gestures
                // so the viewfinder stays live until the debounced physical lens rebind settles.
                val liveOpt = boundLens?.opticalZoom ?: activeOpticalZoom
                val liveDig = CameraLenses.computeDigitalZoom(r, liveOpt, deviceMaxZoom)
                _ui.value = ui.copy(zoom = r, opticalZoom = liveOpt, digitalZoom = liveDig)
                cameraHandler.post { applyPreviewRepeating() }
                scheduleLensSwitch(targetLens, r, delayMs = PINCH_LENS_SWITCH_DEBOUNCE_MS)
            }
            return
        }

        lensSwitchJob?.cancel()
        lensSwitchJob = null
        currentZoom = r
        val opt = when {
            front -> 1f
            multiResRawHandle != null || (boundDeviceIsLogical && boundPhysicalId == null) -> {
                activePhysicalId?.let { topo?.opticalZoomByCameraId?.get(it) }
                    ?: targetLens?.opticalZoom
                    ?: activeOpticalZoom
            }
            else -> boundLens?.opticalZoom ?: activeOpticalZoom
        }
        val dig = CameraLenses.computeDigitalZoom(r, opt, targetLens?.maxDigitalZoom ?: deviceMaxZoom)
        _ui.value = ui.copy(zoom = r, opticalZoom = opt, digitalZoom = dig)
        desiredBind = desiredBind?.copy(targetZoom = r)
        cameraHandler.post { applyPreviewRepeating() }
    }

    private fun scheduleLensSwitch(targetLens: CameraLens, targetZoom: Float, delayMs: Long) {
        lensSwitchJob?.cancel()
        lensSwitchJob = lifecycleScope.launch {
            if (delayMs > 0L) delay(delayMs)
            // Never tear down the session mid-capture or while a video recording holds the camera.
            if (capturesInFlight.value > 0 || bracketing || recordingClaimsCamera || videoModeActive) return@launch
            val cfg = desiredBind ?: return@launch
            if (cfg.front || cfg.videoMode) return@launch
            bind(
                owner = cfg.owner,
                front = false,
                raw = cfg.raw,
                preferRawOnly = cfg.preferRawOnly,
                keepEv = _ui.value.ev,
                videoMode = false,
                targetZoom = targetZoom,
                requestedLens = targetLens,
            )
        }
    }

    /** Focus and meter at a point given in the viewfinder's normalized coordinates (0..1, top-left). */
    @JvmOverloads
    fun focus(x: Float, y: Float, aspectPortrait: Float = SENSOR_PORTRAIT_ASPECT) {
        val array = deviceActiveArray ?: activeArray ?: return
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
        val focusZoom = if (boundDeviceIsLogical) {
            currentZoom.coerceIn(deviceMinZoom, deviceMaxZoom)
        } else {
            CameraLenses.computeDigitalZoom(currentZoom, activeOpticalZoom, deviceMaxZoom)
        }
        // 3A regions are relative to the opened device's active array: (0, 0) is its top-left.
        val r = focusRegion(su, sv, 0, 0, array.width(), array.height(), focusZoom, usesZoomRatio())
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
        val rawSurf = rawCaptureSurface()
        val wantRaw = rawActive && rawSurf != null
        val wantJpeg = !rawOnly && jpegReader != null
        if (!wantRaw && !wantJpeg) {
            onResult(false)
            return
        }
        val isoCeiling = advertisedMaxIso
        val captureZoom = currentZoom
        val initialOptical = activeOpticalZoom
        capturesInFlight.update { it + 1 }
        updateCaptureActive()
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                captureSingle(shot, session, chars, rawSurf, wantRaw, wantJpeg, isoCeiling, captureZoom, initialOptical, onExposureEnd, onResult)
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
        rawSurface: Surface?,
        wantRaw: Boolean,
        wantJpeg: Boolean,
        isoCeiling: Int,
        captureDisplayZoom: Float,
        initialOpticalZoom: Float,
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
            if (wantRaw && rawSurface != null) {
                req.addTarget(rawSurface)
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
                    val physRes = physicalCaptureResult(result, s.capturedPhysicalId ?: boundPhysicalId)
                    resultField(result, physRes, CaptureResult.SENSOR_SENSITIVITY)?.let { capturedIso.set(it) }
                    resultField(result, physRes, CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST)?.let { capturedBoost.set(it) }
                    if (held != null) {
                        // A camera may shorten a long manual exposure: the log shows whether it did.
                        val rTime = resultField(result, physRes, CaptureResult.SENSOR_EXPOSURE_TIME) ?: s.timeNs
                        Log.i(TAG, "${shot.id}: shutter priority asked ${s.timeNs / 1000}µs/ISO${s.iso} actual ${rTime / 1000}µs/ISO${capturedIso.get()}")
                    }
                },
            )
            val ok = executeCaptureRequests(session, listOf(req.build()), coordinator, CAPTURE_TIMEOUT_MS, onExposureEnd)
            if (needFlashPrecapture) {
                cameraHandler.post { applyPreviewRepeating() }
            }
            if (ok && wantRaw) {
                val effectiveCeiling = slot.capturedPhysicalId?.let { pid ->
                    physicalCharsMap[pid]?.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.upper
                } ?: isoCeiling
                recordSensorGain(shot, capturedIso.get(), effectiveCeiling, capturedBoost.get())
                reconcileCapturedShotOptics(shot, slot.capturedPhysicalId, captureDisplayZoom, initialOpticalZoom)
            }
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
     * Reconciles a captured shot's `opticalZoom` and `Recipe.zoom` against the physical sensor that
     * actually produced its RAW frame (for example, when a logical camera's HAL stays on the 1×
     * main sensor at 5× zoom because the subject is closer than the telephoto's minimum focus, or
     * when a shutter tap fires while a physical lens switch is still settling).
     */
    private fun reconcileCapturedShotOptics(
        shot: Shot,
        capturedPhysicalId: String?,
        displayZoom: Float,
        fallbackOpticalZoom: Float,
    ) {
        if (front) return
        val actualOptical = capturedPhysicalId?.let { backTopology?.opticalZoomByCameraId?.get(it) }
            ?: fallbackOpticalZoom
        val actualDigital = CameraLenses.computeDigitalZoom(displayZoom, actualOptical)
        val current = shot.read() ?: return
        if (abs(actualOptical - current.opticalZoom) <= 0.05f && abs(actualDigital - current.recipe.zoom) <= 0.02f) {
            return
        }
        shot.update { info ->
            info.copy(
                opticalZoom = actualOptical,
                recipe = info.recipe.copy(zoom = actualDigital),
            )
        }
        Log.i(
            TAG,
            "${shot.id}: reconciled RAW optics${capturedPhysicalId?.let { " (physical=$it)" } ?: ""}: " +
                "${actualOptical}× optical, ${actualDigital}× digital for ${displayZoom}× display zoom",
        )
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
    val hdrReady: Boolean get() = rawActive && manualSensorSupported && rawCaptureSurface() != null && meteredExposureNs > 0 &&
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
        val rawSurface = rawCaptureSurface() ?: return null
        if (!hdrReady) return null
        if (recordingClaimsCamera) {
            Log.w(TAG, "RAW HDR: a recording holds the camera")
            return null
        }

        val t0 = meteredExposureNs
        val iso0 = meteredIso
        val captureZoom = currentZoom
        val initialOptical = activeOpticalZoom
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
                builder.addTarget(rawSurface)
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
                    val physRes = physicalCaptureResult(actualRes, s.capturedPhysicalId ?: boundPhysicalId)
                    val rTime = resultField(actualRes, physRes, CaptureResult.SENSOR_EXPOSURE_TIME) ?: s.timeNs
                    val rIso = resultField(actualRes, physRes, CaptureResult.SENSOR_SENSITIVITY) ?: s.iso
                    val rBoost = resultField(actualRes, physRes, CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST)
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
            reconcileCapturedShotOptics(shot, slots.firstOrNull()?.capturedPhysicalId, captureZoom, initialOptical)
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
    private fun takeRawImages(reader: ImageReader, physicalCameraId: String? = null) {
        while (true) {
            // Null when no frame waits; IllegalStateException while every image is held.
            val img = runCatching { reader.acquireNextImage() }.getOrNull() ?: return
            val cap = activeCapture
            val recorder = rawRecorder
            when {
                cap != null -> cap.onRawImage(CapturedImage(img, reader, physicalCameraId))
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
        timestampOf = { it.image.timestamp },
        close = { captured ->
            captured.image.close()
            // A frame may be waiting for the image just freed ([takeRawImages]).
            val reader = captured.sourceReader ?: rawReader
            if (reader != null && reader !== jpegReader) {
                val physId = captured.physicalCameraId
                cameraHandler.post { takeRawImages(reader, physId) }
            }
        },
        writeParts = { slot, raw, jpeg, result -> writeFrameParts(chars, exifOrientation, slot, raw, jpeg, result) },
        onSlotDone = onSlotDone,
    )

    /** Encodes a frame into [slot]'s `.part` files: the RAW as a DNG, the JPEG as the camera made it (mirrored for the front camera). */
    private fun writeFrameParts(
        chars: CameraCharacteristics,
        exifOrientation: Int,
        slot: CaptureSlot,
        raw: CapturedImage?,
        jpeg: CapturedImage?,
        result: TotalCaptureResult,
    ) {
        if (raw != null && slot.rawPart != null) {
            val rawPhysId = raw.physicalCameraId ?: boundPhysicalId
            slot.capturedPhysicalId = rawPhysId
            val dngChars = rawPhysId?.let { physicalCharsMap[it] } ?: chars
            val dngResult = physicalCaptureResult(result, rawPhysId)
            try {
                writeDng(dngChars, dngResult, exifOrientation, raw.image, slot.rawPart)
            } catch (e: IllegalArgumentException) {
                if (dngResult !== result) {
                    Log.w(TAG, "DngCreator rejected physical result for $rawPhysId; retrying with logical result", e)
                    writeDng(dngChars, result, exifOrientation, raw.image, slot.rawPart)
                } else {
                    throw e
                }
            }
        }
        if (jpeg != null && slot.jpegPart != null) {
            val buf = jpeg.image.planes[0].buffer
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

    private fun writeDng(
        chars: CameraCharacteristics,
        result: CaptureResult,
        exifOrientation: Int,
        image: Image,
        target: File,
    ) {
        DngCreator(chars, result).use { dng ->
            dng.setOrientation(exifOrientation)
            target.outputStream().buffered(256 * 1024).use { out ->
                dng.writeImage(out, image)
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
        lensSwitchJob?.cancel()
        lensSwitchJob = null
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
        val mr = multiResRawHandle
        val jpeg = jpegReader
        // Cleared first, so the camera thread's callbacks stop sending requests to what is closing.
        captureSession = null
        cameraDevice = null
        rawReader = null
        multiResRawHandle = null
        jpegReader = null
        previewSurface = null
        boundPhysicalId = null
        boundPhysicalPreview = false
        activePhysicalId = null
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
        if (mr != null) {
            withContext(NonCancellable + cameraDispatcher) {
                runCatching { mr.close() }.onFailure { e -> Log.w(TAG, "multi-res RAW reader close failed", e) }
            }
        }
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

    /** Probes all rear cameras (both `cameraIdList` and logical `physicalCameraIds`) into a pure [BackCameraTopology]. */
    private fun probeBackCameraTopology(): BackCameraTopology? {
        val allIds = runCatching { manager.cameraIdList }.getOrNull() ?: return null
        val openableSet = allIds.toSet()
        val probes = mutableListOf<CameraProbeInfo>()
        val probedIds = HashSet<String>()

        fun probeOne(id: String, directlyOpenable: Boolean): CameraProbeInfo? {
            if (!probedIds.add(id)) return null
            val chars = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: return null
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (facing != null && facing != CameraCharacteristics.LENS_FACING_BACK) return null

            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
            val isLogical = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA in caps
            val isMonochrome = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME in caps
            val physIds = if (isLogical) runCatching { chars.physicalCameraIds }.getOrDefault(emptySet()) else emptySet()
            val multiResRawSizes = if (isLogical && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Api31MultiRes.rawPhysicalStreamSizes(chars)
            } else {
                emptyMap()
            }
            val multiResRawIds = multiResRawSizes.keys
            val multiResRawPixels = multiResRawSizes.mapValues { (_, sz) -> sz.width.toLong() * sz.height.toLong() }
            if (multiResRawSizes.isNotEmpty()) {
                Log.i(
                    TAG,
                    "logical $id multi-res RAW streams: [" +
                        multiResRawSizes.entries.joinToString { (pid, sz) -> "$pid:${sz.width}x${sz.height}" } + "]",
                )
            }

            val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val previewSizes = streamMap?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
            val rawCap = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps
            val rawSizes = if (rawCap) streamMap?.getOutputSizes(ImageFormat.RAW_SENSOR)?.toList().orEmpty() else emptyList()
            val jpegSizes = streamMap?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
            val maxRawPx = rawSizes.maxOfOrNull { it.width.toLong() * it.height.toLong() } ?: 0L
            val maxJpegPx = jpegSizes.maxOfOrNull { it.width.toLong() * it.height.toLong() } ?: 0L

            val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
            val physSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val pixelArray = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
            val activeRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            val activeFracW = if (pixelArray != null && pixelArray.width > 0 && activeRect != null && activeRect.width() > 0) {
                activeRect.width().toFloat() / pixelArray.width.toFloat()
            } else {
                1f
            }
            val activeFracH = if (pixelArray != null && pixelArray.height > 0 && activeRect != null && activeRect.height() > 0) {
                activeRect.height().toFloat() / pixelArray.height.toFloat()
            } else {
                1f
            }
            val (zMin, zMax) = readZoomRange(chars)

            return CameraProbeInfo(
                id = id,
                directlyOpenable = directlyOpenable,
                isLogical = isLogical,
                physicalIds = physIds,
                multiResRawPhysicalIds = multiResRawIds,
                multiResRawPixelsByPhysicalId = multiResRawPixels,
                focalLengthMm = focal,
                sensorWidthMm = physSize?.width ?: 0f,
                sensorHeightMm = physSize?.height ?: 0f,
                activeFractionW = activeFracW,
                activeFractionH = activeFracH,
                supportsRaw = rawCap && rawSizes.isNotEmpty(),
                supportsColorOutput = previewSizes.isNotEmpty() && (rawSizes.isNotEmpty() || jpegSizes.isNotEmpty()),
                isMonochrome = isMonochrome,
                minZoom = zMin,
                maxZoom = zMax,
                maxRawPixels = maxRawPx,
                maxJpegPixels = maxJpegPx,
            )
        }

        val pendingPhysicals = LinkedHashSet<String>()
        for (id in allIds) {
            val info = probeOne(id, directlyOpenable = true) ?: continue
            probes += info
            for (pid in info.physicalIds) {
                if (pid !in openableSet) pendingPhysicals += pid
            }
        }
        for (pid in pendingPhysicals) {
            probeOne(pid, directlyOpenable = false)?.let { probes += it }
        }

        val topo = CameraLenses.discoverBackCameraTopology(probes) ?: return null
        Log.i(
            TAG,
            "back camera topology: primary=${topo.primaryCameraId}, logical=${topo.logicalCameraId}, " +
                "multiResRaw=${topo.supportsMultiResRaw}, range=${topo.minZoom}×–${topo.maxZoom}×, " +
                "lenses=[" + topo.lenses.joinToString { l ->
                    "${l.opticalZoom}× (${l.key}, ${l.equiv35mm.roundToInt()}mm, RAW=${l.supportsRaw}, mr=${l.coveredByMultiResRaw})"
                } + "]",
        )
        return topo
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
        var manualCcm: FloatArray? = null
        if (kelvin != null) {
            val cal = calibration
            val rgb = rgbFromCamera
            if (cal != null && rgb != null) {
                val ccm = cal.ccm(kelvin)
                manualCcm = ccm
                renderer.cameraColor = CameraColor.correction(rgb, ccm)
            }
        }
        cameraHandler.post {
            if (manualCcm != null) colorMemo.setManualCcm(manualCcm) else colorMemo.reset()
            applyPreviewRepeating()
        }
    }

    private fun applyWhiteBalance(builder: CaptureRequest.Builder) {
        val kelvin = wbKelvin
        val cal = calibration
        if (kelvin == null || cal == null) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_FAST)
            return
        }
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
        return IlluminantCalibration.fromMatrices(
            k1 = IlluminantCalibration.kelvinForIlluminantCode(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)),
            cm1 = matrix(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)),
            cal1 = matrix(chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1)),
            k2 = IlluminantCalibration.kelvinForIlluminantCode(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt()),
            cm2 = matrix(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)),
            cal2 = matrix(chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2)),
        )
    }

    internal enum class NeutralSource { SensorNeutral, ColorGains, None }

    companion object {
        private const val TAG = "CameraController"

        /**
         * Resolves the camera's neutral point `(nR, nG, nB)` into [out] from
         * `SENSOR_NEUTRAL_COLOR_POINT`, falling back to `COLOR_CORRECTION_GAINS` (`[g/r, 1, g/b]`)
         * whenever the sensor neutral point is absent, non-positive, or a `[1, 1, 1]` placeholder
         * while `COLOR_CORRECTION_GAINS` carries active white-balance ratios.
         */
        internal fun resolveViewfinderNeutral(
            neutralR: Float?,
            neutralG: Float?,
            neutralB: Float?,
            gainR: Float?,
            gainGe: Float?,
            gainGo: Float?,
            gainB: Float?,
            out: FloatArray,
        ): NeutralSource {
            val validNeutral = neutralR != null && neutralG != null && neutralB != null &&
                neutralR.isFinite() && neutralG.isFinite() && neutralB.isFinite() &&
                neutralR > 1e-4f && neutralG > 1e-4f && neutralB > 1e-4f

            val gainG = if (gainGe != null && gainGo != null && gainGe.isFinite() && gainGo.isFinite()) {
                (gainGe + gainGo) * 0.5f
            } else {
                null
            }
            val validGains = gainR != null && gainG != null && gainB != null &&
                gainR.isFinite() && gainG.isFinite() && gainB.isFinite() &&
                gainR > 0.05f && gainG > 0.05f && gainB > 0.05f

            if (validNeutral) {
                val neutralIsPlaceholder = abs(neutralR - neutralG) < 1e-3f && abs(neutralB - neutralG) < 1e-3f
                val gainsAreActive = validGains &&
                    (abs(gainR / gainG - 1f) > 0.02f || abs(gainB / gainG - 1f) > 0.02f)
                if (!(neutralIsPlaceholder && gainsAreActive)) {
                    out[0] = neutralR
                    out[1] = neutralG
                    out[2] = neutralB
                    return NeutralSource.SensorNeutral
                }
            }
            if (validGains) {
                out[0] = gainG / gainR
                out[1] = 1f
                out[2] = gainG / gainB
                return NeutralSource.ColorGains
            }
            return NeutralSource.None
        }
        /** Debounce before rebinding across a physical lens boundary during continuous pinch-to-zoom. */
        private const val PINCH_LENS_SWITCH_DEBOUNCE_MS = 120L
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

/** API-safe wrapper around Android 12+'s `MultiResolutionImageReader` so ART on API 29–30 never resolves API 31 symbols. */
private interface MultiResRawHandle : AutoCloseable {
    val surface: Surface
    val streamSizes: Map<String, Size>
    fun outputConfigurations(): Collection<OutputConfiguration>
}

@RequiresApi(Build.VERSION_CODES.S)
private object Api31MultiRes {
    fun rawPhysicalStreamSizes(chars: CameraCharacteristics): Map<String, Size> {
        val map = chars.get(CameraCharacteristics.SCALER_MULTI_RESOLUTION_STREAM_CONFIGURATION_MAP) ?: return emptyMap()
        if (ImageFormat.RAW_SENSOR !in map.outputFormats) return emptyMap()
        val best = LinkedHashMap<String, Size>()
        for (info in map.getOutputInfo(ImageFormat.RAW_SENSOR)) {
            val pid = info.physicalCameraId
            if (pid.isEmpty()) continue
            val candidate = Size(info.width, info.height)
            val prev = best[pid]
            if (prev == null || candidate.width.toLong() * candidate.height.toLong() > prev.width.toLong() * prev.height.toLong()) {
                best[pid] = candidate
            }
        }
        return best
    }

    fun rawPhysicalCameraIds(chars: CameraCharacteristics): Set<String> =
        rawPhysicalStreamSizes(chars).keys

    fun createRawReader(
        chars: CameraCharacteristics,
        maxImages: Int,
        executor: Executor,
        onImageAvailable: (reader: ImageReader, physicalCameraId: String?) -> Unit,
    ): MultiResRawHandle? {
        val map = chars.get(CameraCharacteristics.SCALER_MULTI_RESOLUTION_STREAM_CONFIGURATION_MAP) ?: return null
        if (ImageFormat.RAW_SENSOR !in map.outputFormats) return null
        val infos = map.getOutputInfo(ImageFormat.RAW_SENSOR)
        if (infos.isEmpty()) return null
        // Pick the largest advertised multi-resolution RAW stream per physical camera.
        val selected = infos
            .filter { it.physicalCameraId.isNotEmpty() }
            .groupBy { it.physicalCameraId }
            .values
            .map { group -> group.maxBy { it.width.toLong() * it.height.toLong() } }
        if (selected.size < 2) return null
        val sizes = selected.associate { it.physicalCameraId to Size(it.width, it.height) }
        val reader = runCatching {
            MultiResolutionImageReader(selected, ImageFormat.RAW_SENSOR, maxImages)
        }.onFailure {
            Log.w("CameraController", "MultiResolutionImageReader(RAW_SENSOR) creation failed", it)
        }.getOrNull() ?: return null
        reader.setOnImageAvailableListener({ r ->
            val physId = runCatching { reader.getStreamInfoForImageReader(r).physicalCameraId }.getOrNull()
            onImageAvailable(r, physId?.ifEmpty { null })
        }, executor)
        return object : MultiResRawHandle {
            override val surface: Surface get() = reader.surface
            override val streamSizes: Map<String, Size> = sizes
            override fun outputConfigurations(): Collection<OutputConfiguration> =
                OutputConfiguration.createInstancesForMultiResolutionOutput(reader)
            override fun close() = reader.close()
        }
    }

    fun physicalTotalResult(result: TotalCaptureResult, physicalId: String): TotalCaptureResult? =
        result.physicalCameraTotalResults[physicalId]
}

