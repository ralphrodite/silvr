package app.silvr.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import app.silvr.camera.CameraUi
import app.silvr.camera.CaptureStackMode
import app.silvr.camera.FlashMode
import app.silvr.camera.StorageMonitor
import app.silvr.camera.TimerMode
import app.silvr.film.FilmFormat
import app.silvr.film.VideoAspect
import app.silvr.gl.LumaMeterMode
import app.silvr.gl.LumaStats
import app.silvr.settings.SilvrSettings
import app.silvr.ui.expressive.CountdownBadge
import app.silvr.ui.expressive.ExposureScale
import app.silvr.ui.expressive.SilvrHistogramSpark
import app.silvr.ui.expressive.StatusPill
import app.silvr.ui.expressive.StatusTone
import app.silvr.ui.expressive.ZoomStops
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

// The camera's pure helpers and the viewfinder (gestures, grid, focus, overlays). The deck, the
// floating controls and the controls sheet are in CameraDeck.kt (Silvr Expressive, phase 3).

/** The four ways the camera captures, as the Mode selector and Settings show them. */
internal enum class CaptureMode(val label: String) { Hdr("HDR"), Night("Night"), Raw("RAW"), Jpeg("JPEG") }

/** A scene condition's first word, as alerts show it: "NIGHT · LOW LIGHT" is "Night". */
internal fun conditionWord(conditionLabel: String): String =
    conditionLabel.substringBefore(" · ").substringBefore(" / ").trim().lowercase().replaceFirstChar { it.uppercase() }

/** Scene advisor one-liner on the camera screen: "Night: try Portra 800". */
internal fun adviceLine(conditionLabel: String, stockLabel: String): String =
    "${conditionWord(conditionLabel)}: try $stockLabel"

/** Advisor summary line in the film picker: "Night: Portra 800, Reala 500D". */
internal fun pickerAdviceLine(conditionLabel: String, stockLabels: List<String>): String =
    "${conditionWord(conditionLabel)}: ${stockLabels.take(2).joinToString(", ")}"

internal fun captureModeOf(settings: SilvrSettings): CaptureMode = when {
    !settings.raw -> CaptureMode.Jpeg
    !settings.hdr -> CaptureMode.Raw
    settings.captureStackMode == CaptureStackMode.NightStack -> CaptureMode.Night
    else -> CaptureMode.Hdr
}

/** Label on the mode pill, reflecting real fallback when HDR or RAW is unavailable. */
internal fun captureModeCapLabel(
    mode: CaptureMode,
    rawSupported: Boolean,
    cameraReady: Boolean,
    hdrSkipped: Boolean,
): String = when {
    cameraReady && !rawSupported && mode != CaptureMode.Jpeg -> "JPEG"
    hdrSkipped -> if (rawSupported) "1F RAW" else "1F"
    else -> mode.label
}

/** TalkBack description for the mode pill (keeps `^Capture mode: <label>` prefix for QA). */
internal fun captureModeCapDescription(
    mode: CaptureMode,
    rawSupported: Boolean,
    cameraReady: Boolean,
    hdrSkipped: Boolean,
    popoverOpen: Boolean,
): String {
    val action = if (popoverOpen) "Close" else "Change"
    return when {
        cameraReady && !rawSupported && mode != CaptureMode.Jpeg ->
            "Capture mode: ${mode.label}, JPEG fallback, no RAW on this camera. $action"
        hdrSkipped ->
            "Capture mode: ${mode.label}, 1-frame fallback. $action"
        else ->
            "Capture mode: ${mode.label}. $action"
    }
}

/** Status line under the mode selector when hardware limits override the selected mode. */
internal fun captureModePopoverNote(
    mode: CaptureMode,
    rawSupported: Boolean,
    cameraReady: Boolean,
    hdrSkipped: Boolean,
): String? = when {
    cameraReady && !rawSupported && mode != CaptureMode.Jpeg -> "RAW unavailable on this camera"
    hdrSkipped -> "1-frame fallback active"
    else -> null
}

/** Number of intermediate discrete steps on the EV slider for third-stop camera exposure intervals. */
internal fun evSliderSteps(evMin: Float, evMax: Float, evStep: Float): Int {
    val span = evMax - evMin
    if (span <= 0.01f) return 0
    val step = evThirdStep(evStep)
    return ((span / step).roundToInt() - 1).coerceAtLeast(0)
}

/** Snaps a slider EV [targetEv] cleanly to the nearest third-stop camera step within [evMin]..[evMax]. */
internal fun snapEvToCameraStep(targetEv: Float, evStep: Float, evMin: Float, evMax: Float): Float {
    val clamped = targetEv.coerceIn(evMin, evMax)
    val step = evThirdStep(evStep)
    if (step <= 0f) return clamped
    val snapped = ((clamped / step).roundToInt() * step).coerceIn(evMin, evMax)
    return if (abs(snapped) < 0.01f) 0f else snapped
}

/** These settings switched to [mode]. */
internal fun SilvrSettings.withCaptureMode(mode: CaptureMode): SilvrSettings = when (mode) {
    CaptureMode.Hdr -> copy(raw = true, hdr = true, captureStackMode = CaptureStackMode.AutoHdr)
    CaptureMode.Night -> copy(raw = true, hdr = true, captureStackMode = CaptureStackMode.NightStack)
    CaptureMode.Raw -> copy(raw = true, hdr = false)
    CaptureMode.Jpeg -> copy(raw = false, hdr = false)
}

/** Exposure step for EV controls: a third of a stop, made of whole camera steps. */
internal fun evThirdStep(cameraStep: Float): Float {
    if (cameraStep <= 0f) return 1f / 3f
    return cameraStep * ((1f / 3f) / cameraStep).roundToInt().coerceAtLeast(1)
}

/** WB presets: auto, tungsten, fluorescent, daylight, cloudy. */
internal val WB_PRESETS: List<Int?> = listOf(null, 3200, 4300, 5500, 6500)

internal fun nextWbPreset(kelvin: Int?): Int? {
    val at = WB_PRESETS.indexOf(kelvin)
    return if (at < 0) null else WB_PRESETS[(at + 1) % WB_PRESETS.size]
}

/** The first gesture hint leads with exposure: the camera has no EV button (the user, 2026-12-01). */
internal fun cameraGestureHintText(showHint: Boolean): String? =
    if (showHint) "Drag: exposure · Hold: RAW" else null

/** How long the exposure scale stays after the drag ends: as long as the gesture feedback pill. */
internal const val EV_SCALE_LINGER_MS = 1_200L

/** Handheld blur-risk threshold (1/30 s) where shutter speed highlights amber. */
internal const val SLOW_SHUTTER_THRESHOLD_NS = 33_333_333L

/** HDR and Night merge an aligned burst, so they warn a stop later: at 1/15 s (the user, 2026-12-01). */
internal const val SLOW_SHUTTER_BURST_THRESHOLD_NS = 66_666_667L

/** A slow reading must fall a third of a stop below the threshold to leave the slow zone. */
private const val SLOW_SHUTTER_EXIT_FACTOR = 0.7937f

/** How long the slow-shutter pill shows when the shutter turns slow; the mode pill keeps the speed after. */
internal const val SLOW_SHUTTER_NOTICE_MS = 3_000L

/** The slow-shutter pill shows at most this often, however often the light crosses the threshold. */
internal const val SLOW_SHUTTER_NOTICE_COOLDOWN_MS = 30_000L

/**
 * Where [mode] starts to blur handheld: 1/30 s for one frame (including when HDR or Night falls
 * back to a single frame), 1/15 s for an aligned HDR or Night burst.
 */
internal fun slowShutterThresholdNs(mode: CaptureMode, singleFrameFallback: Boolean = false): Long = when {
    singleFrameFallback -> SLOW_SHUTTER_THRESHOLD_NS
    mode == CaptureMode.Hdr || mode == CaptureMode.Night -> SLOW_SHUTTER_BURST_THRESHOLD_NS
    else -> SLOW_SHUTTER_THRESHOLD_NS
}

/**
 * Whether the metered shutter is in the slow zone: in at [thresholdNs], out only a third of a stop
 * faster, so a reading that hovers on the threshold doesn't flicker the warning.
 */
internal fun inSlowShutterZone(wasSlow: Boolean, exposureNs: Long, thresholdNs: Long): Boolean =
    exposureNs >= if (wasSlow) (thresholdNs * SLOW_SHUTTER_EXIT_FACTOR).toLong() else thresholdNs

/** Whether turning slow at [nowMs] shows the slow-shutter pill again, given when it last showed. */
internal fun slowShutterNoticeDue(nowMs: Long, lastShownMs: Long?): Boolean =
    lastShownMs == null || nowMs - lastShownMs >= SLOW_SHUTTER_NOTICE_COOLDOWN_MS

internal fun quickZoomStops(minZoom: Float, maxZoom: Float): List<Float> =
    zoomStops(minZoom, maxZoom).take(3)

internal fun activeZoomStopIndex(currentZoom: Float, stops: List<Float>): Int {
    if (stops.isEmpty()) return 0
    return stops.indices.minByOrNull { abs(currentZoom - stops[it]) } ?: 0
}

internal fun hasActiveDrawerOverrides(settings: SilvrSettings, cam: CameraUi): Boolean {
    val flashActive = cam.hasFlash && !cam.front && settings.flash != FlashMode.Off
    return flashActive ||
        settings.timerMode != TimerMode.Off ||
        settings.wbKelvin != null ||
        settings.lumaMeter != LumaMeterMode.Off ||
        settings.filmFormat != FilmFormat.Small ||
        abs(cam.ev) > 0.01f
}

internal fun oledFilmFormatTag(format: FilmFormat): String? = when (format) {
    FilmFormat.Small -> null
    FilmFormat.Cine16 -> "16mm"
    FilmFormat.HalfFrame -> "Half"
    FilmFormat.Medium -> "120"
    FilmFormat.Large -> "4×5"
}

internal fun oledFilmFormatDescription(format: FilmFormat): String? = when (format) {
    FilmFormat.Small -> null
    FilmFormat.Cine16 -> "Film format 16 millimetres"
    FilmFormat.HalfFrame -> "Film format half frame"
    FilmFormat.Medium -> "Film format 120 medium"
    FilmFormat.Large -> "Film format 4 by 5 large"
}

internal fun wbShortLabel(kelvin: Int?): String = when {
    kelvin == null -> "AWB"
    else -> {
        val tenths = (kelvin + 50) / 100
        if (tenths % 10 == 0) "${tenths / 10}K" else "${tenths / 10}.${tenths % 10}K"
    }
}

internal fun wbDescription(kelvin: Int?): String =
    kelvin?.let { "White balance $it Kelvin" } ?: "Auto white balance"

internal enum class CameraAlertKind {
    SaveFailed,
    StorageFull,
    VideoStartFailed,
    StorageCritical,
    StorageLow,
    Countdown,
    Bursting,
    Compare,
    StyleFlash,
    FlashBlocksHdr,
    TooDarkForHdr,
    TooDarkForNight,
    ShutterMeter,
    SlowShutter,
    EmptyRoll,
    GestureHint,
}

internal data class CameraAlert(
    val kind: CameraAlertKind,
    val message: String,
    val actionLabel: String? = null,
    val onClickLabel: String? = null,
    val isDanger: Boolean = false,
)

internal fun resolveCameraAlert(
    failedShotPresent: Boolean,
    countdownSeconds: Int,
    intervalActive: Boolean,
    intervalShotsDone: Int,
    bursting: Boolean,
    nightStack: Boolean,
    compare: Boolean,
    styleFlashLabel: String?,
    hdrSkipped: Boolean,
    flashOn: Boolean,
    camRaw: Boolean = true,
    frontCamera: Boolean = false,
    emptyRollNotice: Boolean,
    showGestureHint: Boolean,
    cameraReady: Boolean,
    /** The metered shutter for the brief slow-shutter pill as the shutter turns slow, else null. */
    slowShutter: String? = null,
    /**
     * Shutter priority's meter warning for its brief pill as the held speed leaves the meter's
     * reach ([shutterMeterWarning]), else null.
     */
    shutterMeter: String? = null,
    /** Video mode active: replaces still-only alerts with low-storage warnings. */
    videoMode: Boolean = false,
    /** True while recording/starting/stopping a clip; the top status pill owns storage escalation. */
    videoRecordingActive: Boolean = false,
    /** Remaining RAW video recording seconds when known, for low/critical/full storage alerts. */
    videoRemainingSeconds: Long? = null,
    /** True briefly when starting a clip record failed (e.g. I/O or full disk before recording). */
    videoStartFailed: Boolean = false,
): CameraAlert? {
    if (videoMode) {
        return when {
            compare -> CameraAlert(CameraAlertKind.Compare, "RAW · no film")
            !videoRecordingActive && videoRemainingSeconds != null && videoRemainingSeconds <= 0L -> CameraAlert(
                CameraAlertKind.StorageFull,
                "Not enough storage to record",
                isDanger = true,
            )
            !videoRecordingActive && videoStartFailed -> CameraAlert(
                CameraAlertKind.VideoStartFailed,
                "Couldn't start recording",
                isDanger = true,
            )
            !videoRecordingActive && videoRemainingSeconds != null &&
                videoRemainingSeconds < StorageMonitor.CRITICAL_REMAINING_SECONDS -> CameraAlert(
                CameraAlertKind.StorageCritical,
                "Low storage · ${formatRemainingTime(videoRemainingSeconds)}",
                isDanger = true,
            )
            !videoRecordingActive && videoRemainingSeconds != null &&
                videoRemainingSeconds < StorageMonitor.LOW_REMAINING_SECONDS -> CameraAlert(
                CameraAlertKind.StorageLow,
                "Low storage · ${formatRemainingTime(videoRemainingSeconds)}",
            )
            !videoRecordingActive && styleFlashLabel != null -> CameraAlert(CameraAlertKind.StyleFlash, styleFlashLabel)
            !videoRecordingActive && emptyRollNotice -> CameraAlert(CameraAlertKind.EmptyRoll, "No photos or clips yet")
            !videoRecordingActive && showGestureHint && cameraReady -> CameraAlert(
                CameraAlertKind.GestureHint,
                cameraGestureHintText(true)!!,
                actionLabel = "OK",
                onClickLabel = "Dismiss gesture hint",
            )
            else -> null
        }
    }
    return when {
        failedShotPresent -> CameraAlert(
            CameraAlertKind.SaveFailed,
            "Couldn't save",
            actionLabel = "Open",
            onClickLabel = "Open failed shot",
            isDanger = true,
        )
        countdownSeconds > 0 -> CameraAlert(
            CameraAlertKind.Countdown,
            if (intervalActive) "Interval ${intervalShotsDone + 1} · tap shutter to stop" else "Self-timer · tap shutter to stop",
        )
        bursting -> CameraAlert(
            CameraAlertKind.Bursting,
            if (nightStack) "Hold still · Night stack" else "Hold still · HDR burst",
        )
        compare -> CameraAlert(CameraAlertKind.Compare, "RAW · no film")
        styleFlashLabel != null -> CameraAlert(CameraAlertKind.StyleFlash, styleFlashLabel)
        hdrSkipped && flashOn -> CameraAlert(
            CameraAlertKind.FlashBlocksHdr,
            if (nightStack) "Flash blocks Night" else "Flash blocks HDR",
            actionLabel = "Flash off",
            onClickLabel = "Turn flash off",
        )
        hdrSkipped && !flashOn && !camRaw -> CameraAlert(
            CameraAlertKind.TooDarkForHdr,
            "1 frame · no RAW",
        )
        hdrSkipped && !flashOn && frontCamera -> CameraAlert(
            CameraAlertKind.TooDarkForHdr,
            "1 frame · front ISO limit",
            actionLabel = "RAW",
            onClickLabel = "Switch to single RAW",
        )
        hdrSkipped && !flashOn && !nightStack -> CameraAlert(
            CameraAlertKind.TooDarkForHdr,
            "1 frame · too dark for burst",
            actionLabel = "RAW",
            onClickLabel = "Switch to single RAW",
        )
        hdrSkipped && !flashOn && nightStack -> CameraAlert(
            CameraAlertKind.TooDarkForNight,
            "1 frame · too dark",
            actionLabel = "RAW",
            onClickLabel = "Switch to single RAW",
        )
        shutterMeter != null -> CameraAlert(CameraAlertKind.ShutterMeter, shutterMeter)
        slowShutter != null -> CameraAlert(CameraAlertKind.SlowShutter, "$slowShutter · hold steady")
        emptyRollNotice -> CameraAlert(CameraAlertKind.EmptyRoll, "No photos yet")
        showGestureHint && cameraReady -> CameraAlert(
            CameraAlertKind.GestureHint,
            cameraGestureHintText(true)!!,
            actionLabel = "OK",
            onClickLabel = "Dismiss gesture hint",
        )
        else -> null
    }
}

internal fun shouldCountDownGestureHint(alert: CameraAlert?): Boolean =
    alert?.kind == CameraAlertKind.GestureHint

/** Paints the neutral photo matte around the edge-to-edge viewfinder [window]. */
internal fun Modifier.viewfinderMatte(window: Rect): Modifier = drawWithCache {
    val hole = Path().apply { addRect(window) }
    onDrawBehind {
        clipPath(hole, clipOp = ClipOp.Difference) {
            drawRect(SilvrColors.photoMatte)
        }
    }
}

/** Sensor 4:3 frame aspect (`width / height`) in the portrait-locked viewfinder. */
internal const val SENSOR_PORTRAIT_ASPECT = 3f / 4f

/**
 * Whether [deviceRotationDegrees] holds the phone sideways (90° or 270°). Matches the orientation
 * `CameraController` passes to `VideoAspect.effectiveExifOrientation`, so the matte and the
 * recorded clip always agree.
 */
internal fun isPhoneSideways(deviceRotationDegrees: Int): Boolean {
    val normalized = ((deviceRotationDegrees % 360) + 360) % 360
    return normalized == 90 || normalized == 270
}

/**
 * Portrait-screen aspect (`width / height`) for video [aspect] at [deviceRotationDegrees]:
 * - `4:3` and `16:9` keep the same portrait band (`3:4` and `9:16`) whether held upright or
 *   sideways.
 * - `1.85:1` and `2.39:1` turn with the phone: horizontal band (`r`) held upright, vertical
 *   letterbox band (`1 / r`) down the screen when held sideways (90° or 270°).
 */
internal fun videoViewfinderAspect(aspect: VideoAspect, deviceRotationDegrees: Int): Float =
    if (aspect.landscapeOnly && !isPhoneSideways(deviceRotationDegrees)) {
        aspect.landscapeRatio
    } else {
        1f / aspect.landscapeRatio
    }

/** Fits the viewfinder of [aspect] inside [area] with [inset] padding on each edge. */
internal fun fitViewfinder(area: Rect, aspect: Float, inset: Float): Rect {
    val room = area.deflate(inset)
    if (room.width <= 0f || room.height <= 0f || aspect <= 0f) return Rect(room.center, room.center)
    var width = room.width
    var height = width / aspect
    if (height > room.height) {
        height = room.height
        width = height * aspect
    }
    val left = room.left + (room.width - width) / 2f
    val top = room.top + (room.height - height) / 2f
    return Rect(left, top, left + width, top + height)
}

/**
 * Fits video [aspect] inside the sensor's `4:3` portrait frame (`W × 4W/3`) within [area] at
 * [deviceRotationDegrees] (user decision, 2026-12-02):
 * - `4:3`: `W × 4W/3`, centred
 * - `16:9`: `0.75W × 4W/3`, centred
 * - `1.85:1` / `2.39:1` upright: `W × W/r`, centred
 * - `1.85:1` / `2.39:1` sideways (90° / 270°): `(4W/3)/r × 4W/3`, centred
 */
internal fun fitVideoViewfinder(area: Rect, aspect: VideoAspect, deviceRotationDegrees: Int): Rect {
    val sensor = fitViewfinder(area, SENSOR_PORTRAIT_ASPECT, 0f)
    return fitViewfinder(sensor, videoViewfinderAspect(aspect, deviceRotationDegrees), 0f)
}

/**
 * Interactive viewfinder surface: tap to focus, pinch to zoom, vertical drag for EV, 550 ms hold
 * to compare without film, plus clean overlays (live histogram, zoom pill, alert/advisor banner).
 */
@Composable
internal fun CameraViewfinder(
    frame: Rect,
    fw: Dp,
    fh: Dp,
    settings: SilvrSettings,
    cam: CameraUi,
    tiltFlow: kotlinx.coroutines.flow.StateFlow<Float?>,
    lumaStatsState: State<LumaStats?>,
    focusAt: Offset?,
    countdownSeconds: Int,
    bursting: Boolean,
    gestureFeedback: String?,
    alert: CameraAlert?,
    onAlertAction: (() -> Unit)?,
    adviceText: String?,
    onOpenFilm: () -> Unit,
    onDismissAdvice: () -> Unit,
    onZoom: (Float) -> Unit,
    blinkAlpha: () -> Float,
    onCompareChange: (Boolean) -> Unit,
    onTapFocus: (Offset, Float, Float) -> Unit,
    onPinchZoom: (Float) -> Unit,
    onStepEv: (Int) -> Unit,
    onFocusCenter: () -> Unit = {},
    onToggleCompare: () -> Unit = {},
    /** How far down the viewfinder's own overlays start, to clear the controls floating above. */
    topClearance: Dp = Space.x3,
    /** How far up the viewfinder's bottom overlays sit, to clear the film tray when it's open. */
    bottomClearance: Dp = Space.Zero,
    showZoom: Boolean = true,
    /** Zoom value rendered in the zoom pill (snapped to the tapped stop while animating). */
    displayZoom: Float = cam.zoom,
    /** Pinch-to-zoom enabled (false in video mode, where RAW capture stays locked to 1×). */
    pinchZoomEnabled: Boolean = true,
    /** Neutral caption shown at the bottom of the viewfinder (e.g. `"Preview · develops after"`). */
    caption: String? = null,
) {
    val haptics = LocalHaptics.current
    val compare by rememberUpdatedState(onCompareChange)
    val tapFocus by rememberUpdatedState(onTapFocus)
    val pinchZoom by rememberUpdatedState(onPinchZoom)
    val pinchEnabled by rememberUpdatedState(pinchZoomEnabled)
    val stepEv by rememberUpdatedState(onStepEv)
    val focusCenter by rememberUpdatedState(onFocusCenter)
    val toggleCompare by rememberUpdatedState(onToggleCompare)
    val stops = remember(cam.minZoom, cam.maxZoom) { quickZoomStops(cam.minZoom, cam.maxZoom) }

    // The exposure scale shows while the finger drags for exposure and lingers as long as the
    // gesture feedback does, so the two never show at once. On short horizontal letterbox strips
    // (upright 2.39:1) where the vertical scale won't fit, fall back to the top EV pill.
    val canFitExposureScale = fh >= SilvrSize.ExposureScaleHeight + Space.x12
    var evDragging by remember { mutableStateOf(false) }
    var evScaleVisible by remember { mutableStateOf(false) }
    LaunchedEffect(evDragging) {
        if (evDragging) {
            evScaleVisible = true
        } else {
            delay(EV_SCALE_LINGER_MS)
            evScaleVisible = false
        }
    }

    Box(
        Modifier
            .placeAt(frame.left, frame.top)
            .size(fw, fh)
            .clipToBounds(),
    ) {
        // Dedicated background gesture surface underneath viewfinder overlays so tapping ZoomStopPill,
        // CameraAlertPill, or CameraAdvisorPill never leaks into tap-to-focus / EV drag / compare.
        Box(
            Modifier
                .fillMaxSize()
                .semantics {
                    contentDescription = if (pinchZoomEnabled) {
                        "Viewfinder. Tap to focus, pinch to zoom, drag up or down for exposure, hold to see the image without film."
                    } else {
                        "Viewfinder. Tap to focus, drag up or down for exposure, hold to see the image without film."
                    }
                    customActions = listOf(
                        CustomAccessibilityAction("Focus center") { focusCenter(); true },
                        CustomAccessibilityAction("Brighter exposure") { stepEv(1); true },
                        CustomAccessibilityAction("Darker exposure") { stepEv(-1); true },
                        CustomAccessibilityAction("Toggle raw compare") { toggleCompare(); true },
                    )
                }
                .pointerInput(Unit) {
                    val stepPx = Space.x3.toPx()
                    val holdMs = 550L
                    val slop = viewConfiguration.touchSlop
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = true)
                        var lastUptime = down.uptimeMillis
                        val holdDeadline = lastUptime + holdMs
                        var travelX = 0f
                        var travelY = 0f
                        var mode = 0
                        var upConsumed = false
                        try {
                            while (true) {
                                val event = if (mode == 0) {
                                    val remaining = holdDeadline - lastUptime
                                    if (remaining <= 0L) {
                                        mode = 3
                                        compare(true)
                                        haptics?.selection()
                                        continue
                                    }
                                    withTimeoutOrNull(remaining) { awaitPointerEvent() }
                                        ?: run {
                                            mode = 3
                                            compare(true)
                                            haptics?.selection()
                                            continue
                                        }
                                } else {
                                    awaitPointerEvent()
                                }
                                event.changes.maxOfOrNull { it.uptimeMillis }?.let { lastUptime = it }
                                val fingers = event.changes.count { it.pressed }
                                val pan = event.calculatePan()
                                if (fingers >= 2) {
                                    if (mode == 3) compare(false)
                                    mode = 1
                                    if (pinchEnabled) {
                                        val zoom = event.calculateZoom()
                                        if (abs(zoom - 1f) > 0.002f) pinchZoom(zoom)
                                    }
                                    event.changes.forEach { it.consume() }
                                } else if (fingers == 0) {
                                    upConsumed = event.changes.any { it.isConsumed }
                                    break
                                } else if (mode == 0) {
                                    travelX += pan.x
                                    travelY += pan.y
                                    if (abs(travelX) > slop || abs(travelY) > slop) {
                                        mode = if (abs(travelX) > abs(travelY) * 1.8f) 4 else 2
                                        if (mode == 2) evDragging = true
                                        travelX = 0f
                                        travelY = 0f
                                    }
                                } else if (mode == 2) {
                                    travelY -= pan.y
                                    var steps = 0
                                    while (abs(travelY) >= stepPx) {
                                        val dir = if (travelY > 0) 1 else -1
                                        travelY -= dir * stepPx
                                        steps += dir
                                    }
                                    if (steps != 0) stepEv(steps)
                                    event.changes.forEach { it.consume() }
                                } else if (mode == 3 || mode == 4) {
                                    event.changes.forEach { it.consume() }
                                }
                            }
                        } finally {
                            if (mode == 3) compare(false)
                            evDragging = false
                        }
                        if (mode == 0 && !upConsumed && size.width > 0 && size.height > 0) {
                            tapFocus(down.position, down.position.x / size.width, down.position.y / size.height)
                        }
                    }
                },
        )
        if (settings.grid) {
            ThirdsGrid()
            if (countdownSeconds == 0 && focusAt == null) LevelLine(tiltFlow)
        }
        if (focusAt != null) {
            if (cam.front) ExposureRing(focusAt) else AfBrackets(focusAt)
        }

        // Live histogram, top-start under the floating controls (never masked by advice or alerts).
        val stats = lumaStatsState.value
        if (settings.lumaMeter.showGraph && stats != null && countdownSeconds == 0) {
            Surface(
                Modifier.align(Alignment.TopStart).padding(start = Space.x4, top = topClearance),
                shape = SilvrShape.Medium,
                color = Silvr.overlay,
            ) {
                SilvrHistogramSpark(
                    stats.bins,
                    Modifier.padding(horizontal = Space.x2, vertical = Space.x1).size(SilvrSize.HistogramWidth, SilvrSize.HistogramHeight),
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f),
                    trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f),
                )
            }
        }

        // Transient gesture feedback (zoom, EV, AF) under the floating controls. The burst's
        // "Hold still" lives in the controls' mode pill.
        val reducedMotion = rememberReducedMotion()
        val pillFade = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.fastEffectsSpec()
        val pillScale = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.fastSpatialSpec()
        var lastGestureFeedback by remember { mutableStateOf("") }
        if (gestureFeedback != null) lastGestureFeedback = gestureFeedback
        val showEvScale = evScaleVisible && canFitExposureScale && cam.evMax > cam.evMin + 0.01f
        AnimatedVisibility(
            visible = !bursting && countdownSeconds == 0 && gestureFeedback != null && !showEvScale,
            modifier = Modifier.align(Alignment.TopCenter).padding(top = topClearance),
            enter = if (reducedMotion) fadeIn(pillFade) else fadeIn(pillFade) + scaleIn(pillScale, initialScale = 0.92f),
            exit = if (reducedMotion) fadeOut(pillFade) else fadeOut(pillFade) + scaleOut(pillScale, targetScale = 0.92f),
        ) {
            StatusPill(
                gestureFeedback ?: lastGestureFeedback,
                tone = StatusTone.Neutral,
            )
        }

        // The exposure scale at the end edge while dragging for exposure (docs/plan-ui-rebuild-m3-expressive.md).
        AnimatedVisibility(
            visible = showEvScale,
            modifier = Modifier.align(Alignment.CenterEnd).padding(end = Space.x3),
            enter = fadeIn(pillFade),
            exit = fadeOut(pillFade),
        ) {
            ExposureScale(ev = cam.ev, min = cam.evMin, max = cam.evMax)
        }

        // The countdown numeral in its cookie.
        var lastCountdown by remember { mutableIntStateOf(0) }
        if (countdownSeconds > 0) lastCountdown = countdownSeconds
        AnimatedVisibility(
            visible = countdownSeconds > 0,
            modifier = Modifier.align(Alignment.Center),
            enter = if (reducedMotion) fadeIn(pillFade) else scaleIn(pillScale, initialScale = 0.84f) + fadeIn(pillFade),
            exit = if (reducedMotion) fadeOut(pillFade) else scaleOut(pillScale, targetScale = 0.84f) + fadeOut(pillFade),
        ) {
            CountdownBadge(if (countdownSeconds > 0) countdownSeconds else lastCountdown)
        }

        // Bottom-center viewfinder overlays: alert, advisor, or preview caption above Pixel Camera zoom bar
        val showAlert = alert != null && alert.kind != CameraAlertKind.Countdown && alert.kind != CameraAlertKind.Bursting
        val showAdvice = alert == null && adviceText != null && countdownSeconds == 0 && !bursting
        val showCaption = !showAlert && !showAdvice && caption != null && countdownSeconds == 0 && !bursting
        var lastAlert by remember { mutableStateOf(alert) }
        if (showAlert) lastAlert = alert
        var lastAdvice by remember { mutableStateOf("") }
        if (adviceText != null) lastAdvice = adviceText
        var lastCaption by remember { mutableStateOf("") }
        if (caption != null) lastCaption = caption
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(start = Space.x3, top = Space.x3, end = Space.x3, bottom = Space.x3 + bottomClearance),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Space.x2),
        ) {
            AnimatedVisibility(
                visible = showAlert,
                enter = if (reducedMotion) fadeIn(pillFade) else fadeIn(pillFade) + scaleIn(pillScale, initialScale = 0.92f),
                exit = if (reducedMotion) fadeOut(pillFade) else fadeOut(pillFade) + scaleOut(pillScale, targetScale = 0.92f),
            ) {
                val activeAlert = if (showAlert) alert else lastAlert
                if (activeAlert != null) CameraAlertPill(activeAlert, onAlertAction)
            }
            AnimatedVisibility(
                visible = showAdvice,
                enter = if (reducedMotion) fadeIn(pillFade) else fadeIn(pillFade) + scaleIn(pillScale, initialScale = 0.92f),
                exit = if (reducedMotion) fadeOut(pillFade) else fadeOut(pillFade) + scaleOut(pillScale, targetScale = 0.92f),
            ) {
                CameraAdvisorPill(adviceText ?: lastAdvice, onOpenFilm, onDismissAdvice)
            }
            AnimatedVisibility(
                visible = showCaption,
                enter = if (reducedMotion) fadeIn(pillFade) else fadeIn(pillFade) + scaleIn(pillScale, initialScale = 0.92f),
                exit = if (reducedMotion) fadeOut(pillFade) else fadeOut(pillFade) + scaleOut(pillScale, targetScale = 0.92f),
            ) {
                StatusPill(
                    caption ?: lastCaption,
                    tone = StatusTone.Neutral,
                )
            }

            AnimatedVisibility(
                visible = showZoom && stops.size > 1 && countdownSeconds == 0,
                enter = fadeIn(pillFade),
                exit = fadeOut(pillFade),
            ) {
                ZoomStops(
                    labels = zoomStopLabels(stops, displayZoom),
                    active = activeZoomStopIndex(displayZoom, stops),
                    onStop = { onZoom(stops[it]) },
                    modifier = Modifier.pointerInput(Unit) { detectTapGestures {} },
                )
            }
        }

        Box(Modifier.fillMaxSize().graphicsLayer { alpha = blinkAlpha() }.background(Color.Black))
    }
}

@Composable
private fun AfBrackets(at: Offset) {
    val shutterColor = Silvr.shutter
    Canvas(Modifier.fillMaxSize()) {
        val half = Space.x8.toPx()
        if (size.width <= 2f * half || size.height <= 2f * half) return@Canvas
        val arm = Space.x3.toPx()
        val stroke = Space.StateStroke.toPx() * 2f
        val haloStroke = stroke + Space.StateStroke.toPx() * 2f
        val haloColor = SilvrColors.scrim
        val color = shutterColor.copy(alpha = 0.92f)
        val l = (at.x - half).coerceIn(0f, size.width - 2 * half)
        val t = (at.y - half).coerceIn(0f, size.height - 2 * half)
        val r = l + 2 * half
        val b = t + 2 * half
        for ((cx, cy, dx, dy) in listOf(
            listOf(l, t, 1f, 1f), listOf(r, t, -1f, 1f), listOf(l, b, 1f, -1f), listOf(r, b, -1f, -1f),
        )) {
            drawLine(haloColor, Offset(cx, cy), Offset(cx + dx * arm, cy), haloStroke, cap = StrokeCap.Round)
            drawLine(haloColor, Offset(cx, cy), Offset(cx, cy + dy * arm), haloStroke, cap = StrokeCap.Round)
            drawLine(color, Offset(cx, cy), Offset(cx + dx * arm, cy), stroke, cap = StrokeCap.Round)
            drawLine(color, Offset(cx, cy), Offset(cx, cy + dy * arm), stroke, cap = StrokeCap.Round)
        }
    }
}

@Composable
private fun ExposureRing(at: Offset) {
    val shutterColor = Silvr.shutter
    Canvas(Modifier.fillMaxSize()) {
        val radius = Space.x6.toPx()
        if (size.width <= 2f * radius || size.height <= 2f * radius) return@Canvas
        val cx = at.x.coerceIn(radius, size.width - radius)
        val cy = at.y.coerceIn(radius, size.height - radius)
        val stroke = Space.StateStroke.toPx() * 2f
        val haloStroke = stroke + Space.StateStroke.toPx() * 2f
        drawCircle(SilvrColors.scrim, radius = radius, center = Offset(cx, cy), style = Stroke(width = haloStroke))
        drawCircle(shutterColor.copy(alpha = 0.92f), radius = radius, center = Offset(cx, cy), style = Stroke(width = stroke))
    }
}

/** Optical and digital zoom stops for the lens's real [minZoom]..[maxZoom] range. */
internal fun zoomStops(minZoom: Float, maxZoom: Float): List<Float> {
    val safeMin = minZoom.coerceAtLeast(0.1f)
    if (maxZoom < safeMin * 1.15f) return listOf(safeMin)
    return buildList {
        add(safeMin)
        for (step in listOf(1f, 2f, 3f, 5f, 10f)) {
            if (step >= last() * 1.2f && maxZoom >= step * 1.25f) add(step)
        }
        add(maxZoom)
    }
}

internal fun nextZoomStop(current: Float, minZoom: Float, maxZoom: Float, direction: Int): Float? {
    val stops = zoomStops(minZoom, maxZoom)
    val eps = 0.05f
    return when {
        direction < 0 -> stops.lastOrNull { it < current - eps }
        direction > 0 -> stops.firstOrNull { it > current + eps }
        else -> null
    }
}
