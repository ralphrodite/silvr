package app.silvr

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import app.silvr.ui.LocalHaptics
import app.silvr.ui.PermissionGate
import app.silvr.ui.expressive.PredictiveBackScreen
import app.silvr.ui.Space
import app.silvr.ui.rememberReducedMotion
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.os.Bundle
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.OrientationEventListener
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.silvr.ui.CameraScreen
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberCoroutineScope
import app.silvr.camera.OrientationTracker
import app.silvr.camera.toSurfaceRotation
import app.silvr.film.VideoStocks
import app.silvr.settings.SilvrSettings
import app.silvr.ui.EditorScreen
import app.silvr.ui.FilmPalette
import app.silvr.ui.RawFilesScreen
import app.silvr.ui.SettingsScreen
import app.silvr.ui.expressive.CaptureKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.silvr.ui.ViewerScreen
import app.silvr.ui.SilvrTheme

class MainActivity : ComponentActivity() {
    private lateinit var services: Services
    private var orientation: OrientationEventListener? = null
    private val orientationTracker = OrientationTracker()
    private val thermal = PowerManager.OnThermalStatusChangedListener { status ->
        statusQuality = when {
            status >= PowerManager.THERMAL_STATUS_SEVERE -> 0.65f
            status >= PowerManager.THERMAL_STATUS_MODERATE -> 0.85f
            else -> 1f
        }
        services.quality.value = minOf(statusQuality, headroomQuality)
    }
    private var statusQuality = 1f
    private var headroomQuality = 1f
    private var headroomWatch: kotlinx.coroutines.Job? = null

    /**
     * H5: the viewfinder's GPU work eases off before the phone throttles, not only once it does.
     * Warm, the film engine ran ~20% slower (render 4.0–4.3 s at 59 °C, 3.35 s at 42–48 °C), and
     * the viewfinder runs the film look on the GPU all the time. Android's forecast of how close
     * it is to throttling (1 = severe) is read every 10 s while Silvr is open.
     */
    private fun watchHeadroom() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val power = getSystemService(PowerManager::class.java) ?: return
        headroomWatch?.cancel()
        headroomWatch = lifecycleScope.launch {
            var first = true
            while (true) {
                val headroom = power.getThermalHeadroom(10)
                if (!headroom.isNaN()) {
                    val quality = when {
                        headroom >= 0.9f -> 0.75f
                        headroom >= 0.75f -> 0.9f
                        else -> 1f
                    }
                    if (first || quality != headroomQuality) Log.i("Thermal", "headroom %.2f: viewfinder at %.0f%%".format(headroom, quality * 100))
                    first = false
                    headroomQuality = quality
                    services.quality.value = minOf(statusQuality, headroomQuality)
                }
                kotlinx.coroutines.delay(10_000)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        services = Services(applicationContext)

        orientation = object : OrientationEventListener(this) {
            private var lastTiltEmitMs = 0L
            private var lastEmittedTilt: Float? = null

            override fun onOrientationChanged(degrees: Int) {
                val nowMs = SystemClock.elapsedRealtime()
                val update = orientationTracker.onSample(degrees, nowMs)
                val nextTilt = update.tiltDegrees
                val prevTilt = lastEmittedTilt
                val shouldEmitTilt = when {
                    (nextTilt == null) != (prevTilt == null) -> true
                    nextTilt == null || prevTilt == null -> false
                    kotlin.math.abs(nextTilt) <= 0.35f && kotlin.math.abs(prevTilt) > 0.35f -> true
                    nowMs - lastTiltEmitMs >= 32L && kotlin.math.abs(nextTilt - prevTilt) >= 0.15f -> true
                    else -> false
                }
                if (shouldEmitTilt) {
                    lastEmittedTilt = nextTilt
                    lastTiltEmitMs = nowMs
                    services.deviceTilt.value = nextTilt
                }
                if (update.changed || update.rotationDegrees != services.deviceRotation.value) {
                    services.deviceRotation.value = update.rotationDegrees
                    services.camera.setTargetRotation(toSurfaceRotation(update.rotationDegrees))
                }
            }
        }

        setContent {
            SilvrTheme {
                CompositionLocalProvider(LocalHaptics provides services.haptics) {
                    PermissionGate { App(services) }
                }
            }
        }
        benchmarkIfAsked(intent)
        videoTestIfAsked(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        benchmarkIfAsked(intent)
        videoTestIfAsked(intent)
    }

    /**
     * The film video test (docs/plan-video-test.md), when adb asks for it:
     * `adb shell setprop debug.silvr.video 1`, then, with Silvr's camera screen open,
     * `adb shell am start -f 0x20000000 -n app.silvr/.MainActivity --es silvr.video 1080p30 --ei silvr.seconds 300`
     * (`1080p24`, `1080p30` or `2160p30`; `--ez silvr.film false` for the no-film control; `raw24` or `raw30` for the
     * RAW recording test, logged under SilvrRaw; `--es silvr.video stop` ends either early). Logs under the SilvrVideo
     * tag. The property is the gate, as for [benchmarkIfAsked].
     */
    private fun videoTestIfAsked(intent: Intent?) {
        val value = intent?.getStringExtra("silvr.video") ?: return
        intent.removeExtra("silvr.video")
        val allowed = runCatching {
            Runtime.getRuntime().exec(arrayOf("getprop", "debug.silvr.video")).inputStream.bufferedReader().readText().trim() == "1"
        }.getOrDefault(false)
        if (!allowed) return
        if (value.trim().equals("stop", ignoreCase = true)) {
            services.camera.stopVideoTest()
            return
        }
        // `develop`: develop a RAW test clip on the phone into Movies/Silvr (docs/plan-raw-video-develop.md):
        // `--es silvr.clip <file in raw-test/>` (default the newest), `--ei silvr.frames N`, `--es silvr.film <id>`,
        // `--es silvr.gate <mm>`; for timing runs (docs/plan-faster-clip-develop.md) `--ez silvr.overlap false` (one frame
        // at a time), `--ez silvr.prefetch false`, `--ez silvr.checksum true` (each frame's CRC, to compare runs),
        // `--ez silvr.profile true` (each GPU stage's time) and `--ei silvr.pool_mib N` (negs keeps N MiB of GPU
        // buffers between frames instead of 64). Logs under SilvrClip.
        if (value.trim().equals("develop", ignoreCase = true)) {
            developClip(intent)
            return
        }
        // `raw24` / `raw30`: the RAW recording test (docs/plan-video-test.md, test 3), 60 s unless told.
        app.silvr.camera.VideoTest.parseRaw(value)?.let { fps ->
            services.camera.startRawTest(fps, seconds = intent.getIntExtra("silvr.seconds", 60).coerceIn(5, 600))
            return
        }
        val mode = app.silvr.camera.VideoTest.parse(value)
        if (mode == null) {
            android.util.Log.w("SilvrVideo", "video test: unknown mode '$value' (1080p24, 1080p30, 2160p30, raw24, raw30 or stop)")
            return
        }
        services.camera.startVideoTest(
            mode,
            seconds = intent.getIntExtra("silvr.seconds", 300).coerceIn(5, 1800),
            film = intent.getBooleanExtra("silvr.film", true),
            // `--es silvr.hdr hlg` (or hlg-yuv): record from a 10-bit HLG stream.
            hdr = app.silvr.camera.PreviewHdr.parse(intent.getStringExtra("silvr.hdr")),
        )
    }

    /**
     * H4's timing run on the newest shot with a RAW, when adb asks for it:
     * `adb shell setprop debug.silvr.bench 1`, then
     * `adb shell am start -f 0x20000000 -n app.silvr/.MainActivity --es silvr.bench 0,64,128,256 --ei silvr.rounds 3`
     * (add `--ez silvr.profile true` for each GPU stage's time).
     * The property is the gate: debug.* properties can be set from adb, not by apps.
     */
    private fun benchmarkIfAsked(intent: Intent?) {
        val caps = intent?.getStringExtra("silvr.bench") ?: return
        intent.removeExtra("silvr.bench")
        val allowed = runCatching {
            Runtime.getRuntime().exec(arrayOf("getprop", "debug.silvr.bench")).inputStream.bufferedReader().readText().trim() == "1"
        }.getOrDefault(false)
        if (!allowed) return
        val shot = services.roll.shots().firstOrNull { it.hasRaw } ?: return
        services.developer.benchmark(
            shot, caps.split(',').mapNotNull { it.trim().toIntOrNull() }, intent.getIntExtra("silvr.rounds", 3),
            profile = intent.getBooleanExtra("silvr.profile", false),
        )
    }

    private var clipDevelop: kotlinx.coroutines.Job? = null

    /** The RAW clip develop (see [videoTestIfAsked]): one at a time, stopping if Silvr leaves the screen. */
    private fun developClip(intent: Intent) {
        if (clipDevelop?.isActive == true) {
            android.util.Log.w("SilvrClip", "clip develop: one is already running")
            return
        }
        val dir = java.io.File(getExternalFilesDir(null) ?: cacheDir, "raw-test")
        val clip = intent.getStringExtra("silvr.clip")?.let { java.io.File(dir, it) }
            ?: dir.listFiles { f -> f.name.endsWith(".slvraw") }?.maxByOrNull { it.lastModified() }
        if (clip == null || !clip.isFile) {
            android.util.Log.w("SilvrClip", "clip develop: no clip in ${dir.path}")
            return
        }
        val options = app.silvr.capture.ClipDeveloper.Options(
            film = intent.getStringExtra("silvr.film") ?: "kodak_vision3_500t",
            gateMm = intent.getStringExtra("silvr.gate")?.toFloatOrNull() ?: 24.9f,
            maxFrames = intent.getIntExtra("silvr.frames", 0).takeIf { it > 0 },
            overlap = intent.getBooleanExtra("silvr.overlap", true),
            prefetch = intent.getBooleanExtra("silvr.prefetch", true),
            checksums = intent.getBooleanExtra("silvr.checksum", false),
            profile = intent.getBooleanExtra("silvr.profile", false),
            poolMib = intent.getIntExtra("silvr.pool_mib", 0).takeIf { it > 0 },
        )
        val developer = app.silvr.capture.ClipDeveloper(applicationContext, services.engine, services.store) { services.developer.catalog() }
        clipDevelop = lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                developer.develop(clip, options) { lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) }
            }.onFailure { android.util.Log.w("SilvrClip", "clip develop failed", it) }
        }
    }

    override fun onStart() {
        super.onStart()
        services.shown()
    }

    override fun onResume() {
        super.onResume()
        orientationTracker.reset(services.deviceRotation.value)
        orientation?.enable()
        services.camera.setTargetRotation(toSurfaceRotation(services.deviceRotation.value))
        getSystemService(PowerManager::class.java)?.addThermalStatusListener(thermal)
        watchHeadroom()
    }

    override fun onPause() {
        headroomWatch?.cancel()
        orientation?.disable()
        getSystemService(PowerManager::class.java)?.removeThermalStatusListener(thermal)
        super.onPause()
    }

    override fun onStop() {
        services.hidden()
        super.onStop()
    }

    override fun onDestroy() {
        services.release(finishing = isFinishing)
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val shutterKey = keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_CAMERA
        if (shutterKey && services.shutterKey.subscriptionCount.value > 0) {
            if (event.repeatCount == 0) services.shutterKey.tryEmit(Unit)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}

/** The camera; the roll in the viewer; the editor on one shot. Back steps out one level. */
@Composable
private fun App(s: Services) {
    val settings by s.settings.settings.collectAsState(initial = SilvrSettings())
    // Here, not in a screen: the switch is in Settings, and it applies to every screen at once.
    SideEffect { s.haptics.enabled = settings.haptics }
    val stocks by s.stocks.collectAsState()
    var viewing by rememberSaveable { mutableStateOf<String?>(null) }
    var openViewerInGrid by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    var rawFilesOpen by rememberSaveable { mutableStateOf(false) }
    // Here, not in CameraScreen: the camera screen leaves composition while the viewer is open.
    var frontCamera by rememberSaveable { mutableStateOf(false) }
    var captureKind by rememberSaveable { mutableStateOf(CaptureKind.Photo) }
    var viewerFilmId by rememberSaveable { mutableStateOf<String?>(null) }
    var editorFilmId by rememberSaveable { mutableStateOf<String?>(null) }
    var cameraOverlayOpen by remember { mutableStateOf(false) }
    // Looked up when the edited shot changes, not on every recomposition (it checks the disk).
    val edited = remember(editing) { editing?.let { s.roll.get(it) } }
    val appScope = rememberCoroutineScope()
    // What a screen leaving shows while it animates out (its state is already cleared).
    var lastEdited by remember { mutableStateOf(edited) }
    if (edited != null) lastEdited = edited
    var lastViewing by remember { mutableStateOf(viewing) }
    if (viewing != null) lastViewing = viewing
    val screen = when {
        settingsOpen && rawFilesOpen -> Screen.RawFiles
        settingsOpen -> Screen.Settings
        edited != null -> Screen.Editor
        viewing != null -> Screen.Viewer
        else -> Screen.Camera
    }
    if (screen != Screen.Camera && cameraOverlayOpen) cameraOverlayOpen = false
    val immersive = screen == Screen.Camera && !cameraOverlayOpen
    val view = LocalView.current
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(immersive, windowFocused) {
        if (!windowFocused) return@LaunchedEffect
        val window = view.context.findActivity()?.window ?: return@LaunchedEffect
        val controller = WindowCompat.getInsetsController(window, view)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (immersive) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }
    val cameraFilmId = if (captureKind == CaptureKind.Video) {
        settings.videoStockId ?: VideoStocks.DEFAULT_STOCK_ID
    } else {
        settings.stockId ?: s.defaultStock.id
    }
    val activeFilmId = when (screen) {
        Screen.Editor -> editorFilmId ?: settings.stockId ?: s.defaultStock.id
        Screen.Viewer -> viewerFilmId ?: settings.stockId ?: s.defaultStock.id
        Screen.Camera, Screen.Settings, Screen.RawFiles -> cameraFilmId
    }
    val activeFilmTheme = remember(activeFilmId, stocks) {
        stocks.firstOrNull { it.id == activeFilmId }?.let { FilmPalette.forStock(it) }
            ?: FilmPalette.forId(activeFilmId)
    }
    val distance = with(LocalDensity.current) { Space.x16.roundToPx() }
    var rootSize by remember { mutableStateOf(IntSize.Zero) }
    var thumbRect by remember { mutableStateOf<Rect?>(null) }
    var editorSwitchStep by remember { mutableIntStateOf(0) }
    val thumbOrigin = remember(thumbRect, rootSize) { thumbTransformOrigin(thumbRect, rootSize) }
    val thermalQuality by s.quality.collectAsState()
    val reducedMotion = rememberReducedMotion()
    SilvrTheme(
        filmTheme = activeFilmTheme,
        thermalQuality = thermalQuality,
        reduceGlassEffects = settings.reduceGlassEffects,
    ) {
        val spatialFloat = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.defaultSpatialSpec()
        val spatialOffset = if (reducedMotion) snap<IntOffset>() else MaterialTheme.motionScheme.defaultSpatialSpec()
        val effectsFloat = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.fastEffectsSpec()
        val containerFade = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.defaultEffectsSpec()
        Box(
            Modifier
                .fillMaxSize()
                .onSizeChanged { rootSize = it },
        ) {
            AnimatedContent(
                screen,
                transitionSpec = {
                    when {
                        initialState == Screen.Camera && targetState == Screen.Viewer ->
                            ContentTransform(
                                targetContentEnter = (
                                    if (reducedMotion) fadeIn(containerFade)
                                    else scaleIn(spatialFloat, initialScale = 0.18f, transformOrigin = thumbOrigin) + fadeIn(containerFade)
                                ),
                                initialContentExit = fadeOut(containerFade),
                                targetContentZIndex = 1f,
                            )
                        initialState == Screen.Viewer && targetState == Screen.Camera ->
                            ContentTransform(
                                targetContentEnter = fadeIn(containerFade),
                                initialContentExit = (
                                    if (reducedMotion) fadeOut(containerFade)
                                    else scaleOut(spatialFloat, targetScale = 0.18f, transformOrigin = thumbOrigin) + fadeOut(containerFade)
                                ),
                                targetContentZIndex = 0f,
                            )
                        else -> {
                            val forward = targetState.ordinal > initialState.ordinal
                            ContentTransform(
                                targetContentEnter = (
                                    if (reducedMotion) fadeIn(effectsFloat)
                                    else slideInHorizontally(spatialOffset) { if (forward) distance else -distance } +
                                        scaleIn(spatialFloat, initialScale = 0.97f) +
                                        fadeIn(effectsFloat)
                                ),
                                initialContentExit = (
                                    if (reducedMotion) fadeOut(effectsFloat)
                                    else slideOutHorizontally(spatialOffset) { if (forward) -distance else distance } +
                                        scaleOut(spatialFloat, targetScale = 0.97f) +
                                        fadeOut(effectsFloat)
                                ),
                                targetContentZIndex = if (forward) 1f else 0f,
                            )
                        }
                    }
                },
                label = "screen",
            ) { target ->
            when (target) {
                Screen.Settings, Screen.RawFiles -> {
                    LaunchedEffect(Unit) { s.camera.unbind() }
                    val scope = rememberCoroutineScope()
                    if (target == Screen.RawFiles) {
                        PredictiveBackScreen(onBack = { rawFilesOpen = false }) {
                            RawFilesScreen(s.roll, s.haptics, onBack = { rawFilesOpen = false })
                        }
                    } else {
                        PredictiveBackScreen(onBack = { settingsOpen = false }) {
                            SettingsScreen(
                                settings, s.haptics,
                                onChange = { transform -> scope.launch { s.settings.update(transform) } },
                                onBack = { settingsOpen = false },
                                roll = s.roll,
                                stocks = stocks,
                                defaultStock = s.defaultStock,
                                onRawFiles = { rawFilesOpen = true },
                            )
                        }
                    }
                }
                Screen.Editor -> {
                    val shot = lastEdited ?: return@AnimatedContent
                    LaunchedEffect(Unit) { s.camera.unbind() }
                    // Keyed directly on shot.id (never AnimatedContent) so only one EditorScreen
                    // and EditorRenderer exist at a time on the shared scratch dir and no state
                    // leaks between shots; slide the incoming shot from the swipe direction only.
                    key(shot.id) {
                        val slideDir = remember {
                            if (reducedMotion || editorSwitchStep == 0) 0 else if (editorSwitchStep > 0) 1 else -1
                        }
                        val enterOffset = remember { Animatable(slideDir * distance.toFloat()) }
                        val enterAlpha = remember { Animatable(if (slideDir == 0) 1f else 0f) }
                        LaunchedEffect(Unit) {
                            editorSwitchStep = 0
                            if (slideDir != 0) {
                                launch { enterOffset.animateTo(0f, spatialFloat) }
                                enterAlpha.animateTo(1f, effectsFloat)
                            }
                        }
                        Box(
                            Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    translationX = enterOffset.value
                                    alpha = enterAlpha.value
                                },
                        ) {
                            PredictiveBackScreen(onBack = { viewing = shot.id; editing = null; editorFilmId = null; editorSwitchStep = 0 }) {
                                EditorScreen(
                                    s,
                                    shot,
                                    onBack = { viewing = shot.id; editing = null; editorFilmId = null; editorSwitchStep = 0 },
                                    onSwitch = { step ->
                                        // Lists the roll and reads every shot.json: off the main thread.
                                        appScope.launch {
                                            val next = withContext(Dispatchers.IO) {
                                                val shots = s.roll.shots().filter { candidate ->
                                                    val info = candidate.read()
                                                    candidate.source != null && info != null && info.clip == null
                                                }.reversed()
                                                shots.getOrNull(shots.indexOfFirst { it.id == shot.id } + step)
                                            }
                                            if (next != null && editing == shot.id) {
                                                editorSwitchStep = step
                                                editing = next.id
                                            }
                                        }
                                    },
                                    onFilmChange = { editorFilmId = it },
                                )
                            }
                        }
                    }
                }
                Screen.Viewer -> {
                    val id = lastViewing ?: return@AnimatedContent
                    LaunchedEffect(Unit) { s.camera.unbind() }
                    PredictiveBackScreen(onBack = { viewing = null; openViewerInGrid = false; viewerFilmId = null }) {
                        ViewerScreen(
                            s,
                            id,
                            onBack = { viewing = null; openViewerInGrid = false; viewerFilmId = null },
                            onEdit = { editing = it.id },
                            onPage = { viewing = it },
                            onFilmChange = { viewerFilmId = it },
                            startInGrid = openViewerInGrid,
                        )
                    }
                }
                Screen.Camera -> CameraScreen(
                    s,
                    onEdit = { openViewerInGrid = false; viewing = it.id },
                    onSettings = { settingsOpen = true },
                    front = frontCamera,
                    onFrontChange = { frontCamera = it },
                    onThumbPositioned = { thumbRect = it },
                    onRoll = { openViewerInGrid = true; viewing = it.id },
                    onFullScreenOverlayChange = { cameraOverlayOpen = it },
                    captureKind = captureKind,
                    onCaptureKind = { captureKind = it },
                )
            }
            }
        }
    }
}

/**
 * Transform origin for the Camera → Viewer container zoom, computed from the live bottom-right
 * `LastShotButton` bounds inside [rootSize] (falling back to the deck's bottom-right corner).
 */
internal fun thumbTransformOrigin(thumbRect: Rect?, rootSize: IntSize): TransformOrigin {
    if (thumbRect == null || rootSize.width <= 0 || rootSize.height <= 0) {
        return TransformOrigin(0.83f, 0.87f)
    }
    return TransformOrigin(
        pivotFractionX = (thumbRect.center.x / rootSize.width).coerceIn(0f, 1f),
        pivotFractionY = (thumbRect.center.y / rootSize.height).coerceIn(0f, 1f),
    )
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private enum class Screen { Camera, Viewer, Editor, Settings, RawFiles }
