package app.silvr.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import app.silvr.camera.CameraUi
import app.silvr.camera.ShutterSpeed
import app.silvr.camera.TimerMode
import app.silvr.camera.VideoRecordingState
import app.silvr.film.VideoAspect
import app.silvr.film.VideoStocks
import app.silvr.settings.SilvrSettings
import app.silvr.ui.expressive.CaptureKind
import app.silvr.ui.expressive.FilmCardItem
import app.silvr.ui.expressive.SilvrShutterState
import app.silvr.ui.expressive.StatusPill
import app.silvr.ui.expressive.StatusTone
import app.silvr.ui.expressive.canister

// Host-side previews of the rebuilt camera (docs/plan-ui-rebuild-m3-expressive.md, phase 3). A flat
// stand-in fills the viewfinder; each film card draws a film roll in its stock's canister colours.

private val previewCam = CameraUi(
    ready = true,
    hasFrontAndBack = true,
    hasFlash = true,
    minZoom = 0.6f,
    maxZoom = 6f,
    zoom = 1f,
    raw = true,
)

private val previewFilmItems = listOf(
    Triple("kodak_portra_400", "Kodak Portra 400", "Portra 400"),
    Triple("cinestill_800t", "CineStill 800T", "CineStill\n800T"),
    Triple("kodak_ektachrome_100", "Kodak Ektachrome 100", "Ektachrome 100"),
    Triple("fujifilm_c200", "Fujifilm C200", "Fuji\nC200"),
    Triple("ilford_hp5_plus", "Ilford HP5 Plus", "HP5 Plus"),
    Triple("kodak_aerocolor_2460", "Kodak Aerocolor IV 2460", "Aerocolor IV"),
).map { (id, name, shortName) -> FilmCardItem(id, name, shortName, FilmPalette.forId(id).canister()) }

@Composable
private fun CameraPreviewFrame(
    settings: SilvrSettings,
    shutter: SilvrShutterState,
    developing: Int,
    stockId: String = "kodak_portra_400",
    hdrSkipped: Boolean = false,
    bursting: Boolean = false,
    filmTrayOpen: Boolean = false,
    shutterNs: Long? = null,
    meterError: Float? = null,
) {
    val orderedFilms = previewFilmItems.sortedBy { if (it.id == stockId) 0 else 1 }
    SilvrTheme(filmTheme = FilmPalette.forId(stockId)) {
        val scheme = MaterialTheme.colorScheme
        Box(Modifier.fillMaxSize().background(SilvrColors.photoMatte)) {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .aspectRatio(settings.aspect.portrait)
                            .background(scheme.onSurfaceVariant),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Viewfinder", color = scheme.surface, style = MaterialTheme.typography.titleMedium)
                    }
                    FilmTray(
                        open = filmTrayOpen,
                        films = orderedFilms,
                        loadedFilm = stockId,
                        suggestedFilm = if (stockId == "cinestill_800t") "kodak_portra_400" else "cinestill_800t",
                        enabled = !bursting,
                        onLoadFilm = {},
                        onAllFilms = {},
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
                CameraDeck(
                    films = orderedFilms,
                    loadedFilm = stockId,
                    suggestedFilm = if (stockId == "cinestill_800t") "kodak_portra_400" else "cinestill_800t",
                    shutter = shutter,
                    canFlip = true,
                    front = false,
                    thumbnail = null,
                    developing = developing,
                    controlsEnabled = !bursting,
                    onShutter = {},
                    onFlip = {},
                    onLastShot = {},
                    onThumbPositioned = {},
                    filmTrayOpen = filmTrayOpen,
                )
            }
            CameraTopControls(
                settings = settings,
                cam = previewCam,
                hdrSkipped = hdrSkipped,
                bursting = bursting,
                nightStack = false,
                onFlash = {},
                onMode = {},
                onSettings = {},
                modifier = Modifier.align(Alignment.TopCenter),
                shutterNs = shutterNs,
                meterError = meterError,
            )
        }
    }
}

@Preview(name = "Camera, ready (Portra 400)", widthDp = 412, heightDp = 904)
@Composable
fun CameraReadyPreview() {
    CameraPreviewFrame(SilvrSettings(), SilvrShutterState.Ready, developing = 0, stockId = "kodak_portra_400")
}

@Preview(name = "Camera, ready (Ektachrome 100)", widthDp = 412, heightDp = 904)
@Composable
fun CameraEktachromePreview() {
    CameraPreviewFrame(SilvrSettings(), SilvrShutterState.Ready, developing = 0, stockId = "kodak_ektachrome_100")
}

@Preview(name = "Camera, ready (Fuji C200)", widthDp = 412, heightDp = 904)
@Composable
fun CameraFujiC200Preview() {
    CameraPreviewFrame(SilvrSettings(), SilvrShutterState.Ready, developing = 0, stockId = "fujifilm_c200")
}

@Preview(name = "Camera, ready (HP5 Plus)", widthDp = 412, heightDp = 904)
@Composable
fun CameraHp5PlusPreview() {
    CameraPreviewFrame(SilvrSettings(), SilvrShutterState.Ready, developing = 0, stockId = "ilford_hp5_plus")
}

@Preview(name = "Camera, burst exposing, 2 developing, 10 s timer armed", widthDp = 412, heightDp = 904)
@Composable
fun CameraBurstPreview() {
    CameraPreviewFrame(
        SilvrSettings(timerMode = TimerMode.TenSeconds),
        SilvrShutterState.Exposing,
        developing = 2,
        bursting = true,
    )
}

@Preview(name = "Camera, film tray expanded (Portra 400)", widthDp = 412, heightDp = 904)
@Composable
fun CameraFilmTrayExpandedPreview() {
    CameraPreviewFrame(
        SilvrSettings(),
        SilvrShutterState.Ready,
        developing = 0,
        stockId = "kodak_portra_400",
        filmTrayOpen = true,
    )
}

@Preview(name = "Camera, HDR fell back (4:3)", widthDp = 412, heightDp = 904, fontScale = 1.3f)
@Composable
fun CameraFallbackPreview() {
    CameraPreviewFrame(
        SilvrSettings(aspect = app.silvr.settings.Aspect.entries.first { it.label == "4:3" }, timerMode = TimerMode.ThreeSeconds),
        SilvrShutterState.Ready,
        developing = 1,
        hdrSkipped = true,
    )
}

@Preview(name = "Camera, shutter priority 1/8, too dark", widthDp = 412, heightDp = 904)
@Preview(name = "Camera, shutter priority 1/8, too dark 1.3x", widthDp = 412, heightDp = 904, fontScale = 1.3f)
@Composable
fun CameraShutterPriorityPreview() {
    CameraPreviewFrame(
        SilvrSettings(shutterSpeed = ShutterSpeed.S8),
        SilvrShutterState.Ready,
        developing = 0,
        shutterNs = ShutterSpeed.S8.ns,
        meterError = -1.7f,
    )
}

@Preview(name = "Camera controls sheet, shutter 1/2 as 10 frames", widthDp = 412, heightDp = 904)
@Preview(name = "Camera controls sheet, shutter 1/2 as 10 frames, 1.3x", widthDp = 412, heightDp = 904, fontScale = 1.3f)
@Composable
fun CameraControlsSheetPreview() {
    // A handheld long exposure (docs/plan-handheld-long-exposure.md): the Shutter row says "10 frames of 1/20 s".
    val settings = SilvrSettings(shutterSpeed = ShutterSpeed.S2)
    val cam = previewCam.copy(minExposureNs = 14_000L, maxExposureNs = 1_000_000_000L, shortestRawFrameNs = 50_000_000L)
    SilvrTheme(filmTheme = FilmPalette.forId("kodak_portra_400")) {
        Box(
            Modifier
                .fillMaxSize()
                .background(SilvrColors.scrim),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = SilvrShape.SheetTop,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Space.x4, vertical = Space.x4),
                    verticalArrangement = Arrangement.spacedBy(Space.x4),
                ) {
                    Text("Camera controls", style = MaterialTheme.typography.titleLarge)
                    CameraControlsSheetContent(
                        settings = settings,
                        cam = cam,
                        hdrSkipped = false,
                        onMode = {},
                        onShutter = {},
                        onTimer = {},
                        onIntervalSeconds = {},
                        onIntervalShots = {},
                        onWb = {},
                        onMeter = {},
                        onFilmFormat = {},
                        onAspect = {},
                        onGrid = {},
                        onEv = {},
                        onResetEv = {},
                    )
                }
            }
        }
    }
}

private val previewCinemaFilmItems = listOf(
    Triple("kodak_vision3_500t", "Kodak Vision3 500T", "Vision3 500T"),
    Triple("kodak_vision3_250d", "Kodak Vision3 250D", "Vision3 250D"),
    Triple("kodak_vision3_50d", "Kodak Vision3 50D", "Vision3 50D"),
    Triple("kodak_vision3_200t", "Kodak Vision3 200T", "Vision3 200T"),
    Triple("cinestill_800t", "CineStill 800T", "CineStill\n800T"),
    Triple("kodak_doublex", "Kodak Double-X 5222", "Double-X 5222"),
).map { (id, name, shortName) -> FilmCardItem(id, name, shortName, FilmPalette.forId(id).canister()) }

@Composable
private fun CameraVideoPreviewFrame(
    settings: SilvrSettings,
    videoRecording: VideoRecordingState = VideoRecordingState.Idle,
    remainingSeconds: Long? = 300L,
    deviceRotation: Int = 0,
    stockId: String = VideoStocks.DEFAULT_STOCK_ID,
    developing: Int = 0,
    developingProgress: Float? = null,
    caption: String? = null,
    filmTrayOpen: Boolean = false,
) {
    val recording = videoRecording !is VideoRecordingState.Idle
    val shutter = cameraShutterPhase(
        ready = true,
        rebinding = false,
        busy = false,
        countingDown = false,
        videoRecording = videoRecording,
    )
    val orderedFilms = previewCinemaFilmItems.sortedBy { if (it.id == stockId) 0 else 1 }
    val density = LocalDensity.current
    SilvrTheme(filmTheme = FilmPalette.forId(stockId)) {
        val scheme = MaterialTheme.colorScheme
        Box(Modifier.fillMaxSize().background(SilvrColors.photoMatte)) {
            Column(Modifier.fillMaxSize()) {
                BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                    val area = Rect(0f, 0f, constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
                    val frame = fitVideoViewfinder(area, settings.videoAspect, deviceRotation)
                    Box(
                        Modifier
                            .placeAt(frame.left, frame.top)
                            .size(with(density) { frame.width.toDp() }, with(density) { frame.height.toDp() })
                            .background(scheme.onSurfaceVariant),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "${settings.videoAspect.label} viewfinder",
                            color = scheme.surface,
                            style = MaterialTheme.typography.titleMedium,
                        )
                        if (caption != null) {
                            StatusPill(
                                text = caption,
                                tone = StatusTone.Neutral,
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(bottom = Space.x3),
                            )
                        }
                    }
                    FilmTray(
                        open = filmTrayOpen && !recording,
                        films = orderedFilms,
                        loadedFilm = stockId,
                        suggestedFilm = if (stockId == "kodak_vision3_250d") "kodak_vision3_500t" else "kodak_vision3_250d",
                        enabled = !recording,
                        onLoadFilm = {},
                        onAllFilms = {},
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
                CameraDeck(
                    films = orderedFilms,
                    loadedFilm = stockId,
                    suggestedFilm = if (stockId == "kodak_vision3_250d") "kodak_vision3_500t" else "kodak_vision3_250d",
                    shutter = shutter,
                    canFlip = false,
                    front = false,
                    thumbnail = null,
                    developing = developing,
                    developingProgress = developingProgress,
                    controlsEnabled = !recording,
                    onShutter = {},
                    onFlip = {},
                    onLastShot = {},
                    onThumbPositioned = {},
                    filmTrayOpen = filmTrayOpen && !recording,
                    captureKind = CaptureKind.Video,
                    onCaptureKind = {},
                    recording = recording,
                )
            }
            CameraTopControls(
                settings = settings,
                cam = previewCam.copy(minZoom = 1f, maxZoom = 1f, zoom = 1f),
                hdrSkipped = false,
                bursting = false,
                nightStack = false,
                onFlash = {},
                onMode = {},
                onSettings = {},
                captureKind = CaptureKind.Video,
                videoRecording = videoRecording,
                videoRemainingSeconds = remainingSeconds,
                modifier = Modifier.align(Alignment.TopCenter),
            )
        }
    }
}

@Preview(name = "Camera, video ready (Vision3 500T)", widthDp = 412, heightDp = 904)
@Composable
fun CameraVideoReadyPreview() {
    CameraVideoPreviewFrame(
        settings = SilvrSettings(),
        developing = 1,
        developingProgress = 0.37f,
    )
}

@Preview(name = "Camera, video recording (Caution)", widthDp = 412, heightDp = 904)
@Composable
fun CameraVideoRecordingCautionPreview() {
    CameraVideoPreviewFrame(
        settings = SilvrSettings(),
        videoRecording = VideoRecordingState.Recording(
            shotId = "clip_preview",
            elapsedMs = 12_000L,
            framesWritten = 288,
            bytesWritten = 1_134_000_000L,
            remainingSeconds = 300L,
            lowStorage = false,
            criticalStorage = false,
            hasAudio = true,
            fps = 24,
        ),
        caption = "Preview · develops after",
    )
}

@Preview(name = "Camera, video recording (Error, < 1 min)", widthDp = 412, heightDp = 904)
@Composable
fun CameraVideoRecordingErrorPreview() {
    CameraVideoPreviewFrame(
        settings = SilvrSettings(),
        videoRecording = VideoRecordingState.Recording(
            shotId = "clip_low_storage",
            elapsedMs = 108_000L,
            framesWritten = 2_592,
            bytesWritten = 10_200_000_000L,
            remainingSeconds = 42L,
            lowStorage = true,
            criticalStorage = true,
            hasAudio = true,
            fps = 24,
        ),
    )
}

@Preview(name = "Camera, video sideways 2.39:1 matte", widthDp = 412, heightDp = 904)
@Composable
fun CameraVideoSidewaysScopePreview() {
    CameraVideoPreviewFrame(
        settings = SilvrSettings(videoAspect = VideoAspect.Scope239),
        deviceRotation = 90,
        remainingSeconds = 95L,
    )
}

@Preview(name = "Video controls sheet (Vision3 500T)", widthDp = 412, heightDp = 904)
@Preview(name = "Video controls sheet 1.3x", widthDp = 412, heightDp = 904, fontScale = 1.3f)
@Composable
fun VideoControlsSheetPreview() {
    SilvrTheme(filmTheme = FilmPalette.forId(VideoStocks.DEFAULT_STOCK_ID)) {
        Box(
            Modifier
                .fillMaxSize()
                .background(SilvrColors.scrim),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = SilvrShape.SheetTop,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Space.x4, vertical = Space.x4),
                    verticalArrangement = Arrangement.spacedBy(Space.x4),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Video controls",
                            style = MaterialTheme.typography.titleLarge,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            videoControlsReadout(exposureNs = 16_666_667L, filmIso = 500, remainingSeconds = 300L),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    VideoControlsSheetContent(
                        settings = SilvrSettings(videoAspect = VideoAspect.Scope239),
                        cam = previewCam.copy(minZoom = 1f, maxZoom = 1f, zoom = 1f, ev = 0.3f),
                        hasAudioPermission = true,
                        audioDenied = false,
                        audioBlocked = false,
                        onEv = {},
                        onResetEv = {},
                        onVideoFps = {},
                        onVideoAspect = {},
                        onVideoGate = {},
                        onVideoWb = {},
                        onVideoSound = {},
                        onMeter = {},
                        onGrid = {},
                    )
                }
            }
        }
    }
}
