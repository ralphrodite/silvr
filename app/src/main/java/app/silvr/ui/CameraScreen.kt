package app.silvr.ui

import android.annotation.SuppressLint
import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.silvr.camera.ViewfinderCast
import app.silvr.Services
import app.silvr.camera.CaptureSequencer
import app.silvr.camera.CaptureStackMode
import app.silvr.camera.FlashMode
import app.silvr.camera.ShutterPriority
import app.silvr.camera.StorageMonitor
import app.silvr.camera.TimerMode
import app.silvr.camera.VideoRecordingState
import app.silvr.capture.Photo
import app.silvr.capture.Roll
import app.silvr.capture.RollBrowser
import app.silvr.capture.Shot
import app.silvr.capture.ShotInfo
import app.silvr.capture.ShotScene
import app.silvr.film.Lut
import app.silvr.film.Recipe
import app.silvr.film.SceneAdvisorTracker
import app.silvr.film.SceneStockAdvisor
import app.silvr.film.StockAdvice
import app.silvr.film.VideoStocks
import app.silvr.film.WhiteBalance
import app.silvr.gl.DevelopSettings
import app.silvr.gl.LumaStats
import app.silvr.settings.ShutterVoice
import app.silvr.settings.SilvrSettings
import app.silvr.sound.ShutterClip
import app.silvr.sound.ShutterFeel
import app.silvr.sound.ShutterSequence
import app.silvr.sound.ShutterTiming
import app.silvr.sound.shutterKindFor
import app.silvr.ui.expressive.CaptureKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt

/** Opens a photo or clip in Google Photos' full viewer (share, edit, album, trash), or any viewer. */
fun openInPhotos(context: Context, uri: Uri, mimeType: String = "image/jpeg") {
    val attempts = listOf(
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, mimeType).setPackage(GOOGLE_PHOTOS),
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, mimeType),
    )
    for (intent in attempts) {
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            return
        } catch (_: ActivityNotFoundException) {
        }
    }
}

private const val GOOGLE_PHOTOS = "com.google.android.apps.photos"
private const val VIDEO_PERMS_PREFS = "silvr_video_perms"
private const val KEY_ASKED_VIDEO_ENTRY = "asked_video_entry"
private const val PREVIEW_CAPTION_DURATION_MS = 4_000L
private const val STORAGE_POLL_INTERVAL_MS = 5_000L

/**
 * Runtime permissions to request on the first switch to Video mode (docs/plan-video-mode.md):
 * on API 33+, `POST_NOTIFICATIONS` once, combined with `RECORD_AUDIO` when Sound is on and not yet
 * granted. Below API 33, requests `RECORD_AUDIO` once when Sound is on and not yet granted. Denying
 * either never blocks recording.
 */
// POST_NOTIFICATIONS is only added when sdkInt >= 33; lint can't see through the parameter.
@SuppressLint("InlinedApi")
internal fun videoEntryPermissionsToRequest(
    sdkInt: Int,
    alreadyAsked: Boolean,
    hasNotifications: Boolean,
    wantSound: Boolean,
    hasAudio: Boolean,
): List<String> {
    if (alreadyAsked) return emptyList()
    return buildList {
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU && !hasNotifications) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (wantSound && !hasAudio) {
            add(Manifest.permission.RECORD_AUDIO)
        }
    }
}

/** Newest roll item (photo or finished/developing/failed clip) for [LastShotButton]. */
internal fun latestRollShot(roll: Roll): Shot? =
    roll.shots().firstOrNull { shot ->
        val entry = RollBrowser.loadEntry(shot) ?: return@firstOrNull false
        entry.info.clip?.recording != true
    }

/** Where [LastShotButton]'s thumbnail image comes from for the newest photo or clip. */
internal enum class ThumbnailChoice {
    None,
    RollClipPoster,
    RollClipViewfinder,
    RollDevelopedUri,
    RollPhotoViewfinder,
    StoreMediaUri,
}

/** Picks the newest thumbnail source across the local roll (photos & clips) and MediaStore. */
internal fun chooseNewestThumbnailSource(
    rollTakenAt: Long?,
    rollIsClip: Boolean,
    rollHasPoster: Boolean,
    rollHasViewfinder: Boolean,
    rollHasDevelopedUri: Boolean,
    storeDateTaken: Long?,
): ThumbnailChoice {
    val useRoll = rollTakenAt != null && (storeDateTaken == null || rollTakenAt >= storeDateTaken)
    if (useRoll) {
        return if (rollIsClip) {
            when {
                rollHasPoster -> ThumbnailChoice.RollClipPoster
                rollHasViewfinder -> ThumbnailChoice.RollClipViewfinder
                rollHasDevelopedUri -> ThumbnailChoice.RollDevelopedUri
                storeDateTaken != null -> ThumbnailChoice.StoreMediaUri
                else -> ThumbnailChoice.None
            }
        } else {
            when {
                rollHasDevelopedUri -> ThumbnailChoice.RollDevelopedUri
                rollHasViewfinder -> ThumbnailChoice.RollPhotoViewfinder
                storeDateTaken != null -> ThumbnailChoice.StoreMediaUri
                else -> ThumbnailChoice.None
            }
        }
    }
    return if (storeDateTaken != null) ThumbnailChoice.StoreMediaUri else ThumbnailChoice.None
}

private fun decodeThumbFile(file: File, targetPx: Int = 192): Bitmap? {
    if (!file.isFile || file.length() == 0L) return null
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= targetPx) sample *= 2
        BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private enum class Sheet { None, Style }

@Composable
fun CameraScreen(
    s: Services,
    onEdit: (Shot) -> Unit,
    onSettings: () -> Unit,
    /** The front camera rather than the back; held by the caller so it outlasts this screen. */
    front: Boolean,
    onFrontChange: (Boolean) -> Unit,
    onThumbPositioned: (Rect) -> Unit = {},
    onRoll: (Shot) -> Unit = onEdit,
    onFullScreenOverlayChange: (Boolean) -> Unit = {},
    captureKind: CaptureKind = CaptureKind.Photo,
    onCaptureKind: (CaptureKind) -> Unit = {},
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val view = LocalView.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val activeTheme = Silvr.filmTheme
    val isVideo = captureKind == CaptureKind.Video

    val stored = s.settings.settings.collectAsState(initial = null)
    val loaded = stored.value != null
    val settings by remember { derivedStateOf { stored.value ?: SilvrSettings() } }
    val cam by s.camera.ui.collectAsState()
    val videoRecordingPhase by remember(s.camera) {
        s.camera.videoRecording
            .map { state ->
                when (state) {
                    VideoRecordingState.Idle -> 0
                    VideoRecordingState.Starting -> 1
                    is VideoRecordingState.Recording -> 2
                    VideoRecordingState.Stopping -> 3
                }
            }
            .distinctUntilChanged()
    }.collectAsState(initial = 0)
    val isVideoRecording = videoRecordingPhase != 0
    val photoPending by s.developer.pending.collectAsState()
    val clipPending by s.clipQueue.pending.collectAsState()
    val clipProgress by s.clipQueue.progress.collectAsState()
    val pending = photoPending + clipPending
    val developingProgress = if (photoPending == 0 && clipPending > 0 && clipProgress.total > 0) {
        clipProgress.done.toFloat() / clipProgress.total.toFloat()
    } else {
        null
    }
    val deviceRotation by s.deviceRotation.collectAsState()
    val quality by s.quality.collectAsState()
    val stocks by s.stocks.collectAsState()

    val videoPermsPrefs = remember(context) { context.getSharedPreferences(VIDEO_PERMS_PREFS, Context.MODE_PRIVATE) }
    fun hasPermission(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    var hasAudioPermission by remember { mutableStateOf(hasPermission(Manifest.permission.RECORD_AUDIO)) }
    var audioDenied by remember { mutableStateOf(false) }
    var audioBlocked by remember { mutableStateOf(false) }
    var askedVideoPerms by remember { mutableStateOf(videoPermsPrefs.getBoolean(KEY_ASKED_VIDEO_ENTRY, false)) }
    var recordedRotation by remember { mutableStateOf<Int?>(null) }
    var startingRecord by remember { mutableStateOf(false) }
    var videoRemainingSeconds by remember { mutableStateOf<Long?>(null) }
    var videoStartFailed by remember { mutableStateOf(false) }
    var storageRefreshTick by remember { mutableIntStateOf(0) }
    var showPreviewCaption by remember { mutableStateOf(false) }
    LaunchedEffect(videoStartFailed) {
        if (videoStartFailed) {
            delay(3000L)
            videoStartFailed = false
        }
    }

    var sheet by remember { mutableStateOf(Sheet.None) }
    LaunchedEffect(sheet) { onFullScreenOverlayChange(sheet != Sheet.None) }
    var controlsOpen by remember { mutableStateOf(false) }
    var filmTrayOpen by remember { mutableStateOf(false) }
    BackHandler(enabled = filmTrayOpen) { filmTrayOpen = false }
    var filmTrayHeightPx by remember { mutableIntStateOf(0) }
    var emptyRollNotice by remember { mutableStateOf(false) }
    var dismissedAdviceKey by remember { mutableStateOf<String?>(null) }
    var gestureFeedback by remember { mutableStateOf<String?>(null) }
    var gestureFeedbackKey by remember { mutableIntStateOf(0) }
    LaunchedEffect(gestureFeedbackKey) {
        if (gestureFeedbackKey == 0) return@LaunchedEffect
        delay(1200L)
        gestureFeedback = null
    }
    var compare by remember { mutableStateOf(false) }
    var focusAt by remember { mutableStateOf<Offset?>(null) }
    var tapFocusAt by remember { mutableStateOf<Offset?>(null) }
    var focusKey by remember { mutableIntStateOf(0) }
    var exposureKey by remember { mutableIntStateOf(0) }
    var adjusting by remember { mutableStateOf(false) }
    var thumbnail by remember { mutableStateOf<Bitmap?>(null) }
    var shotKey by remember { mutableIntStateOf(0) }
    var textureView by remember { mutableStateOf<TextureView?>(null) }
    var viewfinderRect by remember { mutableStateOf<Rect?>(null) }
    val zoomAnimation = remember { Animatable(1f) }
    var zoomStopTarget by remember { mutableStateOf<Float?>(null) }
    var zoomJob by remember { mutableStateOf<Job?>(null) }
    val reducedMotion = rememberReducedMotion()
    val zoomSpatialSpec = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.defaultSpatialSpec()
    val blinkEffectsSpec = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.fastEffectsSpec()
    var styleFlash by remember { mutableIntStateOf(0) }
    var showStyleName by remember { mutableStateOf(false) }
    LaunchedEffect(styleFlash) {
        if (styleFlash == 0) return@LaunchedEffect
        showStyleName = true
        delay(1800)
        showStyleName = false
    }
    var lastMedia by remember { mutableStateOf<Photo?>(null) }
    var bursting by remember { mutableStateOf(false) }
    var capturing by remember { mutableStateOf(false) }
    var evRestored by remember { mutableStateOf(false) }
    var countdownSeconds by remember { mutableIntStateOf(0) }
    var intervalShotsDone by remember { mutableIntStateOf(0) }
    var intervalActive by remember { mutableStateOf(false) }
    var timerJob by remember { mutableStateOf<Job?>(null) }
    /** The last shot's film wind, still to play or playing; the next shot cuts it short. */
    var windJob by remember { mutableStateOf<Job?>(null) }
    val lumaStatsState = remember { mutableStateOf<LumaStats?>(null) }
    val advisorTracker = remember { SceneAdvisorTracker(clockMs = { android.os.SystemClock.elapsedRealtime() }) }
    val stockAdviceState = remember { mutableStateOf<StockAdvice?>(null) }
    var failedShot by remember { mutableStateOf<Shot?>(null) }
    var rootCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var windowArea by remember { mutableStateOf<Rect?>(null) }
    var topControlsBottomPx by remember { mutableFloatStateOf(0f) }
    val blink = remember { Animatable(0f) }
    var showGestureHint by remember { mutableStateOf(true) }
    LaunchedEffect(emptyRollNotice) {
        if (emptyRollNotice) {
            delay(2000L)
            emptyRollNotice = false
        }
    }

    val stock = if (isVideo) {
        val videoId = settings.videoStockId ?: VideoStocks.DEFAULT_STOCK_ID
        stocks.firstOrNull { it.id == videoId }
            ?: stocks.firstOrNull { it.id == VideoStocks.DEFAULT_STOCK_ID }
            ?: s.defaultStock
    } else {
        stocks.firstOrNull { it.id == settings.stockId } ?: s.defaultStock
    }

    var lut by remember { mutableStateOf<Lut?>(null) }
    LaunchedEffect(stock.id, loaded) {
        if (!loaded) return@LaunchedEffect
        val cached = withContext(Dispatchers.IO) { runCatching { s.luts.cachedNegs(stock) }.getOrNull() }
        if (cached != null) {
            lut = cached
            return@LaunchedEffect
        }
        withContext(Dispatchers.IO) { runCatching { s.luts.baked(stock) }.getOrNull() }?.let { lut = it }
        withContext(Dispatchers.IO) { runCatching { s.luts.negs(stock) }.getOrNull() }?.let { lut = it }
    }
    LaunchedEffect(stocks) {
        delay(10_000)
        withContext(Dispatchers.IO) {
            for (st in stocks) {
                if (!isActive) break
                runCatching { s.luts.ensureExported(st) }
                delay(150)
            }
        }
    }

    val develop = DevelopSettings(
        // Plus compensation on a RAW still reaches the film, not the sensor (ExposureSplit):
        // the viewfinder shows it the way the develop will.
        if (isVideo) 0f else cam.filmEv,
        1f,
        1f,
        filmFormatMm = if (isVideo) settings.videoGate.mm else settings.filmFormat.mm,
    )
    val activeWbKelvin = if (isVideo) settings.videoWbKelvin else settings.wbKelvin
    LaunchedEffect(isVideo, settings.flash) { s.camera.flash = if (isVideo) FlashMode.Off else settings.flash }
    // Shutter priority (docs/plan-film-exposure.md): stills without the flash, within the camera's range.
    val shutterNs = activeShutterNs(settings, cam, isVideo)
    LaunchedEffect(shutterNs) { s.camera.shutterPriorityNs = shutterNs }
    LaunchedEffect(activeWbKelvin) { s.camera.setWhiteBalance(activeWbKelvin) }
    // The viewfinder previews the cast Lab white balance leaves on this stock.
    LaunchedEffect(stock.id) {
        s.camera.viewfinderCast = if (stock.reversal || stock.bw) ViewfinderCast.FilmBalance else ViewfinderCast.Negative
    }

    fun update(transform: (SilvrSettings) -> SilvrSettings) {
        scope.launch { s.settings.update(transform) }
    }

    val current by rememberUpdatedState(settings)
    val currentCam by rememberUpdatedState(cam)
    val currentStock by rememberUpdatedState(stock)
    val currentStocks by rememberUpdatedState(stocks)
    val currentIsVideo by rememberUpdatedState(isVideo)
    val currentVideoRemainingSeconds by rememberUpdatedState(videoRemainingSeconds)

    val entryPermissionsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val audioGranted = results[Manifest.permission.RECORD_AUDIO]
            ?: hasPermission(Manifest.permission.RECORD_AUDIO)
        hasAudioPermission = audioGranted
        if (Manifest.permission.RECORD_AUDIO in results && !audioGranted) {
            audioDenied = true
            val canAskAgain = context.findActivity()
                ?.let { ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.RECORD_AUDIO) }
                ?: true
            audioBlocked = !canAskAgain
            update { it.copy(videoSound = false) }
        } else if (audioGranted) {
            audioDenied = false
            audioBlocked = false
        }
    }
    val audioPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasAudioPermission = granted
        if (granted) {
            audioDenied = false
            audioBlocked = false
            update { it.copy(videoSound = true) }
        } else {
            audioDenied = true
            val canAskAgain = context.findActivity()
                ?.let { ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.RECORD_AUDIO) }
                ?: true
            audioBlocked = !canAskAgain
            update { it.copy(videoSound = false) }
        }
    }

    // Request POST_NOTIFICATIONS (API 33+) and RECORD_AUDIO (if Sound is on) once on first Video entry.
    LaunchedEffect(isVideo, loaded) {
        if (!isVideo || !loaded || askedVideoPerms) return@LaunchedEffect
        askedVideoPerms = true
        videoPermsPrefs.edit { putBoolean(KEY_ASKED_VIDEO_ENTRY, true) }
        val toRequest = videoEntryPermissionsToRequest(
            sdkInt = Build.VERSION.SDK_INT,
            alreadyAsked = false,
            hasNotifications = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                hasPermission(Manifest.permission.POST_NOTIFICATIONS),
            wantSound = current.videoSound,
            hasAudio = hasPermission(Manifest.permission.RECORD_AUDIO),
        )
        if (toRequest.isNotEmpty()) {
            entryPermissionsLauncher.launch(toRequest.toTypedArray())
        }
    }

    // Keep the screen awake throughout active video recording so long or tripod shots never time out.
    DisposableEffect(isVideoRecording, view) {
        val window = view.context.findActivity()?.window
        if (isVideoRecording && window != null) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            if (isVideoRecording && window != null) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    LaunchedEffect(s.camera, settings.stockAdvisor, stock.id, stocks, isVideo) {
        if (!settings.stockAdvisor) {
            stockAdviceState.value = null
            return@LaunchedEffect
        }
        advisorTracker.reevaluateStock(stocks, stock, cinemaOnly = isVideo)?.let { next ->
            if (stockAdviceState.value != next) stockAdviceState.value = next
        }
        s.camera.telemetry.collect { tel ->
            val next = advisorTracker.updateTelemetry(tel, stocks, stock, cinemaOnly = isVideo)
            if (stockAdviceState.value != next) stockAdviceState.value = next
        }
    }

    var rebinding by remember { mutableStateOf(false) }
    var bindAttempt by remember { mutableIntStateOf(0) }
    var bindTimedOut by remember { mutableStateOf(false) }
    var lastBoundFront by remember { mutableStateOf<Boolean?>(null) }
    var lastBoundVideo by remember { mutableStateOf<Boolean?>(null) }
    val needRawJpeg = settings.raw && settings.keepOriginal && !settings.hdr
    val bindFront = if (isVideo) false else front
    val bindRaw = if (isVideo) true else settings.raw
    val bindPreferRawOnly = if (isVideo) true else !needRawJpeg
    LaunchedEffect(isVideo, bindFront, bindRaw, bindPreferRawOnly, loaded, bindAttempt) {
        if (!loaded) return@LaunchedEffect
        val preserveZoom = lastBoundFront == bindFront && lastBoundVideo == isVideo && !bindFront && !isVideo
        val targetZoom = if (preserveZoom) currentCam.zoom else 1f
        lastBoundFront = bindFront
        lastBoundVideo = isVideo
        rebinding = true
        bindTimedOut = false
        try {
            evRestored = false
            s.camera.bind(
                owner = owner,
                front = bindFront,
                raw = bindRaw,
                preferRawOnly = bindPreferRawOnly,
                videoMode = isVideo,
                targetZoom = targetZoom,
            )
            if (current.lockBalancesAcrossStocks && abs(current.exposureEv) > 0.01f) {
                s.camera.setExposure(current.exposureEv)
            }
            evRestored = true
        } finally {
            rebinding = false
        }
    }
    LaunchedEffect(loaded, rebinding, cam.ready, bindAttempt) {
        if (loaded && (rebinding || !cam.ready)) {
            delay(4500L)
            bindTimedOut = true
        } else {
            bindTimedOut = false
        }
    }
    LaunchedEffect(cam.ev, settings.lockBalancesAcrossStocks, loaded, evRestored) {
        if (!loaded || !evRestored || !settings.lockBalancesAcrossStocks) return@LaunchedEffect
        delay(250L)
        if (abs(current.exposureEv - cam.ev) > 0.01f) {
            update { it.copy(exposureEv = cam.ev) }
        }
    }
    DisposableEffect(s.renderer, settings.lumaMeter.showGraph, settings.stockAdvisor) {
        val needHistogram = settings.lumaMeter.showGraph
        val needAdvisor = settings.stockAdvisor
        if (!needHistogram && !needAdvisor) {
            s.renderer.onLumaStats = null
            s.renderer.onSceneTone = null
            lumaStatsState.value = null
            stockAdviceState.value = null
            return@DisposableEffect onDispose {}
        }
        val mainHandler = Handler(Looper.getMainLooper())
        s.renderer.onLumaStats = if (needHistogram) {
            { stats -> mainHandler.post { lumaStatsState.value = stats } }
        } else {
            lumaStatsState.value = null
            null
        }
        s.renderer.onSceneTone = if (needAdvisor) {
            { tone ->
                mainHandler.post {
                    val next = advisorTracker.updateTone(tone, currentStocks, currentStock, cinemaOnly = currentIsVideo)
                    if (stockAdviceState.value != next) stockAdviceState.value = next
                }
            }
        } else {
            stockAdviceState.value = null
            null
        }
        onDispose {
            s.renderer.onLumaStats = null
            s.renderer.onSceneTone = null
            mainHandler.removeCallbacksAndMessages(null)
        }
    }

    suspend fun refreshThumbnail() {
        val (media, bmp) = withContext(Dispatchers.IO) {
            val latestEntry = s.roll.shots().firstNotNullOfOrNull { shot ->
                RollBrowser.loadEntry(shot)?.takeIf { it.info.clip?.recording != true }
            }
            val mediaItem = s.store.recentMedia(1).firstOrNull()
            val choice = chooseNewestThumbnailSource(
                rollTakenAt = latestEntry?.info?.takenAt,
                rollIsClip = latestEntry?.isClip == true,
                rollHasPoster = latestEntry?.shot?.poster?.let { it.isFile && it.length() > 0L } == true,
                rollHasViewfinder = latestEntry?.shot?.viewfinder?.let { it.isFile && it.length() > 0L } == true,
                rollHasDevelopedUri = latestEntry?.info?.developed != null,
                storeDateTaken = mediaItem?.dateTaken,
            )
            val decoded = when (choice) {
                ThumbnailChoice.RollClipPoster -> latestEntry?.shot?.poster?.let { decodeThumbFile(it) }
                ThumbnailChoice.RollClipViewfinder -> latestEntry?.shot?.viewfinder?.let { decodeThumbFile(it) }
                ThumbnailChoice.RollDevelopedUri -> latestEntry?.info?.developed?.let { uri ->
                    runCatching { context.contentResolver.loadThumbnail(uri, Size(192, 192), null) }.getOrNull()
                } ?: latestEntry?.shot?.viewfinder?.let { decodeThumbFile(it) }
                ThumbnailChoice.RollPhotoViewfinder -> latestEntry?.shot?.viewfinder?.let { decodeThumbFile(it) }
                ThumbnailChoice.StoreMediaUri -> mediaItem?.uri?.let { uri ->
                    runCatching { context.contentResolver.loadThumbnail(uri, Size(192, 192), null) }.getOrNull()
                }
                ThumbnailChoice.None -> null
            }
            mediaItem to decoded
        }
        lastMedia = media
        thumbnail = bmp
    }
    LaunchedEffect(Unit) {
        refreshThumbnail()
    }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val micNow = hasPermission(Manifest.permission.RECORD_AUDIO)
                hasAudioPermission = micNow
                if (micNow) {
                    audioDenied = false
                    audioBlocked = false
                }
                storageRefreshTick++
                scope.launch {
                    refreshThumbnail()
                }
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(s.developer) {
        s.developer.completed.collect { refreshThumbnail() }
    }
    LaunchedEffect(s.clipQueue) {
        s.clipQueue.pending.collect { refreshThumbnail() }
    }
    LaunchedEffect(s.clipQueue) {
        s.clipQueue.progress
            .map { it.clipId to (it.done > 0) }
            .distinctUntilChanged()
            .collect { (_, hasPoster) -> if (hasPoster) refreshThumbnail() }
    }

    var wasVideoRecording by remember { mutableStateOf(false) }
    LaunchedEffect(s.camera) {
        s.camera.videoRecording.collect { rec ->
            when (rec) {
                VideoRecordingState.Idle -> {
                    recordedRotation = null
                    showPreviewCaption = false
                    if (wasVideoRecording) {
                        wasVideoRecording = false
                        refreshThumbnail()
                    }
                }
                VideoRecordingState.Starting -> {
                    wasVideoRecording = true
                    videoStartFailed = false
                    controlsOpen = false
                    filmTrayOpen = false
                    if (recordedRotation == null) recordedRotation = s.deviceRotation.value
                }
                is VideoRecordingState.Recording -> {
                    wasVideoRecording = true
                    videoStartFailed = false
                    controlsOpen = false
                    filmTrayOpen = false
                    // Lock the viewfinder matte to the exact orientation CameraController recorded.
                    if (recordedRotation != rec.deviceRotationDegrees) {
                        recordedRotation = rec.deviceRotationDegrees
                    }
                    if (!s.videoPreviewCaptionShown) {
                        s.videoPreviewCaptionShown = true
                        showPreviewCaption = true
                    }
                }
                VideoRecordingState.Stopping -> {
                    wasVideoRecording = true
                    showPreviewCaption = false
                }
            }
        }
    }
    LaunchedEffect(showPreviewCaption) {
        if (showPreviewCaption) {
            delay(PREVIEW_CAPTION_DURATION_MS)
            showPreviewCaption = false
        }
    }

    // Poll available storage for Video ready HUD & controls sheet using fast StatFs.
    LaunchedEffect(
        isVideo,
        isVideoRecording,
        settings.videoFps,
        settings.videoAspect,
        settings.videoSound,
        hasAudioPermission,
        clipPending,
        deviceRotation,
        storageRefreshTick,
    ) {
        if (!isVideo) {
            videoRemainingSeconds = null
            return@LaunchedEffect
        }
        if (isVideoRecording) return@LaunchedEffect
        while (isActive) {
            val rem = withContext(Dispatchers.IO) {
                estimateVideoRemainingSeconds(
                    availableBytes = StorageMonitor.availableBytes(context.filesDir),
                    aspect = settings.videoAspect,
                    fps = settings.videoFps,
                    includeAudio = settings.videoSound && hasAudioPermission,
                    pendingMp4Bytes = s.clipQueue.pendingMp4Bytes,
                    sideways = isPhoneSideways(deviceRotation),
                )
            }
            videoRemainingSeconds = rem
            delay(STORAGE_POLL_INTERVAL_MS)
        }
    }

    LaunchedEffect(exposureKey) {
        if (exposureKey == 0) return@LaunchedEffect
        adjusting = true
        delay(1600)
        adjusting = false
    }
    LaunchedEffect(focusKey, exposureKey) {
        if (focusKey == 0 && exposureKey == 0) return@LaunchedEffect
        delay(3200)
        focusAt = null
        tapFocusAt = null
    }
    LaunchedEffect(focusKey) {
        if (focusKey == 0) return@LaunchedEffect
        delay(2600)
        tapFocusAt = null
    }

    fun grabViewfinder(): Bitmap? {
        val view = textureView ?: return null
        val rect = viewfinderRect ?: return null
        if (view.width == 0 || view.height == 0) return null
        val full = runCatching { view.getBitmap(view.width / 2, view.height / 2) }.getOrNull() ?: return null
        val left = (rect.left / 2f).roundToInt().coerceIn(0, full.width - 1)
        val top = (rect.top / 2f).roundToInt().coerceIn(0, full.height - 1)
        val width = (rect.width / 2f).roundToInt().coerceIn(1, full.width - left)
        val height = (rect.height / 2f).roundToInt().coerceIn(1, full.height - top)
        val cropped = Bitmap.createBitmap(full, left, top, width, height)
        if (cropped !== full) full.recycle()
        return cropped
    }

    fun selectFilm(nextId: String) {
        val resetBalances = !current.lockBalancesAcrossStocks
        if (currentIsVideo) {
            update { cur ->
                if (resetBalances) cur.copy(videoStockId = nextId, videoWbKelvin = null, exposureEv = 0f)
                else cur.copy(videoStockId = nextId)
            }
        } else {
            update { cur ->
                if (resetBalances) cur.copy(stockId = nextId, wbKelvin = null, exposureEv = 0f)
                else cur.copy(stockId = nextId)
            }
        }
        if (resetBalances && abs(currentCam.ev) > 0.01f) {
            s.camera.setExposure(0f)
        }
    }

    fun animateZoom(target: Float) {
        zoomJob?.cancel()
        zoomStopTarget = target
        if (s.camera.needsLensSwitch(target)) {
            s.camera.setZoom(target, immediate = true)
            zoomJob = scope.launch {
                try {
                    delay(220L)
                } finally {
                    if (zoomStopTarget == target) zoomStopTarget = null
                }
            }
            return
        }
        zoomJob = scope.launch {
            try {
                zoomAnimation.snapTo(currentCam.zoom)
                zoomAnimation.animateTo(target, zoomSpatialSpec) { s.camera.setZoom(value) }
            } finally {
                if (zoomStopTarget == target) zoomStopTarget = null
            }
        }
    }

    /** Exposure-compensation change by [steps] third-stops, within the camera's range. */
    fun stepEv(steps: Int): Float {
        val ui = currentCam
        val step = evThirdStep(ui.evStep)
        val next = (ui.ev + steps * step).coerceIn(ui.evMin, ui.evMax)
        if (next != ui.ev) s.camera.setExposure(next)
        exposureKey++
        return next
    }

    fun cancelTimerSequence() {
        val active = timerJob
        timerJob = null
        active?.cancel()
        countdownSeconds = 0
        intervalActive = false
        intervalShotsDone = 0
    }
    LaunchedEffect(settings.timerMode) {
        if (settings.timerMode == TimerMode.Off) cancelTimerSequence()
    }
    DisposableEffect(Unit) {
        onDispose { cancelTimerSequence() }
    }

    /**
     * A press's shutter (docs/plan-film-shutter.md): the film camera of the loaded format (or the
     * Android click), opening and closing apart for long exposures and bursts, with the
     * viewfinder dark while it's open and the wind after.
     */
    fun shutterSequence(burst: Boolean): ShutterSequence {
        val kind = if (current.shutterVoice == ShutterVoice.FilmCamera) shutterKindFor(current.filmFormat) else null
        val split = ShutterTiming.splits(s.camera.nextExposureNs(), burst)
        val soundOn = current.shutterSound
        val windOn = current.filmWind
        return ShutterSequence(split) { clip ->
            s.shutterSounds.play(kind, clip, soundOn, windOn)
            when {
                kind != null -> if (clip != ShutterClip.Wind || windOn) ShutterFeel.pattern(kind, clip)?.let(s.haptics::play)
                clip == ShutterClip.Open -> s.haptics.lowTick()
                clip != ShutterClip.Wind -> s.haptics.click()
            }
            when (clip) {
                ShutterClip.Whole -> scope.launch {
                    blink.snapTo(0.75f)
                    blink.animateTo(0f, blinkEffectsSpec)
                }
                ShutterClip.Open -> scope.launch { blink.snapTo(0.75f) }
                ShutterClip.Close -> scope.launch { blink.animateTo(0f, blinkEffectsSpec) }
                ShutterClip.Wind -> Unit
            }
        }
    }

    suspend fun performSingleCapture(): Boolean {
        if (bursting || capturing) return false
        // A slow held speed with RAW bound is a handheld long exposure: a burst in HDR, Night
        // and plain RAW alike (docs/plan-handheld-long-exposure.md, decision 1a).
        val longExposure = s.camera.longExposurePlan() != null && s.camera.hdrReady
        val isHdrBurst = longExposure || (current.raw && current.hdr && current.flash == FlashMode.Off && s.camera.hdrReady)
        if (isHdrBurst) bursting = true else capturing = true
        var shutter: ShutterSequence? = null
        return try {
            withContext(NonCancellable) {
                val lockedWb = current.wbKelvin
                val recipe = Recipe(
                    film = currentStock.id,
                    // The film's share of the compensation (ExposureSplit); the sensor took the rest.
                    rating = currentCam.filmEv,
                    aspect = current.aspect,
                    whiteBalance = if (lockedWb != null) WhiteBalance.Custom else WhiteBalance.Lab,
                    temperature = lockedWb?.toFloat() ?: 5500f,
                    format = current.filmFormat,
                    // Digital crop relative to the active physical sensor (1f at native 0.5× / 5×, 2f at 10× on 5× tele).
                    zoom = currentCam.digitalZoom,
                )
                val sceneSnapshot = advisorTracker.latestSnapshot()?.let { (inputs, toneMeasured) ->
                    ShotScene.fromInputs(inputs, toneMeasured = toneMeasured)
                } ?: SceneStockAdvisor.inputsFromTelemetry(s.camera.telemetry.value)?.let { inputs ->
                    ShotScene.fromInputs(inputs, toneMeasured = false)
                }
                val initialInfo = ShotInfo(
                    recipe,
                    takenAt = System.currentTimeMillis(),
                    front = currentCam.front,
                    tilt = s.deviceTilt.value ?: 0f,
                    scene = sceneSnapshot,
                    opticalZoom = currentCam.opticalZoom,
                )
                val seen = grabViewfinder()
                // The shot before may still be winding on: this one cuts it short.
                windJob?.cancel()
                s.shutterSounds.stopWind()
                s.haptics.cancel()
                val release = shutterSequence(burst = isHdrBurst).also { shutter = it }
                release.press()
                if (!isHdrBurst && seen != null) {
                    thumbnail = seen
                    shotKey++
                }
                // From the camera thread, when the (last) frame's exposure has ended.
                val exposureEnd: () -> Unit = {
                    scope.launch {
                        release.exposureEnded()
                        if (release.readyToWind) {
                            windJob = scope.launch {
                                delay(ShutterTiming.WIND_DELAY_MS)
                                release.wind()
                            }
                        }
                    }
                }
                val shot = withContext(Dispatchers.IO) {
                    s.roll.newShot().also { it.write(initialInfo) }
                }
                val vfSave = seen?.let { frame ->
                    scope.launch(Dispatchers.IO) {
                        runCatching { shot.viewfinder.outputStream().use { frame.compress(Bitmap.CompressFormat.JPEG, 92, it) } }
                    }
                }
                val keep = current.keepOriginal
                fun saveShot() {
                    failedShot = null
                    s.developer.develop(shot, keep) { uri ->
                        scope.launch { refreshThumbnail() }
                        if (uri == null) failedShot = shot
                    }
                }
                if (isHdrBurst) {
                    val forceNight = current.captureStackMode == CaptureStackMode.NightStack
                    val brackets = s.camera.captureHdr(shot, forceNightStack = forceNight, onExposureEnd = exposureEnd) { frame, time, iso, long ->
                        s.developer.burstFrame(shot, frame, time, iso, long)
                    }
                    if (brackets == null) s.developer.burstFailed(shot)
                    release.finish()
                    when {
                        brackets != null -> {
                            if (seen != null) {
                                thumbnail = seen
                                shotKey++
                            }
                            withContext(Dispatchers.IO) {
                                shot.update { it.copy(brackets = brackets) }
                            }
                            saveShot()
                            true
                        }
                        withContext(Dispatchers.IO) { shot.source != null } -> {
                            if (seen != null) {
                                thumbnail = seen
                                shotKey++
                            }
                            saveShot()
                            true
                        }
                        else -> {
                            withContext(Dispatchers.IO) {
                                vfSave?.join()
                                shot.dir.deleteRecursively()
                            }
                            refreshThumbnail()
                            false
                        }
                    }
                } else {
                    val ok = suspendCancellableCoroutine<Boolean> { cont ->
                        s.camera.capture(shot, onExposureEnd = exposureEnd) { result ->
                            if (cont.isActive) cont.resume(result)
                        }
                    }
                    release.finish()
                    if (!ok) {
                        withContext(Dispatchers.IO) {
                            vfSave?.join()
                            shot.dir.deleteRecursively()
                        }
                        refreshThumbnail()
                    } else {
                        saveShot()
                    }
                    ok
                }
            }
        } finally {
            // Whatever went wrong, a shutter left open closes and the viewfinder comes back.
            shutter?.finish()
            bursting = false
            capturing = false
        }
    }

    fun triggerShutter(fromKey: Boolean = false) {
        showGestureHint = false
        controlsOpen = false
        if (currentIsVideo) {
            when (s.camera.videoRecording.value) {
                VideoRecordingState.Idle -> {
                    if (startingRecord) {
                        // A second press while the clip record is still being written stops the start.
                        if (fromKey) s.haptics.click()
                        s.camera.stopVideoRecording("user")
                        return
                    }
                    if (!currentCam.ready || rebinding) return
                    val rem = currentVideoRemainingSeconds
                    if (rem != null && rem <= 0L) {
                        storageRefreshTick++
                        return
                    }
                    if (fromKey) s.haptics.click()
                    filmTrayOpen = false
                    videoStartFailed = false
                    val hasMic = hasPermission(Manifest.permission.RECORD_AUDIO)
                    val recordAudio = current.videoSound && hasMic
                    recordedRotation = s.deviceRotation.value
                    val seen = grabViewfinder()
                    startingRecord = true
                    scope.launch {
                        try {
                            s.recordClip(
                                stockId = currentStock.id,
                                wbKelvin = current.videoWbKelvin,
                                aspect = current.videoAspect,
                                gate = current.videoGate,
                                fps = current.videoFps.fps,
                                recordAudio = recordAudio,
                                viewfinder = seen,
                            )
                        } catch (e: CancellationException) {
                            recordedRotation = null
                            throw e
                        } catch (t: Throwable) {
                            Log.w("CameraScreen", "Failed to start video recording", t)
                            recordedRotation = null
                            videoStartFailed = true
                            storageRefreshTick++
                        } finally {
                            startingRecord = false
                        }
                    }
                }
                VideoRecordingState.Starting, is VideoRecordingState.Recording -> {
                    if (fromKey) s.haptics.click()
                    s.camera.stopVideoRecording("user")
                }
                VideoRecordingState.Stopping -> Unit
            }
            return
        }
        if (timerJob?.isActive == true) {
            cancelTimerSequence()
            s.haptics.selection()
            return
        }
        if (bursting || capturing) return
        val mode = current.timerMode
        if (mode == TimerMode.Off) {
            scope.launch { performSingleCapture() }
            return
        }
        lateinit var launched: Job
        launched = scope.launch {
            try {
                if (mode != TimerMode.Interval) {
                    val total = CaptureSequencer.initialCountdownSeconds(mode, current.intervalSeconds)
                    for (sec in total downTo 1) {
                        countdownSeconds = sec
                        if (CaptureSequencer.isFinalWarningSecond(sec)) s.haptics.tick() else s.haptics.selection()
                        delay(1000L)
                    }
                    countdownSeconds = 0
                    performSingleCapture()
                } else {
                    intervalActive = true
                    intervalShotsDone = 0
                    while (isActive && current.timerMode == TimerMode.Interval) {
                        val total = CaptureSequencer.initialCountdownSeconds(TimerMode.Interval, current.intervalSeconds)
                        for (sec in total downTo 1) {
                            countdownSeconds = sec
                            if (CaptureSequencer.isFinalWarningSecond(sec)) s.haptics.tick() else s.haptics.selection()
                            delay(1000L)
                        }
                        countdownSeconds = 0
                        performSingleCapture()
                        intervalShotsDone++
                        if (!CaptureSequencer.hasMoreShots(intervalShotsDone, current.intervalShots)) break
                    }
                }
            } finally {
                if (timerJob === launched) timerJob = null
                countdownSeconds = 0
                intervalActive = false
                intervalShotsDone = 0
            }
        }
        timerJob = launched
    }
    // Only while the live viewfinder shows: not behind the film picker or controls sheet. With
    // nobody collecting, the volume keys are the phone's again (MainActivity.onKeyDown).
    val shutterKeyLive = sheet == Sheet.None && !controlsOpen
    LaunchedEffect(shutterKeyLive) {
        if (shutterKeyLive) {
            s.shutterKey.collect { triggerShutter(fromKey = true) }
        }
    }

    var hdrReady by remember(s.camera) { mutableStateOf(s.camera.hdrReady) }
    val hdrSkipped = !isVideo && settings.raw && settings.hdr && cam.ready && (settings.flash != FlashMode.Off || !hdrReady)
    val advice = stockAdviceState.value
    val adviceStock = advice?.topStock
    val adviceText = if (settings.stockAdvisor && !isVideoRecording && advice != null && adviceStock != null &&
        (!advice.currentIsStrongMatch || advice.activeWarning != null)
    ) {
        adviceLine(advice.condition.label, adviceStock.label)
    } else {
        null
    }
    val currentAdviceKey = adviceText?.let { "${stock.id}|$it" }
    val styleFlashLabel = if (showStyleName) {
        listOf(stock.brand, stock.label).filter { it.isNotEmpty() }.joinToString(" ")
    } else {
        null
    }
    // Quantized telemetry collector: updates CameraScreen Compose state ONLY when discrete UI
    // outputs (hdrReady, slow-shutter stop label, or quantized meter error) actually change,
    // eliminating 30-60 Hz full-screen recompositions on every Camera2 CaptureResult.
    val singleFrameFallback = hdrSkipped || (cam.ready && !cam.raw)
    val slowThresholdNs = slowShutterThresholdNs(captureModeOf(settings), singleFrameFallback = singleFrameFallback)
    var slowZone by remember { mutableStateOf(false) }
    var slowShutterLabel by remember { mutableStateOf<String?>(null) }
    var meterZone by remember { mutableStateOf(false) }
    var meterError by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(
        s.camera,
        isVideo,
        cam.ready,
        cam.raw,
        cam.minIso,
        cam.maxIso,
        cam.shortestRawFrameNs,
        slowThresholdNs,
        shutterNs,
    ) {
        s.camera.telemetry.collect { tel ->
            val nextHdr = s.camera.hdrReady
            if (hdrReady != nextHdr) hdrReady = nextHdr

            val stillNs = shutterNs ?: tel.exposureNs
            val nextSlow = !isVideo && cam.ready && inSlowShutterZone(slowZone, stillNs, slowThresholdNs)
            if (slowZone != nextSlow) slowZone = nextSlow
            val nextSlowLabel = if (nextSlow) formatShutter(stillNs) else null
            if (slowShutterLabel != nextSlowLabel) slowShutterLabel = nextSlowLabel

            val nextMeterErr = shutterNs?.let {
                ShutterPriority.exposure(tel.exposureNs, tel.iso, heldFrameNs(it, cam), cam.minIso, cam.maxIso).errorEv
            }
            val nextMeterZone = cam.ready && nextMeterErr != null && ShutterPriority.inMeterZone(meterZone, nextMeterErr)
            if (meterZone != nextMeterZone) meterZone = nextMeterZone
            val quantizedMeter = if (nextMeterZone) {
                (nextMeterErr * 10f).roundToInt() / 10f
            } else {
                null
            }
            if (meterError != quantizedMeter) meterError = quantizedMeter
        }
    }
    var slowNotice by remember { mutableStateOf(false) }
    var slowNoticeShownAt by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(slowZone) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (slowZone && slowShutterNoticeDue(now, slowNoticeShownAt)) {
            slowNoticeShownAt = now
            slowNotice = true
            delay(SLOW_SHUTTER_NOTICE_MS)
        }
        slowNotice = false
    }
    var meterNotice by remember { mutableStateOf(false) }
    var meterNoticeShownAt by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(meterZone) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (meterZone && slowShutterNoticeDue(now, meterNoticeShownAt)) {
            meterNoticeShownAt = now
            meterNotice = true
            delay(SLOW_SHUTTER_NOTICE_MS)
        }
        meterNotice = false
    }
    val shutterMeterText = if (meterNotice && shutterNs != null && meterError != null) shutterMeterWarning(shutterNs, meterError!!) else null
    val alert = resolveCameraAlert(
        failedShotPresent = failedShot != null,
        countdownSeconds = countdownSeconds,
        intervalActive = intervalActive,
        intervalShotsDone = intervalShotsDone,
        bursting = bursting,
        nightStack = settings.captureStackMode == CaptureStackMode.NightStack,
        compare = compare,
        styleFlashLabel = styleFlashLabel,
        hdrSkipped = hdrSkipped,
        flashOn = settings.flash != FlashMode.Off,
        camRaw = cam.raw,
        frontCamera = cam.front,
        emptyRollNotice = emptyRollNotice,
        showGestureHint = showGestureHint,
        cameraReady = cam.ready,
        slowShutter = if (slowNotice) slowShutterLabel else null,
        shutterMeter = shutterMeterText,
        videoMode = isVideo,
        videoRecordingActive = isVideoRecording,
        videoRemainingSeconds = videoRemainingSeconds,
        videoStartFailed = videoStartFailed,
    )
    LaunchedEffect(shouldCountDownGestureHint(alert)) {
        if (shouldCountDownGestureHint(alert)) {
            delay(6000L)
            showGestureHint = false
        }
    }
    val onAlertAction: (() -> Unit)? = when (alert?.kind) {
        CameraAlertKind.SaveFailed -> {
            val failed = failedShot
            if (failed != null) {
                {
                    failedShot = null
                    onEdit(failed)
                }
            } else {
                null
            }
        }
        CameraAlertKind.FlashBlocksHdr -> {
            {
                update { it.copy(flash = FlashMode.Off) }
                s.haptics.selection()
            }
        }
        CameraAlertKind.TooDarkForHdr, CameraAlertKind.TooDarkForNight -> {
            {
                update { it.withCaptureMode(CaptureMode.Raw) }
                s.haptics.selection()
            }
        }
        CameraAlertKind.GestureHint -> {
            {
                showGestureHint = false
                s.haptics.selection()
            }
        }
        else -> null
    }

    val shutterVideoState = when (videoRecordingPhase) {
        1, 2 -> VideoRecordingState.Starting
        3 -> VideoRecordingState.Stopping
        else -> VideoRecordingState.Idle
    }

    // Outer Box hosts the live GlassScope AND the fullscreen StyleSheet sibling so All Films
    // cleanly covers all lifted CameraScreen glass HUD chrome.
    // The camera screen hosts a 30–60 fps live TextureView viewfinder; keep GlassScope on the
    // zero-backdrop SmokedTinted tier so every camera frame renders straight to the compositor
    // without full-screen GraphicsLayer copies or per-frame AGSL blur/refraction passes.
    val baseGlassConfig = app.silvr.glass.LocalGlassConfig.current
    val cameraGlassConfig = remember(baseGlassConfig) {
        app.silvr.glass.liveSurfaceGlassConfig(baseGlassConfig)
    }
    Box(
        Modifier
            .fillMaxSize()
            .background(SilvrColors.photoMatte),
    ) {
        app.silvr.glass.GlassScope(
            modifier = Modifier
                .fillMaxSize()
                .onGloballyPositioned { rootCoords = it },
            appearance = SilvrGlass.LiveAppearance,
            config = cameraGlassConfig,
        ) {
            Box(Modifier.fillMaxSize()) {
        // Edge to edge: the viewfinder is the largest frame of the chosen ratio in the space above
        // the deck, from the top of the screen (the status bar and the glass HUD float over it).
        val effectiveVideoRotation = if (isVideoRecording || startingRecord) {
            recordedRotation ?: deviceRotation
        } else {
            deviceRotation
        }
        val frame = windowArea?.let { area ->
            if (isVideo) fitVideoViewfinder(area, settings.videoAspect, effectiveVideoRotation)
            else fitViewfinder(area, settings.aspect.portrait, 0f)
        }

        LaunchedEffect(
            stock, lut, develop, frame, compare, quality,
            settings.lumaMeter, settings.focusAssist, settings.stockAdvisor, tapFocusAt, focusAt,
            adjusting, bursting, countdownSeconds, isVideoRecording, activeTheme, loaded, cam.front,
        ) {
            if (!loaded || frame == null || frame.width <= 0f) return@LaunchedEffect
            viewfinderRect = frame
            val activeTap = if (focusAt != null && !cam.front && !adjusting && !bursting && !compare && countdownSeconds == 0) {
                tapFocusAt
            } else {
                null
            }
            val peak = activeTap != null && settings.focusAssist.showPeaking
            val accent = SilvrColors.live
            s.renderer.update {
                it.copy(
                    stock = stock, lut = lut, develop = develop,
                    frame = RectF(frame.left, frame.top, frame.right, frame.bottom),
                    compare = compare, quality = quality,
                    showHistogram = settings.lumaMeter.showGraph,
                    analyzeScene = settings.stockAdvisor && !isVideoRecording,
                    highlightWarning = settings.lumaMeter.showZebra,
                    focusPeak = peak,
                    focusAccentR = accent.red,
                    focusAccentG = accent.green,
                    focusAccentB = accent.blue,
                )
            }
        }

        val veilAlpha by animateFloatAsState(
            targetValue = if (rebinding || !cam.ready) 0.92f else 0f,
            animationSpec = blinkEffectsSpec,
            label = "cameraVeil",
        )
        AndroidView(
            factory = { ctx -> TextureView(ctx).apply { surfaceTextureListener = s.renderer; isOpaque = true }.also { textureView = it } },
            modifier = Modifier.fillMaxSize(),
        )
        if (veilAlpha > 0.01f) {
            Box(Modifier.fillMaxSize().graphicsLayer { alpha = veilAlpha }.background(SilvrColors.photoMatte))
        }
        if (frame != null) {
            Spacer(Modifier.fillMaxSize().viewfinderMatte(frame))
        } else {
            Spacer(Modifier.fillMaxSize().background(SilvrColors.photoMatte))
        }
        if (!loaded) return@Box

        val shutterPhase = cameraShutterPhase(
            ready = cam.ready,
            rebinding = rebinding,
            busy = bursting || capturing,
            countingDown = countdownSeconds > 0 || intervalActive,
            videoRecording = if (isVideo) shutterVideoState else VideoRecordingState.Idle,
        )
        val controlsEnabled = !bursting && !capturing && countdownSeconds == 0 && !isVideoRecording && !startingRecord
        val suggestedStock = adviceStock?.takeIf { adviceText != null }
        val carouselStocks = remember(stocks, isVideo) {
            if (isVideo) VideoStocks.orderedCinemaFirst(stocks) else stocks
        }
        val films = remember(carouselStocks, stock.id, suggestedStock?.id) {
            cameraFilmItems(carouselStocks, stock, suggestedStock)
        }
        val nightStack = settings.captureStackMode == CaptureStackMode.NightStack

        val currentFront by rememberUpdatedState(front)
        val currentCaptureKind by rememberUpdatedState(captureKind)
        val currentOnFrontChange by rememberUpdatedState(onFrontChange)
        val currentOnCaptureKind by rememberUpdatedState(onCaptureKind)
        val currentOnEdit by rememberUpdatedState(onEdit)
        val currentOnSettings by rememberUpdatedState(onSettings)

        val closeOverlays = remember {
            {
                controlsOpen = false
                filmTrayOpen = false
            }
        }
        val loadFilm: (String) -> Unit = remember {
            { id ->
                if (s.camera.videoRecording.value is VideoRecordingState.Idle && !startingRecord) {
                    cancelTimerSequence()
                    controlsOpen = false
                    if (id != currentStock.id) {
                        selectFilm(id)
                        styleFlash++
                    }
                }
            }
        }
        val openAllFilms: () -> Unit = remember {
            {
                if (s.camera.videoRecording.value is VideoRecordingState.Idle && !startingRecord) {
                    cancelTimerSequence()
                    closeOverlays()
                    sheet = Sheet.Style
                }
            }
        }
        val switchCaptureKind: (CaptureKind) -> Unit = remember {
            { next ->
                if (next != currentCaptureKind && !bursting && !capturing &&
                    s.camera.videoRecording.value is VideoRecordingState.Idle && !startingRecord
                ) {
                    cancelTimerSequence()
                    closeOverlays()
                    zoomJob?.cancel()
                    zoomStopTarget = null
                    focusAt = null
                    tapFocusAt = null
                    currentOnCaptureKind(next)
                }
            }
        }
        val onShutterAction = remember { { triggerShutter() } }
        val onFlipAction = remember {
            {
                cancelTimerSequence()
                focusAt = null
                tapFocusAt = null
                closeOverlays()
                currentOnFrontChange(!currentFront)
            }
        }
        val onLastShotAction = remember {
            {
                if (s.camera.videoRecording.value is VideoRecordingState.Idle && !startingRecord) {
                    cancelTimerSequence()
                    closeOverlays()
                    scope.launch {
                        val latest = withContext(Dispatchers.IO) { latestRollShot(s.roll) }
                        when {
                            latest != null -> currentOnEdit(latest)
                            lastMedia != null -> openInPhotos(
                                context,
                                lastMedia!!.uri,
                                mimeType = if (lastMedia!!.isVideo) "video/mp4" else "image/jpeg",
                            )
                            else -> emptyRollNotice = true
                        }
                    }
                }
            }
        }
        val onToggleFilmTrayAction = remember {
            {
                if (s.camera.videoRecording.value is VideoRecordingState.Idle && !startingRecord) {
                    controlsOpen = false
                    filmTrayOpen = !filmTrayOpen
                }
            }
        }
        val onFlashAction = remember { { update { it.copy(flash = nextFlashMode(it.flash)) } } }
        val onModeAction = remember {
            {
                if (s.camera.videoRecording.value is VideoRecordingState.Idle && !startingRecord) {
                    filmTrayOpen = false
                    controlsOpen = true
                }
            }
        }
        val onSettingsAction = remember {
            {
                if (s.camera.videoRecording.value is VideoRecordingState.Idle && !startingRecord) {
                    cancelTimerSequence()
                    closeOverlays()
                    currentOnSettings()
                }
            }
        }
        val onZoomStopAction: (Float) -> Unit = remember {
            { target ->
                if (!currentIsVideo) {
                    val ui = currentCam
                    animateZoom(target.coerceIn(ui.minZoom, ui.maxZoom))
                }
            }
        }
        val onCompareAction: (Boolean) -> Unit = remember {
            { on ->
                showGestureHint = false
                compare = on
            }
        }
        val onTapFocusAction: (Offset, Float, Float) -> Unit = remember {
            { p, nx, ny ->
                showGestureHint = false
                filmTrayOpen = false
                focusAt = p
                tapFocusAt = p
                focusKey++
                val focusAspect = if (currentIsVideo) {
                    val rot = if (s.camera.videoRecording.value !is VideoRecordingState.Idle || startingRecord) {
                        recordedRotation ?: s.deviceRotation.value
                    } else {
                        s.deviceRotation.value
                    }
                    videoViewfinderAspect(current.videoAspect, rot)
                } else {
                    current.aspect.portrait
                }
                s.camera.focus(nx, ny, focusAspect)
            }
        }
        val onPinchZoomAction: (Float) -> Unit = remember {
            { factor ->
                if (!currentIsVideo) {
                    showGestureHint = false
                    zoomJob?.cancel()
                    zoomStopTarget = null
                    val nextZoom = (currentCam.zoom * factor).coerceIn(currentCam.minZoom, currentCam.maxZoom)
                    s.camera.setZoom(nextZoom)
                    gestureFeedback = "${formatZoom(nextZoom)}×"
                    gestureFeedbackKey++
                }
            }
        }
        val onStepEvAction: (Int) -> Unit = remember {
            { dir ->
                showGestureHint = false
                filmTrayOpen = false
                val nextEv = stepEv(dir)
                gestureFeedback = "EV ${formatEv(nextEv)}"
                gestureFeedbackKey++
            }
        }
        val onToggleCompareAction = remember {
            {
                showGestureHint = false
                compare = !compare
            }
        }

        Column(Modifier.fillMaxSize()) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .onGloballyPositioned { coords ->
                        val root = rootCoords
                        if (root != null && root.isAttached && coords.isAttached) {
                            windowArea = root.localBoundingBoxOf(coords, clipBounds = false)
                        }
                    },
            )
            CameraDeck(
                films = films,
                loadedFilm = stock.id,
                suggestedFilm = suggestedStock?.id,
                shutter = shutterPhase,
                canFlip = !isVideo && cam.hasFrontAndBack,
                front = front,
                thumbnail = thumbnail,
                developing = pending,
                developingProgress = developingProgress,
                controlsEnabled = controlsEnabled,
                onShutter = onShutterAction,
                onFlip = onFlipAction,
                onLastShot = onLastShotAction,
                onThumbPositioned = onThumbPositioned,
                filmTrayOpen = filmTrayOpen && !isVideoRecording,
                onToggleFilmTray = onToggleFilmTrayAction,
                onAllFilms = openAllFilms,
                captureKind = captureKind,
                onCaptureKind = switchCaptureKind,
                recording = isVideo && isVideoRecording,
            )
        }

        val visibleAdvice = if (!controlsOpen && !isVideoRecording && alert == null && countdownSeconds == 0 && !bursting &&
            adviceText != null && currentAdviceKey != null && dismissedAdviceKey != currentAdviceKey
        ) {
            adviceText
        } else {
            null
        }

        if (frame != null) {
            val topClearance = with(density) { (topControlsBottomPx - frame.top).coerceAtLeast(0f).toDp() } + Space.x2
            val trayCoverPx = windowArea?.let { area -> (filmTrayHeightPx - (area.bottom - frame.bottom)).coerceAtLeast(0f) } ?: 0f
            val bottomClearance by animateDpAsState(
                targetValue = if (filmTrayOpen && !isVideoRecording) with(density) { trayCoverPx.toDp() } else Space.Zero,
                animationSpec = if (reducedMotion) snap<Dp>() else MaterialTheme.motionScheme.defaultSpatialSpec(),
                label = "filmTrayClearance",
            )
            CameraViewfinder(
                frame = frame,
                fw = with(density) { frame.width.toDp() },
                fh = with(density) { frame.height.toDp() },
                settings = settings,
                cam = cam,
                tiltFlow = s.deviceTilt,
                lumaStatsState = lumaStatsState,
                focusAt = focusAt,
                countdownSeconds = countdownSeconds,
                bursting = bursting,
                gestureFeedback = gestureFeedback,
                alert = alert,
                onAlertAction = onAlertAction,
                adviceText = visibleAdvice,
                onOpenFilm = openAllFilms,
                onDismissAdvice = { dismissedAdviceKey = currentAdviceKey },
                onZoom = onZoomStopAction,
                blinkAlpha = { blink.value },
                onCompareChange = onCompareAction,
                onTapFocus = onTapFocusAction,
                onPinchZoom = onPinchZoomAction,
                onStepEv = onStepEvAction,
                onFocusCenter = {
                    showGestureHint = false
                    val p = Offset(frame.width / 2f, frame.height / 2f)
                    focusAt = p
                    tapFocusAt = p
                    focusKey++
                    val focusAspect = if (currentIsVideo) {
                        val rot = if (s.camera.videoRecording.value !is VideoRecordingState.Idle || startingRecord) {
                            recordedRotation ?: s.deviceRotation.value
                        } else {
                            s.deviceRotation.value
                        }
                        videoViewfinderAspect(current.videoAspect, rot)
                    } else {
                        current.aspect.portrait
                    }
                    s.camera.focus(0.5f, 0.5f, focusAspect)
                    gestureFeedback = "AF"
                    gestureFeedbackKey++
                },
                onToggleCompare = onToggleCompareAction,
                topClearance = topClearance,
                bottomClearance = bottomClearance,
                showZoom = !isVideo && !filmTrayOpen,
                displayZoom = displayedZoom(cam.zoom, zoomStopTarget),
                pinchZoomEnabled = !isVideo,
                caption = if (isVideo && isVideoRecording && showPreviewCaption) "Preview · develops after" else null,
            )
        }

        // Over the viewfinder, with its bottom on the deck's top edge.
        windowArea?.let { area ->
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(with(density) { area.bottom.toDp() }),
                contentAlignment = Alignment.BottomCenter,
            ) {
                FilmTray(
                    open = filmTrayOpen && !isVideoRecording,
                    films = films,
                    loadedFilm = stock.id,
                    suggestedFilm = suggestedStock?.id,
                    enabled = controlsEnabled,
                    onLoadFilm = loadFilm,
                    onAllFilms = openAllFilms,
                    onHeightChanged = { filmTrayHeightPx = it },
                )
            }
        }

        CameraTopControls(
            settings = settings,
            cam = cam,
            hdrSkipped = hdrSkipped,
            bursting = bursting,
            nightStack = nightStack,
            onFlash = onFlashAction,
            onMode = onModeAction,
            onSettings = onSettingsAction,
            slowShutter = slowShutterLabel,
            shutterNs = shutterNs,
            meterError = meterError,
            captureKind = captureKind,
            videoRecordingFlow = s.camera.videoRecording,
            videoRemainingSeconds = videoRemainingSeconds,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .onGloballyPositioned { coords ->
                    val root = rootCoords
                    if (root != null && root.isAttached && coords.isAttached) {
                        topControlsBottomPx = root.localBoundingBoxOf(coords, clipBounds = false).bottom
                    }
                },
        )

        if (veilAlpha > 0.01f) {
            Box(
                Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                if (bindTimedOut) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(Space.x3),
                    ) {
                        Text(
                            "Camera didn't start.",
                            color = SilvrColors.onPhotoMatteVariant,
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Button(
                            onClick = {
                                bindTimedOut = false
                                bindAttempt++
                            },
                            modifier = Modifier.defaultMinSize(minHeight = SilvrSize.TouchTarget),
                            shapes = ButtonDefaults.shapes(
                                shape = SilvrShape.Full,
                                pressedShape = if (reducedMotion) SilvrShape.Full else SilvrShape.Medium,
                            ),
                        ) {
                            Text("Retry", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                } else {
                    Text(
                        if (rebinding) "Switching lens…" else "Starting camera…",
                        color = SilvrColors.onPhotoMatteVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
        }
        }

        if (controlsOpen && !isVideoRecording) {
            CameraControlsSheetHost(
                isVideo = isVideo,
                telemetryFlow = s.camera.telemetry,
                settings = settings,
                cam = cam,
                hdrSkipped = hdrSkipped,
                shutterNs = shutterNs,
                filmIso = stock.iso,
                remainingSeconds = videoRemainingSeconds,
                hasAudioPermission = hasAudioPermission,
                audioDenied = audioDenied,
                audioBlocked = audioBlocked,
                onDismiss = { controlsOpen = false },
                onEv = { targetEv ->
                    val clamped = targetEv.coerceIn(currentCam.evMin, currentCam.evMax)
                    if (abs(clamped - currentCam.ev) > 0.005f) {
                        s.camera.setExposure(clamped)
                        exposureKey++
                    }
                },
                onResetEv = {
                    s.camera.setExposure(0f)
                    if (current.lockBalancesAcrossStocks) update { it.copy(exposureEv = 0f) }
                },
                onVideoFps = { fps -> update { it.copy(videoFps = fps) } },
                onVideoAspect = { aspect -> update { it.copy(videoAspect = aspect) } },
                onVideoGate = { gate -> update { it.copy(videoGate = gate) } },
                onVideoWb = { kelvin -> update { it.copy(videoWbKelvin = kelvin) } },
                onVideoSound = { wantSound ->
                    if (!wantSound) {
                        update { it.copy(videoSound = false) }
                    } else if (hasPermission(Manifest.permission.RECORD_AUDIO)) {
                        hasAudioPermission = true
                        audioDenied = false
                        audioBlocked = false
                        update { it.copy(videoSound = true) }
                    } else {
                        audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                },
                onMode = { mode -> update { it.withCaptureMode(mode) } },
                onShutter = { speed -> update { it.copy(shutterSpeed = speed) } },
                onTimer = { timer ->
                    cancelTimerSequence()
                    update { it.copy(timerMode = timer) }
                },
                onIntervalSeconds = { sec -> update { it.copy(intervalSeconds = sec) } },
                onIntervalShots = { shots -> update { it.copy(intervalShots = shots) } },
                onWb = { kelvin -> update { it.copy(wbKelvin = kelvin) } },
                onMeter = { meter -> update { it.copy(lumaMeter = meter) } },
                onFilmFormat = { fmt -> update { it.copy(filmFormat = fmt) } },
                onAspect = { aspect -> update { it.copy(aspect = aspect) } },
                onGrid = { grid -> update { it.copy(grid = grid) } },
            )
        }

        val styleSlideSpec = if (reducedMotion) snap<IntOffset>() else MaterialTheme.motionScheme.defaultSpatialSpec()
        val styleScaleSpec = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.defaultSpatialSpec()
        val styleFadeSpec = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.fastEffectsSpec()
        AnimatedVisibility(
            visible = sheet == Sheet.Style,
            enter = if (reducedMotion) {
                fadeIn(styleFadeSpec)
            } else {
                slideInVertically(styleSlideSpec) { it / 5 } +
                    scaleIn(styleScaleSpec, initialScale = 0.96f) +
                    fadeIn(styleFadeSpec)
            },
            exit = if (reducedMotion) {
                fadeOut(styleFadeSpec)
            } else {
                slideOutVertically(styleSlideSpec) { it / 5 } +
                    scaleOut(styleScaleSpec, targetScale = 0.96f) +
                    fadeOut(styleFadeSpec)
            },
            modifier = Modifier.fillMaxSize(),
        ) {
            StyleSheet(
                stocks,
                stock,
                settings,
                s.haptics,
                onPick = { picked ->
                    selectFilm(picked.id)
                    styleFlash++
                },
                onChange = ::update,
                onDismiss = { sheet = Sheet.None },
                advice = if (settings.stockAdvisor) stockAdviceState.value else null,
                videoMode = isVideo,
            )
        }
    }
}

/**
 * Dedicated non-inline composable host for [CameraControlsSheet] and [VideoControlsSheet]:
 * isolates 30-60 Hz [telemetryFlow] updates to the sheet so [CameraScreen], [AndroidView], and
 * the live camera HUD never recompose while controls are open.
 */
@Composable
private fun CameraControlsSheetHost(
    isVideo: Boolean,
    telemetryFlow: kotlinx.coroutines.flow.StateFlow<app.silvr.camera.CameraTelemetry>,
    settings: SilvrSettings,
    cam: app.silvr.camera.CameraUi,
    hdrSkipped: Boolean,
    shutterNs: Long?,
    filmIso: Int,
    remainingSeconds: Long?,
    hasAudioPermission: Boolean,
    audioDenied: Boolean,
    audioBlocked: Boolean,
    onDismiss: () -> Unit,
    onEv: (Float) -> Unit,
    onResetEv: () -> Unit,
    onVideoFps: (app.silvr.film.VideoFps) -> Unit,
    onVideoAspect: (app.silvr.film.VideoAspect) -> Unit,
    onVideoGate: (app.silvr.film.VideoGate) -> Unit,
    onVideoWb: (Int?) -> Unit,
    onVideoSound: (Boolean) -> Unit,
    onMode: (CaptureMode) -> Unit,
    onShutter: (app.silvr.camera.ShutterSpeed) -> Unit,
    onTimer: (TimerMode) -> Unit,
    onIntervalSeconds: (Int) -> Unit,
    onIntervalShots: (Int) -> Unit,
    onWb: (Int?) -> Unit,
    onMeter: (app.silvr.gl.LumaMeterMode) -> Unit,
    onFilmFormat: (app.silvr.film.FilmFormat) -> Unit,
    onAspect: (app.silvr.settings.Aspect) -> Unit,
    onGrid: (Boolean) -> Unit,
) {
    val sheetTelemetry by telemetryFlow.collectAsState()
    if (isVideo) {
        VideoControlsSheet(
            settings = settings,
            cam = cam,
            exposureNs = sheetTelemetry.exposureNs,
            filmIso = filmIso,
            remainingSeconds = remainingSeconds,
            hasAudioPermission = hasAudioPermission,
            audioDenied = audioDenied,
            audioBlocked = audioBlocked,
            onDismiss = onDismiss,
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
    } else {
        CameraControlsSheet(
            settings = settings,
            cam = cam,
            hdrSkipped = hdrSkipped,
            exposureNs = shutterNs ?: sheetTelemetry.exposureNs,
            filmIso = filmIso,
            onDismiss = onDismiss,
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
        )
    }
}
