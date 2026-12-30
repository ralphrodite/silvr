package app.silvr.ui

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.snap
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.mandatorySystemGestures
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import app.silvr.camera.CameraUi
import app.silvr.camera.CaptureSequencer
import app.silvr.camera.FlashMode
import app.silvr.camera.LongExposure
import app.silvr.camera.ShutterPriority
import app.silvr.camera.ShutterSpeed
import app.silvr.camera.StorageMonitor
import app.silvr.camera.TimerMode
import app.silvr.camera.VideoRecordingState
import app.silvr.film.FilmFormat
import app.silvr.film.FilmStock
import app.silvr.film.VideoAspect
import app.silvr.film.VideoFps
import app.silvr.film.VideoFrameSize
import app.silvr.film.VideoGate
import app.silvr.film.VideoStocks
import app.silvr.gl.LumaMeterMode
import app.silvr.glass.adaptiveGlass
import app.silvr.settings.Aspect
import app.silvr.settings.SilvrSettings
import app.silvr.ui.expressive.CaptureKind
import app.silvr.ui.expressive.CaptureSwitch
import app.silvr.ui.expressive.FilmCardItem
import app.silvr.ui.expressive.FilmCarousel
import app.silvr.ui.expressive.FilmRollArt
import app.silvr.ui.expressive.FilmTriggerPill
import app.silvr.ui.expressive.GlassControlSection
import app.silvr.ui.expressive.GlassFloatingSheet
import app.silvr.ui.expressive.GlassM3ChipChoice
import app.silvr.ui.expressive.GlassM3ExposureControl
import app.silvr.ui.expressive.GlassM3SegmentedChoice
import app.silvr.ui.expressive.GlassSwitchListItem
import app.silvr.ui.expressive.LastShotButton
import app.silvr.ui.expressive.ModePill
import app.silvr.ui.expressive.OverlayIconButton
import app.silvr.ui.expressive.RoundIconButton
import app.silvr.ui.expressive.ShutterSeat
import app.silvr.ui.expressive.SilvrShutter
import app.silvr.ui.expressive.SilvrShutterState
import app.silvr.ui.expressive.StatusPill
import app.silvr.ui.expressive.StatusTone
import app.silvr.ui.expressive.canister
import app.silvr.ui.expressive.carouselOrder

// The rebuilt camera (docs/plan-ui-rebuild-m3-expressive.md, phase 3): the controls floating over
// the viewfinder, the deck under it, and the camera controls sheet, built from ui/expressive/.

/** Whether RAW video capture mode is enabled in the Photo | Video [CaptureSwitch]. */
internal const val VIDEO_CAPTURE_AVAILABLE = true

// ---- Pure helpers (tested in CameraDeckTest) -------------------------------------------------------

/**
 * The mode pill's text: the capture mode that will run (with its fallback), plus the settings that
 * change what the next shot does and have no other place on the clean camera: a held shutter
 * speed, a shifted exposure, an armed self-timer and a fixed white balance. "HDR", "HDR · +0.7",
 * "HDR · 1/8", "1F RAW · 10 s", "RAW · 3.2K".
 */
internal fun modePillLabel(modeLabel: String, timer: TimerMode, wbKelvin: Int?, ev: Float = 0f, shutter: String? = null): String = buildList {
    add(modeLabel)
    if (shutter != null) add(shutter)
    if (abs(ev) > 0.01f) add(formatEv(ev))
    when (timer) {
        TimerMode.Off -> Unit
        TimerMode.ThreeSeconds -> add("3 s")
        TimerMode.TenSeconds -> add("10 s")
        TimerMode.Interval -> add("Interval")
    }
    if (wbKelvin != null) add(wbShortLabel(wbKelvin))
}.joinToString(" · ")

/** Whether the flash may fire on the next still: flash metering needs auto exposure. */
private fun flashMayFire(settings: SilvrSettings, cam: CameraUi): Boolean =
    cam.hasFlash && !cam.front && settings.flash != FlashMode.Off

/**
 * The exposure time shutter priority holds for the next still (docs/plan-film-exposure.md,
 * section 2), within the camera's range, or null: Auto, video mode, or a flash that may fire.
 */
internal fun activeShutterNs(settings: SilvrSettings, cam: CameraUi, isVideo: Boolean): Long? {
    val speed = settings.shutterSpeed
    if (speed == ShutterSpeed.Auto || isVideo || flashMayFire(settings, cam)) return null
    return ShutterPriority.timeFor(speed, cam.minExposureNs, cam.maxExposureNs)
}

/**
 * The Shutter row's note: how Auto sets the speed, why the chosen one isn't held, or how a slow
 * held speed is taken (docs/plan-handheld-long-exposure.md): "10 frames of 1/20 s" with RAW, "One
 * frame · hold steady" without (the camera's JPEGs can't be stacked).
 */
internal fun shutterRowNote(settings: SilvrSettings, cam: CameraUi): String? {
    val speed = settings.shutterSpeed
    if (speed == ShutterSpeed.Auto) return "From the meter"
    if (flashMayFire(settings, cam)) return "Auto with flash"
    val plan = LongExposure.plan(ShutterPriority.timeFor(speed, cam.minExposureNs, cam.maxExposureNs), cam.shortestRawFrameNs)
    return when {
        !plan.stacked -> null
        cam.raw -> "${plan.frames} frames of ${frameWithUnit(plan.frameNs)}"
        else -> "One frame · hold steady"
    }
}

/**
 * The length of each frame a held speed is taken as, for the meter: a handheld long exposure's
 * short frames with RAW bound, else the held speed itself.
 */
internal fun heldFrameNs(shutterNs: Long, cam: CameraUi): Long =
    if (cam.raw) LongExposure.plan(shutterNs, cam.shortestRawFrameNs).frameNs else shutterNs

/**
 * A long exposure's frame length as it is, not rounded to a marked speed as [formatShutter] does
 * (a 1/20 s frame isn't 1/15): "1/20 s", "1/16 s".
 */
private fun frameWithUnit(frameNs: Long): String =
    if (frameNs >= 750_000_000L) shutterWithUnit(frameNs) else "1/${kotlin.math.round(1e9 / frameNs).toLong()} s"

/** A speed for a sentence: "1/8 s", "1s". */
private fun shutterWithUnit(timeNs: Long): String = formatShutter(timeNs).let { if (it.endsWith("s")) it else "$it s" }

/**
 * Shutter priority's meter warning, when the camera's ISO range can't keep the meter's light at
 * the held speed and the film takes the difference: "Too bright for 1/30 s · +2.3",
 * "Too dark for 1/500 s · −1.7".
 */
internal fun shutterMeterWarning(timeNs: Long, errorEv: Float): String =
    "${if (errorEv > 0f) "Too bright" else "Too dark"} for ${shutterWithUnit(timeNs)} · ${formatEv(errorEv)}"

/** The mode pill's spoken words for the held speed and the meter's error, if any. */
internal fun shutterPriorityDescription(timeNs: Long?, meterError: Float?): String = buildString {
    if (timeNs == null) return@buildString
    append(". Shutter ${shutterWithUnit(timeNs)}")
    if (meterError != null) {
        val tenths = kotlin.math.round(abs(meterError) * 10f).toInt()
        append(", ${if (meterError > 0f) "over" else "under"} by ${tenths / 10}.${tenths % 10} stops")
    }
}

/** The flash button cycles Off, Auto, On. */
internal fun nextFlashMode(mode: FlashMode): FlashMode = when (mode) {
    FlashMode.Off -> FlashMode.Auto
    FlashMode.Auto -> FlashMode.On
    FlashMode.On -> FlashMode.Off
}

internal fun flashSymbol(mode: FlashMode): Symbol = when (mode) {
    FlashMode.Off -> Symbol.FlashOff
    FlashMode.Auto -> Symbol.FlashAuto
    FlashMode.On -> Symbol.FlashOn
}

internal fun flashDescription(mode: FlashMode): String = when (mode) {
    FlashMode.Off -> "Flash off. Tap for auto"
    FlashMode.Auto -> "Flash auto. Tap for on"
    FlashMode.On -> "Flash on. Tap for off"
}

/**
 * Video mode pill text: `"24 fps · Standard"`, plus non-default EV shift, locked Kelvin WB, and
 * remaining time only when under 2 minutes ([StorageMonitor.LOW_REMAINING_SECONDS]).
 */
internal fun videoModePillLabel(
    fps: VideoFps,
    frameSize: VideoFrameSize = VideoFrameSize.Standard,
    wbKelvin: Int? = null,
    ev: Float = 0f,
    remainingSeconds: Long? = null,
): String = buildList {
    add("${fps.fps} fps")
    add(frameSize.label)
    if (abs(ev) > 0.01f) add(formatEv(ev))
    if (wbKelvin != null) add(wbShortLabel(wbKelvin))
    videoModePillCaution(remainingSeconds)?.let(::add)
}.joinToString(" · ")

/** Caution suffix on the video [ModePill] when remaining storage drops under 2 minutes. */
internal fun videoModePillCaution(remainingSeconds: Long?): String? =
    remainingSeconds?.takeIf { it < StorageMonitor.LOW_REMAINING_SECONDS }?.let(::formatRemainingTime)

/** Recording status pill text: `"00:12 · 5 min left"`. */
internal fun recordingPillLabel(elapsedMs: Long, remainingSeconds: Long): String =
    "${formatRecordingDuration(elapsedMs)} · ${formatRemainingTime(remainingSeconds)}"

/**
 * Recording status pill semantic tone: amber ([StatusTone.Caution]) while healthy, escalating to
 * crimson ([StatusTone.Error]) under 1 minute ([StorageMonitor.CRITICAL_REMAINING_SECONDS]).
 */
internal fun recordingPillTone(remainingSeconds: Long): StatusTone =
    if (remainingSeconds < StorageMonitor.CRITICAL_REMAINING_SECONDS) StatusTone.Error else StatusTone.Caution

/**
 * Camera controls' header: the still's shutter speed and the loaded film's box speed, not the
 * sensor's gain, which the shot's Details still give (docs/plan-film-exposure.md, section 3):
 * `"1/60 · ISO 400"`.
 */
internal fun cameraControlsReadout(exposureNs: Long, filmIso: Int): String = buildList {
    add(formatShutter(exposureNs))
    if (filmIso > 0) add("ISO $filmIso")
}.joinToString(" · ")

/** Header readout in the video controls sheet, with the video stock's speed: `"1/60 · ISO 500 · 5 min left"`. */
internal fun videoControlsReadout(
    exposureNs: Long,
    filmIso: Int,
    remainingSeconds: Long?,
): String = buildList {
    add(cameraControlsReadout(exposureNs, filmIso))
    if (remainingSeconds != null) add(formatRemainingTime(remainingSeconds))
}.joinToString(" · ")

/** Helper note on the video Sound switch reflecting permission state. */
internal fun videoSoundDescription(
    soundEnabled: Boolean,
    hasAudioPermission: Boolean,
    audioDenied: Boolean,
    audioBlocked: Boolean,
): String = when {
    soundEnabled -> "Recorded with the clip"
    !hasAudioPermission && audioBlocked -> "Microphone access off in Settings — clips record silent"
    !hasAudioPermission && audioDenied -> "Microphone access denied — clips record silent"
    else -> "Clips record silent"
}

/**
 * Whole seconds of RAW video recording remaining at [fps] and [aspect] before free storage
 * ([availableBytes]) hits the dynamic reserve, accounting for [pendingMp4Bytes] of clips still
 * waiting to develop. Matches `CameraController.startVideoRecording`'s reserve math.
 */
internal fun estimateVideoRemainingSeconds(
    availableBytes: Long,
    aspect: VideoAspect,
    fps: VideoFps,
    includeAudio: Boolean,
    pendingMp4Bytes: Long = 0L,
    frameSize: VideoFrameSize = VideoFrameSize.Standard,
    sideways: Boolean = false,
): Long {
    val orientedW = if (sideways) frameSize.width else frameSize.height
    val orientedH = if (sideways) frameSize.height else frameSize.width
    val (outW, outH) = aspect.outputSize(orientedW, orientedH)
    val bitrateBps = VideoStocks.bitrateFor(outW, outH, fps.fps)
    val rawRate = StorageMonitor.bytesPerSecond(frameSize.width, frameSize.height, fps.fps, includeAudio)
    return StorageMonitor.remainingSeconds(
        availableBytes = availableBytes,
        rawBytesPerSec = rawRate,
        recordedMs = 0L,
        videoBitrateBps = bitrateBps,
        includeAudio = includeAudio,
        pendingMp4Bytes = pendingMp4Bytes,
    )
}

/** The shutter's state from the camera's: a capture in flight exposes; no camera, no shutter. */
internal fun cameraShutterPhase(
    ready: Boolean,
    rebinding: Boolean,
    busy: Boolean,
    countingDown: Boolean,
    videoRecording: VideoRecordingState = VideoRecordingState.Idle,
): SilvrShutterState = when {
    videoRecording is VideoRecordingState.Recording || videoRecording is VideoRecordingState.Starting ->
        SilvrShutterState.Recording
    videoRecording is VideoRecordingState.Stopping -> SilvrShutterState.Unavailable
    busy -> SilvrShutterState.Exposing
    !ready || rebinding -> SilvrShutterState.Unavailable
    countingDown -> SilvrShutterState.CountingDown
    else -> SilvrShutterState.Ready
}

/**
 * Zoom value shown in the zoom pill: locks onto [pendingStopTarget] while a discrete stop tap
 * animates so the pill never cycles through intermediate decimals (`1.2×..1.9×`), while manual
 * pinch zoom (`pendingStopTarget == null`) still shows live [actualZoom].
 */
internal fun displayedZoom(actualZoom: Float, pendingStopTarget: Float?): Float =
    pendingStopTarget ?: actualZoom

/** Zoom stop labels: ".6", "1×", "2", and the live zoom on the active stop when it's off a stop. */
internal fun zoomStopLabels(stops: List<Float>, currentZoom: Float): List<String> {
    val active = activeZoomStopIndex(currentZoom, stops)
    return stops.mapIndexed { index, stop ->
        val shown = if (index == active && abs(currentZoom - stop) > 0.15f) currentZoom else stop
        val text = formatZoom(shown)
        if (index == active) "$text×" else text
    }
}

/** The film carousel's cards: the loaded stock, the advisor's suggestion, then the catalogue. */
internal fun cameraFilmItems(stocks: List<FilmStock>, loaded: FilmStock, suggested: FilmStock?): List<FilmCardItem> {
    val byId = (stocks + loaded).associateBy { it.id }
    val order = carouselOrder(
        loaded = loaded.id,
        suggested = suggested?.id,
        recent = emptyList(),
        catalogue = listOf(loaded.id) + stocks.map { it.id },
    )
    return order.mapNotNull { id ->
        byId[id]?.let { stock ->
            FilmCardItem(
                id = stock.id,
                name = listOf(stock.brand, stock.label).filter { it.isNotEmpty() }.joinToString(" "),
                shortName = filmCardLabel(stock),
                canister = FilmPalette.forStock(stock).canister(),
            )
        }
    }
}

/** The self-timer's choices, worded the same in the camera controls and in Settings. */
internal fun timerLabel(mode: TimerMode): String = when (mode) {
    TimerMode.Off -> "Off"
    TimerMode.ThreeSeconds -> "3 s"
    TimerMode.TenSeconds -> "10 s"
    TimerMode.Interval -> "Interval"
}

/** The exposure meter's choices, worded the same in the camera controls and in Settings. */
internal fun meterLabel(mode: LumaMeterMode): String = when (mode) {
    LumaMeterMode.Off -> "Off"
    LumaMeterMode.Graph -> "Graph"
    LumaMeterMode.GraphAndZebra -> "Graph + zebra"
}

private fun wbChipLabel(kelvin: Int?): String = kelvin?.let { "$it K" } ?: "Auto"

private fun videoWbChipLabel(kelvin: Int?): String = kelvin?.let { "$it K" } ?: "Auto (Lab)"

private fun abs(x: Float): Float = kotlin.math.abs(x)

// ---- Over the viewfinder ---------------------------------------------------------------------------

private enum class TopPillKind { Mode, Burst, Recording }

/**
 * The row floating over the top of the viewfinder: flash (photo back camera only), the mode pill
 * or, during a burst / video recording, its status pill, and settings (hidden while recording).
 * [slowShutter] is the metered speed while it's slow enough to blur; the photo mode pill keeps it
 * in amber after the brief alert (the user, 2026-12-01). [shutterNs] is the speed shutter priority
 * holds, shown in the pill's label; [meterError] is how far its still lands off the meter while
 * the meter's warning is up, shown in amber in its place.
 */
@Composable
internal fun CameraTopControls(
    settings: SilvrSettings,
    cam: CameraUi,
    hdrSkipped: Boolean,
    bursting: Boolean,
    nightStack: Boolean,
    onFlash: () -> Unit,
    onMode: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
    slowShutter: String? = null,
    shutterNs: Long? = null,
    meterError: Float? = null,
    captureKind: CaptureKind = CaptureKind.Photo,
    videoRecording: VideoRecordingState = VideoRecordingState.Idle,
    videoRecordingFlow: kotlinx.coroutines.flow.StateFlow<VideoRecordingState>? = null,
    videoRemainingSeconds: Long? = null,
) {
    val activeRecording = videoRecordingFlow?.collectAsState()?.value ?: videoRecording
    val isVideo = captureKind == CaptureKind.Video
    val recordingActive = isVideo && activeRecording !is VideoRecordingState.Idle
    val mode = captureModeOf(settings)
    val modeLabel = captureModeCapLabel(mode, rawSupported = cam.raw, cameraReady = cam.ready, hdrSkipped = hdrSkipped)
    val fallback = hdrSkipped || (cam.ready && !cam.raw && mode != CaptureMode.Jpeg)
    val flashAvailable = !isVideo && cam.hasFlash && !cam.front
    val pillKind = when {
        recordingActive -> TopPillKind.Recording
        bursting -> TopPillKind.Burst
        else -> TopPillKind.Mode
    }
    Row(
        modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(horizontal = Space.x4, vertical = Space.x2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(SilvrSize.TouchTarget), contentAlignment = Alignment.Center) {
            app.silvr.ui.expressive.GlassReveal(visible = flashAvailable) {
                OverlayIconButton(
                    symbol = flashSymbol(settings.flash),
                    description = flashDescription(settings.flash),
                    onClick = onFlash,
                    enabled = !bursting,
                    active = settings.flash == FlashMode.On,
                )
            }
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            when (pillKind) {
                TopPillKind.Recording -> {
                    val pill = when (val rec = activeRecording) {
                        is VideoRecordingState.Recording -> Triple(
                            recordingPillLabel(rec.elapsedMs, rec.remainingSeconds),
                            recordingPillTone(rec.remainingSeconds),
                            false,
                        )
                        VideoRecordingState.Starting -> Triple("Starting…", StatusTone.Caution, true)
                        VideoRecordingState.Stopping -> Triple("Saving clip…", StatusTone.Caution, false)
                        VideoRecordingState.Idle -> null
                    }
                    if (pill != null) {
                        StatusPill(text = pill.first, tone = pill.second, announce = pill.third)
                    }
                }
                TopPillKind.Burst -> {
                    StatusPill(if (nightStack) "Hold still · Night" else "Hold still · HDR", symbol = Symbol.HoldStill, announce = true)
                }
                TopPillKind.Mode -> if (isVideo) {
                    val lowTime = videoModePillCaution(videoRemainingSeconds)
                    val criticalStorage = videoRemainingSeconds != null &&
                        videoRemainingSeconds < StorageMonitor.CRITICAL_REMAINING_SECONDS
                    val baseLabel = videoModePillLabel(
                        fps = settings.videoFps,
                        frameSize = VideoFrameSize.Standard,
                        wbKelvin = settings.videoWbKelvin,
                        ev = cam.ev,
                        remainingSeconds = null,
                    )
                    ModePill(
                        label = baseLabel,
                        description = buildString {
                            append("Video settings: ")
                            append(baseLabel)
                            if (lowTime != null) append(", $lowTime")
                            append(". Opens video controls")
                        },
                        onClick = onMode,
                        warning = criticalStorage,
                        caution = lowTime,
                    )
                } else {
                    ModePill(
                        label = modePillLabel(modeLabel, settings.timerMode, settings.wbKelvin, cam.ev, shutterNs?.let(::formatShutter)),
                        description = captureModeCapDescription(mode, cam.raw, cam.ready, hdrSkipped, popoverOpen = false) +
                            shutterPriorityDescription(shutterNs, meterError) +
                            (if (slowShutter != null && shutterNs == null) ". Slow shutter, $slowShutter, hold steady" else "") +
                            ". Opens camera controls",
                        onClick = onMode,
                        warning = fallback,
                        caution = if (shutterNs != null) meterError?.let(::formatEv) else slowShutter,
                    )
                }
            }
        }
        Box(Modifier.size(SilvrSize.TouchTarget), contentAlignment = Alignment.Center) {
            app.silvr.ui.expressive.GlassReveal(visible = !recordingActive) {
                OverlayIconButton(Symbol.Settings, "Settings", onClick = onSettings, enabled = !bursting)
            }
        }
    }
}

/**
 * Optical-glass alert pill over the bottom of the viewfinder: failures in crimson, fallbacks and
 * warnings in amber. TalkBack reads it when it appears or changes.
 */
@Composable
internal fun CameraAlertPill(alert: CameraAlert, onAction: (() -> Unit)?) {
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val warning = alert.kind in setOf(
        CameraAlertKind.FlashBlocksHdr,
        CameraAlertKind.TooDarkForHdr,
        CameraAlertKind.TooDarkForNight,
        CameraAlertKind.ShutterMeter,
        CameraAlertKind.SlowShutter,
        CameraAlertKind.StorageLow,
    )
    val tabular = alert.kind in setOf(
        CameraAlertKind.ShutterMeter,
        CameraAlertKind.SlowShutter,
        CameraAlertKind.StorageLow,
        CameraAlertKind.StorageCritical,
    )
    val container = when {
        alert.isDanger -> SilvrColors.errorContainer
        warning -> SilvrColors.liveContainer
        else -> scheme.surfaceContainerHigh
    }
    val ink = when {
        alert.isDanger -> SilvrColors.onErrorContainer
        warning -> SilvrColors.onLiveContainer
        else -> scheme.onSurface
    }
    val tintAlpha = if (alert.isDanger || warning) SilvrGlass.TintAlphaActive else SilvrGlass.TintAlphaViewfinder
    Box(
        modifier = Modifier
            .widthIn(max = SilvrSize.AlertMaxWidth)
            .heightIn(min = SilvrSize.ButtonHeightSmall)
            .adaptiveGlass(
                cornerRadius = SilvrGlass.CornerFull,
                tint = container.copy(alpha = tintAlpha),
                appearance = SilvrGlass.LiveAppearance,
            )
            .semantics { liveRegion = LiveRegionMode.Polite }
            .pointerInput(Unit) { detectTapGestures {} },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.padding(start = Space.x4, end = if (alert.actionLabel != null) Space.x1 else Space.x4),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.x2),
        ) {
            Text(
                alert.message,
                Modifier
                    .weight(1f, fill = false)
                    .padding(vertical = Space.x2),
                color = ink,
                style = if (tabular) Silvr.tabular.small else MaterialTheme.typography.labelMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (alert.actionLabel != null && onAction != null) {
                TextButton(
                    onClick = {
                        haptics?.selection()
                        onAction()
                    },
                    contentPadding = PaddingValues(horizontal = Space.x3),
                ) {
                    Text(
                        alert.actionLabel,
                        color = when {
                            alert.isDanger -> SilvrColors.error
                            warning -> SilvrColors.live
                            else -> scheme.primary
                        },
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
    }
}

/** The film advisor's optical-glass pill over the viewfinder ("Night: try Portra 800"). */
@Composable
internal fun CameraAdvisorPill(
    message: String,
    onOpenFilm: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier = modifier
            .widthIn(max = SilvrSize.AlertMaxWidth)
            .adaptiveGlass(
                cornerRadius = SilvrGlass.CornerFull,
                tint = scheme.surfaceContainerHigh.copy(alpha = SilvrGlass.TintAlphaViewfinder),
                appearance = SilvrGlass.LiveAppearance,
            )
            .pointerInput(Unit) { detectTapGestures {} },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.padding(start = Space.x3),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.x2),
        ) {
            Icon(
                painterResource(Symbol.Advice.res),
                contentDescription = null,
                tint = scheme.primary,
                modifier = Modifier.size(SilvrSize.IconSmall),
            )
            Text(
                message,
                Modifier
                    .weight(1f, fill = false)
                    .clickable(role = Role.Button, onClickLabel = "Open the films") {
                        haptics?.tick()
                        onOpenFilm()
                    }
                    .padding(vertical = Space.x2),
                color = scheme.onSurface,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            TextButton(
                onClick = {
                    haptics?.tick()
                    onOpenFilm()
                },
                contentPadding = PaddingValues(horizontal = Space.x2),
                modifier = Modifier.defaultMinSize(minHeight = SilvrSize.TouchTarget),
            ) {
                Text("Film", color = scheme.primary, style = MaterialTheme.typography.labelLarge)
            }
            val reducedMotion = rememberReducedMotion()
            IconButton(
                onClick = {
                    haptics?.tick()
                    onDismiss()
                },
                modifier = Modifier.semantics { contentDescription = "Dismiss film suggestion" },
                shapes = IconButtonDefaults.shapes(
                    shape = SilvrShape.Full,
                    pressedShape = if (reducedMotion) SilvrShape.Full else SilvrShape.Medium,
                ),
            ) {
                Icon(
                    painterResource(Symbol.Close.res),
                    contentDescription = null,
                    tint = scheme.onSurfaceVariant,
                    modifier = Modifier.size(SilvrSize.IconSmall),
                )
            }
        }
    }
}

// ---- The deck ---------------------------------------------------------------------------------------

/**
 * The film carousel while [open]: an optical frosted-glass shelf that rises from the deck's top
 * edge over the bottom of the viewfinder without resizing the picture. Scrolling cards inside remain
 * solid/matte for 60fps fluidity while the shelf container itself refracts the viewfinder.
 */
@Composable
internal fun FilmTray(
    open: Boolean,
    films: List<FilmCardItem>,
    loadedFilm: String,
    suggestedFilm: String?,
    enabled: Boolean,
    onLoadFilm: (String) -> Unit,
    onAllFilms: () -> Unit,
    modifier: Modifier = Modifier,
    onHeightChanged: (Int) -> Unit = {},
) {
    val reducedMotion = rememberReducedMotion()
    val sizeSpec = if (reducedMotion) snap<IntSize>() else MaterialTheme.motionScheme.defaultSpatialSpec()
    val fadeSpec = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.fastEffectsSpec()
    val scheme = MaterialTheme.colorScheme
    AnimatedVisibility(
        visible = open,
        modifier = modifier,
        enter = expandVertically(sizeSpec, expandFrom = Alignment.Bottom) + fadeIn(fadeSpec),
        exit = shrinkVertically(sizeSpec, shrinkTowards = Alignment.Bottom) + fadeOut(fadeSpec),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .onSizeChanged { onHeightChanged(it.height) }
                .background(scheme.surfaceContainerLow.copy(alpha = SilvrGlass.TintAlphaPanel), SilvrShape.SheetTop)
                .pointerInput(Unit) { detectTapGestures {} }
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                .padding(top = Space.x3, bottom = Space.x2),
        ) {
            FilmCarousel(
                items = films,
                loaded = loadedFilm,
                suggested = suggestedFilm,
                onLoad = onLoadFilm,
                onAllFilms = onAllFilms,
                enabled = enabled,
            )
        }
    }
}

/**
 * The deck under the viewfinder: a MaterialGlass [FilmTriggerPill] split button (leading toggles
 * [FilmTray], trailing opens All Films), then glass flip, the shutter on its specular seat and
 * the glass-ringed last shot, then the MaterialGlass Photo | Video [CaptureSwitch].
 */
@Composable
internal fun CameraDeck(
    films: List<FilmCardItem>,
    loadedFilm: String,
    suggestedFilm: String?,
    shutter: SilvrShutterState,
    canFlip: Boolean,
    front: Boolean,
    thumbnail: Bitmap?,
    developing: Int,
    controlsEnabled: Boolean,
    onShutter: () -> Unit,
    onFlip: () -> Unit,
    onLastShot: () -> Unit,
    onThumbPositioned: (Rect) -> Unit,
    modifier: Modifier = Modifier,
    filmTrayOpen: Boolean = false,
    onToggleFilmTray: () -> Unit = {},
    onAllFilms: (() -> Unit)? = null,
    captureKind: CaptureKind = CaptureKind.Photo,
    onCaptureKind: (CaptureKind) -> Unit = {},
    recording: Boolean = false,
    developingProgress: Float? = null,
) {
    val loadedItem = films.firstOrNull { it.id == loadedFilm } ?: films.firstOrNull()
    Column(
        modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .windowInsetsPadding(
                WindowInsets.navigationBars
                    .union(WindowInsets.mandatorySystemGestures)
                    .union(WindowInsets.displayCutout)
                    .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
            )
            .padding(top = Space.x2, bottom = Space.x3),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Space.x2),
    ) {
        Box(
            Modifier.heightIn(min = SilvrSize.TouchTarget),
            contentAlignment = Alignment.Center,
        ) {
            if (loadedItem != null) {
                if (recording) {
                    Row(
                        Modifier
                            .padding(horizontal = Space.x3, vertical = Space.x1)
                            .semantics(mergeDescendants = true) {
                                contentDescription = "Recording on ${loadedItem.name}"
                            },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.x2),
                    ) {
                        FilmRollArt(loadedItem.canister, Modifier.size(SilvrSize.IconSmall), fullBleed = true)
                        Text(
                            loadedItem.shortName.replace('\n', ' '),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    FilmTriggerPill(
                        loaded = loadedItem,
                        expanded = filmTrayOpen,
                        hasSuggestion = suggestedFilm != null && suggestedFilm != loadedFilm,
                        enabled = controlsEnabled,
                        onClick = onToggleFilmTray,
                        onAllFilms = onAllFilms,
                    )
                }
            }
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(SilvrSize.ShutterRow)
                .padding(horizontal = Space.x8),
            contentAlignment = Alignment.Center,
        ) {
            ShutterSeat()
            SilvrShutter(state = shutter, onPress = onShutter, kind = captureKind)
            app.silvr.ui.expressive.GlassReveal(
                visible = canFlip && !recording,
                modifier = Modifier.align(Alignment.CenterStart),
            ) {
                RoundIconButton(
                    symbol = Symbol.CameraSwitch,
                    description = if (front) "Switch to the back camera" else "Switch to the front camera",
                    onClick = onFlip,
                    enabled = controlsEnabled,
                )
            }
            app.silvr.ui.expressive.GlassReveal(
                visible = !recording,
                modifier = Modifier.align(Alignment.CenterEnd),
            ) {
                LastShotButton(
                    bitmap = thumbnail,
                    developing = developing,
                    progress = developingProgress,
                    onClick = onLastShot,
                    onPositioned = onThumbPositioned,
                )
            }
        }
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(min = SilvrSize.ButtonHeight),
            contentAlignment = Alignment.Center,
        ) {
            app.silvr.ui.expressive.GlassReveal(visible = !recording) {
                CaptureSwitch(
                    kind = captureKind,
                    onKind = onCaptureKind,
                    enabled = controlsEnabled,
                    videoEnabled = VIDEO_CAPTURE_AVAILABLE,
                )
            }
        }
    }
}

// ---- Camera controls sheet (G1: Floating Liquid-Glass Tabbed Sheet) ---------------------------------

private val PhotoControlTabs = listOf("Shoot", "Format", "Assist")
private val VideoControlTabs = listOf("Capture", "Gate", "Assist")

/**
 * Floating refractive MaterialGlass camera controls opened from the mode pill inside [CameraScreen]'s
 * [app.silvr.glass.GlassScope], keeping the live viewfinder visible and refracted beneath. Organised
 * into three built-in Compose M3 tabs (`Shoot`, `Format`, `Assist`).
 */
@Composable
internal fun CameraControlsSheet(
    settings: SilvrSettings,
    cam: CameraUi,
    hdrSkipped: Boolean,
    /** The next still's exposure time: the held speed, or the meter's. */
    exposureNs: Long,
    /** The loaded film's box speed. */
    filmIso: Int,
    onDismiss: () -> Unit,
    onMode: (CaptureMode) -> Unit,
    onShutter: (ShutterSpeed) -> Unit,
    onTimer: (TimerMode) -> Unit,
    onIntervalSeconds: (Int) -> Unit,
    onIntervalShots: (Int) -> Unit,
    onWb: (Int?) -> Unit,
    onMeter: (LumaMeterMode) -> Unit,
    onFilmFormat: (FilmFormat) -> Unit,
    onAspect: (Aspect) -> Unit,
    onGrid: (Boolean) -> Unit,
    onEv: (Float) -> Unit,
    onResetEv: () -> Unit,
    initialTab: Int = 0,
) {
    var selectedTab by remember { mutableIntStateOf(initialTab.coerceIn(0, PhotoControlTabs.lastIndex)) }
    GlassFloatingSheet(
        title = "Camera controls",
        onDismiss = onDismiss,
        note = cameraControlsReadout(exposureNs, filmIso),
        tabs = PhotoControlTabs,
        selectedTab = selectedTab,
        onSelectTab = { selectedTab = it },
    ) {
        CameraControlsSheetContent(
            settings = settings,
            cam = cam,
            hdrSkipped = hdrSkipped,
            onMode = onMode,
            onShutter = onShutter,
            onTimer = onTimer,
            onIntervalSeconds = onIntervalSeconds,
            onIntervalShots = onIntervalShots,
            onWb = onWb,
            onMeter = onMeter,
            onFilmFormat = onFilmFormat,
            onAspect = onAspect,
            onGrid = onGrid,
            onEv = onEv,
            onResetEv = onResetEv,
            selectedTab = selectedTab,
        )
    }
}

/** [CameraControlsSheet]'s active tab body, factored out so previews can render individual tabs. */
@Composable
internal fun CameraControlsSheetContent(
    settings: SilvrSettings,
    cam: CameraUi,
    hdrSkipped: Boolean,
    onMode: (CaptureMode) -> Unit,
    onShutter: (ShutterSpeed) -> Unit,
    onTimer: (TimerMode) -> Unit,
    onIntervalSeconds: (Int) -> Unit,
    onIntervalShots: (Int) -> Unit,
    onWb: (Int?) -> Unit,
    onMeter: (LumaMeterMode) -> Unit,
    onFilmFormat: (FilmFormat) -> Unit,
    onAspect: (Aspect) -> Unit,
    onGrid: (Boolean) -> Unit,
    onEv: (Float) -> Unit,
    onResetEv: () -> Unit,
    modifier: Modifier = Modifier,
    selectedTab: Int = 0,
) {
    val mode = captureModeOf(settings)
    val modeNote = captureModePopoverNote(mode, rawSupported = cam.raw, cameraReady = cam.ready, hdrSkipped = hdrSkipped)
    Column(
        modifier
            .fillMaxWidth()
            .heightIn(max = SilvrSize.SheetMaxHeight)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(Space.x4),
    ) {
        when (selectedTab) {
            0 -> {
                if (cam.evMax > cam.evMin + 0.01f) {
                    GlassM3ExposureControl(
                        ev = cam.ev,
                        min = cam.evMin,
                        max = cam.evMax,
                        step = evThirdStep(cam.evStep),
                        onEv = onEv,
                        onReset = onResetEv,
                    )
                }
                GlassControlSection(
                    title = "Capture mode",
                    note = modeNote ?: modeDescription(mode),
                    noteIsLive = modeNote != null,
                ) {
                    GlassM3SegmentedChoice(
                        options = CaptureMode.entries,
                        selected = mode,
                        label = { it.label },
                        onSelect = onMode,
                        description = "Capture mode",
                        dimmedSelected = modeNote != null,
                    )
                }
                // Shutter priority (docs/plan-film-exposure.md, section 2): twelve speeds scroll as
                // pill chips, only those the camera can expose.
                GlassControlSection(
                    title = "Shutter",
                    note = shutterRowNote(settings, cam),
                ) {
                    GlassM3ChipChoice(
                        options = ShutterPriority.available(cam.minExposureNs, cam.maxExposureNs),
                        selected = settings.shutterSpeed,
                        label = { it.label },
                        onSelect = onShutter,
                        description = "Shutter",
                        optionDescription = {
                            if (it == ShutterSpeed.Auto) "Shutter from the meter" else "Shutter ${shutterWithUnit(it.ns)}"
                        },
                    )
                }
            }
            1 -> {
                GlassControlSection(title = "Film format") {
                    GlassM3SegmentedChoice(
                        options = FilmFormat.entries,
                        selected = settings.filmFormat,
                        label = { it.label },
                        onSelect = onFilmFormat,
                        description = "Film format",
                    )
                }
                GlassControlSection(title = "Frame ratio") {
                    GlassM3SegmentedChoice(
                        options = Aspect.entries,
                        selected = settings.aspect,
                        label = { it.label },
                        onSelect = onAspect,
                        description = "Frame ratio",
                    )
                }
                GlassControlSection(
                    title = "White balance",
                    note = if (settings.wbKelvin == null) "Lab, from the light" else null,
                ) {
                    GlassM3ChipChoice(
                        options = WB_PRESETS,
                        selected = settings.wbKelvin,
                        label = ::wbChipLabel,
                        onSelect = onWb,
                        description = "White balance",
                        optionDescription = ::wbDescription,
                    )
                }
            }
            else -> {
                GlassControlSection(title = "Self-timer") {
                    GlassM3SegmentedChoice(
                        options = TimerMode.entries,
                        selected = settings.timerMode,
                        label = ::timerLabel,
                        onSelect = onTimer,
                        description = "Self-timer",
                    )
                }
                if (settings.timerMode == TimerMode.Interval) {
                    GlassControlSection(title = "Interval delay") {
                        GlassM3ChipChoice(
                            options = CaptureSequencer.INTERVAL_SECOND_CHOICES,
                            selected = settings.intervalSeconds,
                            label = { "$it s" },
                            onSelect = onIntervalSeconds,
                            description = "Interval delay",
                        )
                    }
                    GlassControlSection(title = "Interval shots") {
                        GlassM3ChipChoice(
                            options = CaptureSequencer.INTERVAL_SHOT_CHOICES,
                            selected = settings.intervalShots,
                            label = { CaptureSequencer.formatIntervalTarget(it) },
                            onSelect = onIntervalShots,
                            description = "Interval shots",
                        )
                    }
                }
                GlassControlSection(title = "Exposure meter") {
                    GlassM3SegmentedChoice(
                        options = LumaMeterMode.entries,
                        selected = settings.lumaMeter,
                        label = ::meterLabel,
                        onSelect = onMeter,
                        description = "Exposure meter",
                    )
                }
                GlassSwitchListItem(
                    title = "Grid and level",
                    checked = settings.grid,
                    onCheckedChange = onGrid,
                    description = "Thirds guide and horizon level",
                    leading = Symbol.GridOn,
                    framed = true,
                )
            }
        }
    }
}

private fun modeDescription(mode: CaptureMode): String = when (mode) {
    CaptureMode.Hdr -> "RAW HDR burst"
    CaptureMode.Night -> "RAW night stack"
    CaptureMode.Raw -> "One RAW frame"
    CaptureMode.Jpeg -> "Camera JPEG"
}

/**
 * Floating refractive MaterialGlass video controls opened from the video mode pill inside
 * [CameraScreen]'s [app.silvr.glass.GlassScope], organised into `Capture`, `Gate`, and `Assist`.
 */
@Composable
internal fun VideoControlsSheet(
    settings: SilvrSettings,
    cam: CameraUi,
    exposureNs: Long,
    /** The video stock's box speed. */
    filmIso: Int,
    remainingSeconds: Long?,
    hasAudioPermission: Boolean,
    audioDenied: Boolean,
    audioBlocked: Boolean,
    onDismiss: () -> Unit,
    onEv: (Float) -> Unit,
    onResetEv: () -> Unit,
    onVideoFps: (VideoFps) -> Unit,
    onVideoAspect: (VideoAspect) -> Unit,
    onVideoGate: (VideoGate) -> Unit,
    onVideoWb: (Int?) -> Unit,
    onVideoSound: (Boolean) -> Unit,
    onMeter: (LumaMeterMode) -> Unit,
    onGrid: (Boolean) -> Unit,
    initialTab: Int = 0,
) {
    var selectedTab by remember { mutableIntStateOf(initialTab.coerceIn(0, VideoControlTabs.lastIndex)) }
    val readout = videoControlsReadout(exposureNs, filmIso, remainingSeconds)
    GlassFloatingSheet(
        title = "Video controls",
        onDismiss = onDismiss,
        note = readout,
        tabs = VideoControlTabs,
        selectedTab = selectedTab,
        onSelectTab = { selectedTab = it },
    ) {
        VideoControlsSheetContent(
            settings = settings,
            cam = cam,
            hasAudioPermission = hasAudioPermission,
            audioDenied = audioDenied,
            audioBlocked = audioBlocked,
            onEv = onEv,
            onResetEv = onResetEv,
            onVideoFps = onVideoFps,
            onVideoAspect = onVideoAspect,
            onVideoGate = onVideoGate,
            onVideoWb = onVideoWb,
            onVideoSound = onVideoSound,
            onMeter = onMeter,
            onGrid = onGrid,
            selectedTab = selectedTab,
        )
    }
}

/** Active tab body of [VideoControlsSheet], factored out so previews render cleanly. */
@Composable
internal fun VideoControlsSheetContent(
    settings: SilvrSettings,
    cam: CameraUi,
    hasAudioPermission: Boolean,
    audioDenied: Boolean,
    audioBlocked: Boolean,
    onEv: (Float) -> Unit,
    onResetEv: () -> Unit,
    onVideoFps: (VideoFps) -> Unit,
    onVideoAspect: (VideoAspect) -> Unit,
    onVideoGate: (VideoGate) -> Unit,
    onVideoWb: (Int?) -> Unit,
    onVideoSound: (Boolean) -> Unit,
    onMeter: (LumaMeterMode) -> Unit,
    onGrid: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    selectedTab: Int = 0,
) {
    val soundOn = settings.videoSound && hasAudioPermission
    Column(
        modifier
            .fillMaxWidth()
            .heightIn(max = SilvrSize.SheetMaxHeight)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(Space.x4),
    ) {
        when (selectedTab) {
            0 -> {
                if (cam.evMax > cam.evMin + 0.01f) {
                    GlassM3ExposureControl(
                        ev = cam.ev,
                        min = cam.evMin,
                        max = cam.evMax,
                        step = evThirdStep(cam.evStep),
                        onEv = onEv,
                        onReset = onResetEv,
                    )
                }
                GlassControlSection(title = "Frame rate", note = "${settings.videoFps.fps} fps") {
                    GlassM3SegmentedChoice(
                        options = VideoFps.entries,
                        selected = settings.videoFps,
                        label = { it.label },
                        onSelect = onVideoFps,
                        description = "Frame rate",
                        optionDescription = { "${it.fps} frames per second" },
                    )
                }
                GlassControlSection(
                    title = "Frame size",
                    note = "${VideoFrameSize.Standard.width}×${VideoFrameSize.Standard.height}",
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(Space.x2)) {
                        GlassM3SegmentedChoice(
                            options = VideoFrameSize.entries,
                            selected = VideoFrameSize.Standard,
                            label = { it.label },
                            onSelect = {},
                            description = "Frame size",
                            enabled = { it.enabled },
                            optionDescription = { size ->
                                if (size.enabled) "${size.label}, ${size.width} by ${size.height}"
                                else "${size.label}, unavailable"
                            },
                        )
                        Text(
                            "Full (${VideoFrameSize.Full.width}×${VideoFrameSize.Full.height}) stays off until capture, FOV, and encoder checks pass.",
                            style = MaterialTheme.typography.bodySmall,
                            color = SilvrColors.onPhotoMatteVariant,
                        )
                    }
                }
            }
            1 -> {
                GlassControlSection(
                    title = "Aspect",
                    note = if (settings.videoAspect.landscapeOnly) "Landscape only" else "Follows phone",
                ) {
                    GlassM3SegmentedChoice(
                        options = VideoAspect.entries,
                        selected = settings.videoAspect,
                        label = { it.label },
                        onSelect = onVideoAspect,
                        description = "Aspect",
                    )
                }
                GlassControlSection(title = "Gate") {
                    GlassM3SegmentedChoice(
                        options = VideoGate.entries,
                        selected = settings.videoGate,
                        label = { it.label },
                        onSelect = onVideoGate,
                        description = "Gate",
                    )
                }
                GlassControlSection(
                    title = "White balance",
                    note = if (settings.videoWbKelvin == null) "Lab, from the light" else null,
                ) {
                    GlassM3ChipChoice(
                        options = WB_PRESETS,
                        selected = settings.videoWbKelvin,
                        label = ::videoWbChipLabel,
                        onSelect = onVideoWb,
                        description = "White balance",
                        optionDescription = ::wbDescription,
                    )
                }
            }
            else -> {
                GlassSwitchListItem(
                    title = "Sound",
                    checked = soundOn,
                    onCheckedChange = onVideoSound,
                    description = videoSoundDescription(
                        soundEnabled = soundOn,
                        hasAudioPermission = hasAudioPermission,
                        audioDenied = audioDenied,
                        audioBlocked = audioBlocked,
                    ),
                    leading = Symbol.Sound,
                    framed = true,
                )
                GlassControlSection(title = "Exposure meter") {
                    GlassM3SegmentedChoice(
                        options = LumaMeterMode.entries,
                        selected = settings.lumaMeter,
                        label = ::meterLabel,
                        onSelect = onMeter,
                        description = "Exposure meter",
                    )
                }
                GlassSwitchListItem(
                    title = "Grid and level",
                    checked = settings.grid,
                    onCheckedChange = onGrid,
                    description = "Thirds guide and horizon level",
                    leading = Symbol.GridOn,
                    framed = true,
                )
            }
        }
    }
}
