package app.silvr.ui

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.snap
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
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
import app.silvr.settings.Aspect
import app.silvr.settings.SilvrSettings
import app.silvr.ui.expressive.CaptureKind
import app.silvr.ui.expressive.CaptureSwitch
import app.silvr.ui.expressive.ChipChoice
import app.silvr.ui.expressive.ChoiceRow
import app.silvr.ui.expressive.ConnectedChoice
import app.silvr.ui.expressive.ExposureControl
import app.silvr.ui.expressive.FilmCardItem
import app.silvr.ui.expressive.FilmCarousel
import app.silvr.ui.expressive.FilmRollArt
import app.silvr.ui.expressive.FilmTriggerPill
import app.silvr.ui.expressive.LastShotButton
import app.silvr.ui.expressive.ModePill
import app.silvr.ui.expressive.OverlayIconButton
import app.silvr.ui.expressive.RoundIconButton
import app.silvr.ui.expressive.ShutterSeat
import app.silvr.ui.expressive.SilvrSheet
import app.silvr.ui.expressive.SilvrShutter
import app.silvr.ui.expressive.SilvrShutterState
import app.silvr.ui.expressive.StatusPill
import app.silvr.ui.expressive.StatusTone
import app.silvr.ui.expressive.SwitchRow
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
    videoRemainingSeconds: Long? = null,
) {
    val isVideo = captureKind == CaptureKind.Video
    val recordingActive = isVideo && videoRecording !is VideoRecordingState.Idle
    val mode = captureModeOf(settings)
    val modeLabel = captureModeCapLabel(mode, rawSupported = cam.raw, cameraReady = cam.ready, hdrSkipped = hdrSkipped)
    val fallback = hdrSkipped || (cam.ready && !cam.raw && mode != CaptureMode.Jpeg)
    val flashAvailable = !isVideo && cam.hasFlash && !cam.front
    val pillKind = when {
        recordingActive -> TopPillKind.Recording
        bursting -> TopPillKind.Burst
        else -> TopPillKind.Mode
    }
    val reducedMotion = rememberReducedMotion()
    val effectsSpec = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.fastEffectsSpec()
    val spatialSpec = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.fastSpatialSpec()
    val sizeSpec = if (reducedMotion) snap<IntSize>() else MaterialTheme.motionScheme.fastSpatialSpec()
    Row(
        modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(horizontal = Space.x4, vertical = Space.x2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(SilvrSize.TouchTarget), contentAlignment = Alignment.Center) {
            if (flashAvailable) {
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
            val activeRecordingPill: Triple<String, StatusTone, Boolean>? = when (val rec = videoRecording) {
                is VideoRecordingState.Recording -> Triple(
                    recordingPillLabel(rec.elapsedMs, rec.remainingSeconds),
                    recordingPillTone(rec.remainingSeconds),
                    false,
                )
                VideoRecordingState.Starting -> Triple("Starting…", StatusTone.Caution, true)
                VideoRecordingState.Stopping -> Triple("Saving clip…", StatusTone.Caution, false)
                VideoRecordingState.Idle -> null
            }
            // Hold the last recording label while AnimatedContent fades Recording back to Mode.
            val lastRecordingPill = remember { arrayOfNulls<Triple<String, StatusTone, Boolean>>(1) }
            if (activeRecordingPill != null) lastRecordingPill[0] = activeRecordingPill
            AnimatedContent(
                targetState = pillKind,
                transitionSpec = {
                    val enter = fadeIn(effectsSpec) + if (reducedMotion) fadeIn(snap()) else scaleIn(spatialSpec, initialScale = 0.92f)
                    val exit = fadeOut(effectsSpec) + if (reducedMotion) fadeOut(snap()) else scaleOut(spatialSpec, targetScale = 0.92f)
                    (enter togetherWith exit).using(SizeTransform(clip = false) { _, _ -> sizeSpec })
                },
                label = "modeStatusMorph",
            ) { kind ->
                when (kind) {
                    TopPillKind.Recording -> {
                        val pill = activeRecordingPill ?: lastRecordingPill[0]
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
                            // A held speed is already in the label; the amber slot then shows the meter's error.
                            caution = if (shutterNs != null) meterError?.let(::formatEv) else slowShutter,
                        )
                    }
                }
            }
        }
        Box(Modifier.size(SilvrSize.TouchTarget), contentAlignment = Alignment.Center) {
            androidx.compose.animation.AnimatedVisibility(
                visible = !recordingActive,
                enter = fadeIn(effectsSpec),
                exit = fadeOut(effectsSpec),
            ) {
                OverlayIconButton(Symbol.Settings, "Settings", onClick = onSettings, enabled = !bursting)
            }
        }
    }
}

/**
 * An alert over the bottom of the viewfinder: failures in crimson, fallbacks and warnings in amber.
 * TalkBack reads it when it appears or changes.
 */
@Composable
internal fun CameraAlertPill(alert: CameraAlert, onAction: (() -> Unit)?) {
    val haptics = LocalHaptics.current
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
        else -> Silvr.overlay
    }
    val ink = when {
        alert.isDanger -> SilvrColors.onErrorContainer
        warning -> SilvrColors.onLiveContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    Surface(
        modifier = Modifier
            .widthIn(max = SilvrSize.AlertMaxWidth)
            .heightIn(min = SilvrSize.ButtonHeightSmall)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .pointerInput(Unit) { detectTapGestures {} },
        shape = SilvrShape.Full,
        color = container,
        contentColor = ink,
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
                            else -> MaterialTheme.colorScheme.primary
                        },
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
    }
}

/** The film advisor's line over the viewfinder ("Night: try Portra 800"), with Film and dismiss. */
@Composable
internal fun CameraAdvisorPill(
    message: String,
    onOpenFilm: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHaptics.current
    Surface(
        modifier = modifier
            .widthIn(max = SilvrSize.AlertMaxWidth)
            .pointerInput(Unit) { detectTapGestures {} },
        shape = SilvrShape.Full,
        color = Silvr.overlay,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Row(
            Modifier.padding(start = Space.x3),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.x2),
        ) {
            Icon(
                painterResource(Symbol.Advice.res),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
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
                Text("Film", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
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
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(SilvrSize.IconSmall),
                )
            }
        }
    }
}

// ---- The deck ---------------------------------------------------------------------------------------

/**
 * The film carousel while [open]: a strip on the deck's surface that rises from the deck's top
 * edge over the bottom of the viewfinder, so opening it never resizes the picture. Place it with
 * its bottom on the deck's top. Touches in the strip never reach the viewfinder underneath (tap to
 * focus, drag for exposure). [onHeightChanged] reports the strip's full height in pixels, so the
 * viewfinder can lift its own bottom overlays above it.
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
                .background(MaterialTheme.colorScheme.surface)
                .pointerInput(Unit) { detectTapGestures {} }
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                .padding(top = Space.x2),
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
 * The deck under the viewfinder: a compact loaded-film trigger pill (opening the [FilmTray] above
 * the deck on tap, so the viewfinder stays uncluttered by default), then flip, the shutter on its
 * seat and the last shot with its develop ring, then the Photo | Video switch centred under the
 * shutter. While [recording], the deck collapses to a locked stock caption and the stop shutter
 * without changing height, so the viewfinder never resizes and nothing can switch stocks or
 * navigate away mid-clip.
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
    captureKind: CaptureKind = CaptureKind.Photo,
    onCaptureKind: (CaptureKind) -> Unit = {},
    recording: Boolean = false,
    developingProgress: Float? = null,
) {
    val loadedItem = films.firstOrNull { it.id == loadedFilm } ?: films.firstOrNull()
    val reducedMotion = rememberReducedMotion()
    val fadeSpec = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.fastEffectsSpec()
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
            if (canFlip && !recording) {
                RoundIconButton(
                    symbol = Symbol.CameraSwitch,
                    description = if (front) "Switch to the back camera" else "Switch to the front camera",
                    onClick = onFlip,
                    enabled = controlsEnabled,
                    modifier = Modifier.align(Alignment.CenterStart),
                )
            }
            androidx.compose.animation.AnimatedVisibility(
                visible = !recording,
                enter = fadeIn(fadeSpec),
                exit = fadeOut(fadeSpec),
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
            androidx.compose.animation.AnimatedVisibility(
                visible = !recording,
                enter = fadeIn(fadeSpec),
                exit = fadeOut(fadeSpec),
            ) {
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

// ---- Camera controls sheet --------------------------------------------------------------------------

/**
 * Camera controls, opened from the mode pill: the live readout in the header (the clean camera has
 * none of its own), then exposure first (slider and Reset; with no EV button it's the one control
 * the viewfinder's drag also sets), capture mode, shutter, film format, frame ratio, white balance,
 * self-timer, exposure meter and grid. Flash has its own button.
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
) {
    SilvrSheet(title = "Camera controls", onDismiss = onDismiss, note = cameraControlsReadout(exposureNs, filmIso)) {
        CameraControlsSheetContent(
            settings, cam, hdrSkipped, onMode, onShutter, onTimer, onIntervalSeconds, onIntervalShots,
            onWb, onMeter, onFilmFormat, onAspect, onGrid, onEv, onResetEv,
        )
    }
}

/** [CameraControlsSheet]'s rows, apart from the sheet so a preview can show them. */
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
) {
    val mode = captureModeOf(settings)
    val modeNote = captureModePopoverNote(mode, rawSupported = cam.raw, cameraReady = cam.ready, hdrSkipped = hdrSkipped)
    Column(
        modifier
            .fillMaxWidth()
            .heightIn(max = SilvrSize.SheetMaxHeight)
            .verticalScroll(rememberScrollState())
            .padding(bottom = Space.x4),
        verticalArrangement = Arrangement.spacedBy(Space.x5),
    ) {
        if (cam.evMax > cam.evMin + 0.01f) {
            ExposureControl(
                ev = cam.ev,
                min = cam.evMin,
                max = cam.evMax,
                step = evThirdStep(cam.evStep),
                onEv = onEv,
                onReset = onResetEv,
            )
        }
        ChoiceRow("Capture mode", note = modeNote ?: modeDescription(mode), noteIsLive = modeNote != null) {
            ConnectedChoice(CaptureMode.entries, mode, { it.label }, onMode, "Capture mode", dimmedSelected = modeNote != null)
        }
        // Shutter priority (docs/plan-film-exposure.md, section 2): twelve speeds scroll as
        // chips, like white balance (DESIGN.md:301), only those the camera can expose.
        ChoiceRow("Shutter", note = shutterRowNote(settings, cam)) {
            ChipChoice(
                ShutterPriority.available(cam.minExposureNs, cam.maxExposureNs),
                settings.shutterSpeed,
                { it.label },
                onShutter,
                "Shutter",
                optionDescription = { if (it == ShutterSpeed.Auto) "Shutter from the meter" else "Shutter ${shutterWithUnit(it.ns)}" },
            )
        }
        ChoiceRow("Film format") {
            ConnectedChoice(FilmFormat.entries, settings.filmFormat, { it.label }, onFilmFormat, "Film format")
        }
        ChoiceRow("Frame ratio") {
            ConnectedChoice(Aspect.entries, settings.aspect, { it.label }, onAspect, "Frame ratio")
        }
        ChoiceRow("White balance", note = if (settings.wbKelvin == null) "Lab, from the light" else null) {
            ChipChoice(WB_PRESETS, settings.wbKelvin, ::wbChipLabel, onWb, "White balance", optionDescription = ::wbDescription)
        }
        ChoiceRow("Self-timer") {
            ConnectedChoice(TimerMode.entries, settings.timerMode, ::timerLabel, onTimer, "Self-timer")
        }
        if (settings.timerMode == TimerMode.Interval) {
            ChoiceRow("Interval delay") {
                ChipChoice(CaptureSequencer.INTERVAL_SECOND_CHOICES, settings.intervalSeconds, { "$it s" }, onIntervalSeconds, "Interval delay")
            }
            ChoiceRow("Interval shots") {
                ChipChoice(
                    CaptureSequencer.INTERVAL_SHOT_CHOICES,
                    settings.intervalShots,
                    { CaptureSequencer.formatIntervalTarget(it) },
                    onIntervalShots,
                    "Interval shots",
                )
            }
        }
        ChoiceRow("Exposure meter") {
            ConnectedChoice(LumaMeterMode.entries, settings.lumaMeter, ::meterLabel, onMeter, "Exposure meter")
        }
        SwitchRow(
            title = "Grid and level",
            checked = settings.grid,
            onCheckedChange = onGrid,
            shape = SilvrShape.ListOnly,
            description = "Thirds guide and horizon level",
        )
    }
}

private fun modeDescription(mode: CaptureMode): String = when (mode) {
    CaptureMode.Hdr -> "RAW HDR burst"
    CaptureMode.Night -> "RAW night stack"
    CaptureMode.Raw -> "One RAW frame"
    CaptureMode.Jpeg -> "Camera JPEG"
}

/**
 * Video controls sheet, opened from the video mode pill (docs/plan-video-mode.md): header readout
 * with remaining recording capacity, then exposure, frame rate, frame size (Full disabled with
 * gates note), aspect, cinema gate, white balance, sound, exposure meter, and grid & level.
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
) {
    val readout = videoControlsReadout(exposureNs, filmIso, remainingSeconds)
    SilvrSheet(title = "Video controls", onDismiss = onDismiss, note = readout) {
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
        )
    }
}

/** Scrollable body of [VideoControlsSheet], factored out so host previews render every row inline. */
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
) {
    val soundOn = settings.videoSound && hasAudioPermission
    Column(
        modifier
            .fillMaxWidth()
            .heightIn(max = SilvrSize.SheetMaxHeight)
            .verticalScroll(rememberScrollState())
            .padding(bottom = Space.x4),
        verticalArrangement = Arrangement.spacedBy(Space.x5),
    ) {
        if (cam.evMax > cam.evMin + 0.01f) {
            ExposureControl(
                ev = cam.ev,
                min = cam.evMin,
                max = cam.evMax,
                step = evThirdStep(cam.evStep),
                onEv = onEv,
                onReset = onResetEv,
            )
        }
        ChoiceRow("Frame rate", note = "${settings.videoFps.fps} fps") {
            ConnectedChoice(
                options = VideoFps.entries,
                selected = settings.videoFps,
                label = { it.label },
                onSelect = onVideoFps,
                description = "Frame rate",
                optionDescription = { "${it.fps} frames per second" },
            )
        }
        ChoiceRow("Frame size", note = "${VideoFrameSize.Standard.width}×${VideoFrameSize.Standard.height}") {
            Column(verticalArrangement = Arrangement.spacedBy(Space.x2)) {
                ConnectedChoice(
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
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        ChoiceRow("Aspect", note = if (settings.videoAspect.landscapeOnly) "Landscape only" else "Follows phone") {
            ConnectedChoice(
                options = VideoAspect.entries,
                selected = settings.videoAspect,
                label = { it.label },
                onSelect = onVideoAspect,
                description = "Aspect",
            )
        }
        ChoiceRow("Gate") {
            ConnectedChoice(
                options = VideoGate.entries,
                selected = settings.videoGate,
                label = { it.label },
                onSelect = onVideoGate,
                description = "Gate",
            )
        }
        ChoiceRow("White balance", note = if (settings.videoWbKelvin == null) "Lab, from the light" else null) {
            ChipChoice(
                options = WB_PRESETS,
                selected = settings.videoWbKelvin,
                label = ::videoWbChipLabel,
                onSelect = onVideoWb,
                description = "White balance",
                optionDescription = ::wbDescription,
            )
        }
        SwitchRow(
            title = "Sound",
            checked = soundOn,
            onCheckedChange = onVideoSound,
            shape = SilvrShape.ListOnly,
            description = videoSoundDescription(
                soundEnabled = soundOn,
                hasAudioPermission = hasAudioPermission,
                audioDenied = audioDenied,
                audioBlocked = audioBlocked,
            ),
        )
        ChoiceRow("Exposure meter") {
            ConnectedChoice(
                options = LumaMeterMode.entries,
                selected = settings.lumaMeter,
                label = ::meterLabel,
                onSelect = onMeter,
                description = "Exposure meter",
            )
        }
        SwitchRow(
            title = "Grid and level",
            checked = settings.grid,
            onCheckedChange = onGrid,
            shape = SilvrShape.ListOnly,
            description = "Thirds guide and horizon level",
        )
    }
}
