package app.silvr.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.core.graphics.get
import androidx.exifinterface.media.ExifInterface
import app.silvr.Services
import app.silvr.capture.Developer
import app.silvr.capture.Shot
import app.silvr.capture.ShotInfo
import app.silvr.engine.NegsCatalog
import app.silvr.film.Border
import app.silvr.film.BUILT_IN_PRESETS
import app.silvr.film.ColorFilter
import app.silvr.film.EditorAutoEdit
import app.silvr.film.EditorSceneAnalysis
import app.silvr.film.EditorSceneAnalyzer
import app.silvr.film.FILM_MAKERS
import app.silvr.film.FilmLibrary
import app.silvr.film.SceneStockAdvisor
import app.silvr.glass.adaptiveGlass
import app.silvr.ui.expressive.DevelopIndicator
import app.silvr.ui.expressive.SilvrDialog
import app.silvr.ui.expressive.SilvrFloatingToolbar
import app.silvr.ui.expressive.SilvrScreen
import app.silvr.ui.expressive.SilvrTopBar
import app.silvr.ui.expressive.StatusPill
import app.silvr.ui.expressive.StatusTone
import app.silvr.ui.expressive.ToolbarItem
import java.util.Locale
import androidx.compose.ui.text.style.TextAlign
import app.silvr.film.FilmFormat
import app.silvr.film.Recipe
import app.silvr.film.RecipeCodec
import app.silvr.film.UserRecipe
import app.silvr.film.LabWhiteBalance
import app.silvr.film.WhiteBalance
import app.silvr.settings.Aspect
import app.silvr.settings.SilvrSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal fun clampEditorPan(x: Float, y: Float, width: Float, height: Float, scale: Float): Offset {
    if (scale <= 1f || width <= 0f || height <= 0f) return Offset.Zero
    val mx = width * (scale - 1f) / 2f
    val my = height * (scale - 1f) / 2f
    return Offset(x.coerceIn(-mx, mx), y.coerceIn(-my, my))
}

internal fun editorStatusTone(
    hasError: Boolean,
    pickingNeutral: Boolean,
    autoEditing: Boolean,
    autoExposing: Boolean,
    showingStyleWarning: Boolean,
): StatusTone = when {
    hasError -> StatusTone.Error
    autoEditing || autoExposing || pickingNeutral -> StatusTone.Accent
    showingStyleWarning -> StatusTone.Caution
    else -> StatusTone.Neutral
}

internal fun NegsCatalog.Profile.group() = filmType(bw, positive, cine)

internal fun NegsCatalog.Profile.shortName() = name.substringAfter(' ', name)

internal fun stockLabel(name: String): Pair<String, String> {
    val cleaned = name
        .replace(" Negative Film", "").replace(" Film", "").replace(" Professional", "")
        .replace("(experimental)", "exp.").replace("(infrared)", "IR")
    var words = cleaned.split(' ').filter { it.isNotBlank() }
    fun startsWithNumber(w: String) = w.firstOrNull()?.isDigit() == true
    if (words.size > 1 && words[0].lowercase() in FILM_MAKERS && !startsWithNumber(words[1])) words = words.drop(1)
    val number = words.indexOfFirst(::startsWithNumber)
    return when {
        number > 0 -> words.take(number).joinToString(" ") to words.drop(number).joinToString(" ")
        words.size > 1 -> words.dropLast(1).joinToString(" ") to words.last()
        else -> words.joinToString(" ") to ""
    }
}

internal fun defaultKelvinFor(wb: WhiteBalance): Float = when (wb) {
    WhiteBalance.Lab -> LabWhiteBalance.FILM_BALANCE_K
    WhiteBalance.AsShot -> 5500f
    WhiteBalance.Daylight -> 6500f
    WhiteBalance.Tungsten -> 2850f
    WhiteBalance.Custom -> 5500f
}

internal data class NeutralWbState(
    val mode: WhiteBalance,
    val temperature: Float,
    val tint: Float,
)

internal data class NeutralSample<T>(
    val image: T,
    val wb: NeutralWbState,
)

/**
 * Picks the image and the exact white-balance state that produced it for the "Grey" eyedropper.
 * On RAW-only shots (`!hasCameraJpeg`), prefers the unprocessed linear RAW reference paired with
 * its own decoded [cameraImageWb]; otherwise uses the rendered [preview] paired with
 * [previewRecipe]'s WB so rapid taps never double-apply a shift from a stale frame. [wbOf] is
 * the white balance a recipe develops with (Lab resolved to its Custom values).
 */
internal fun <T> resolveNeutralSample(
    hasCameraJpeg: Boolean,
    cameraImage: T?,
    cameraImageWb: NeutralWbState?,
    preview: T?,
    previewRecipe: Recipe?,
    fallbackRecipe: Recipe,
    wbOf: (Recipe) -> NeutralWbState = { NeutralWbState(it.whiteBalance, it.temperature, it.wbTint) },
): NeutralSample<T>? {
    if (!hasCameraJpeg && cameraImage != null && cameraImageWb != null) {
        return NeutralSample(cameraImage, cameraImageWb)
    }
    if (preview != null) {
        return NeutralSample(preview, wbOf(previewRecipe ?: fallbackRecipe))
    }
    return null
}

internal fun solveNeutralWhiteBalance(
    r: Double,
    g: Double,
    b: Double,
    currentMode: WhiteBalance,
    currentTemp: Float,
    currentTint: Float,
): Pair<Float, Float> {
    val safeR = r.coerceAtLeast(1.0)
    val safeG = g.coerceAtLeast(1.0)
    val safeB = b.coerceAtLeast(1.0)
    val baseTemp = if (currentMode == WhiteBalance.Custom) currentTemp else defaultKelvinFor(currentMode)
    val baseTint = if (currentMode == WhiteBalance.Custom) currentTint else 1f
    val tempDelta = (ln(safeB / safeR) * 1400.0).toFloat()
    val nextTemp = (((baseTemp + tempDelta) / 50f).roundToInt() * 50f).coerceIn(2000f, 12000f)
    val nextTint = (((baseTint * (safeR + safeB) / (2.0 * safeG)).toFloat() * 100f).roundToInt() / 100f).coerceIn(0.5f, 2f)
    return nextTemp to nextTint
}

internal fun mapFramedPhotoTapToBitmap(
    nx: Float,
    ny: Float,
    bitmapWidth: Int,
    bitmapHeight: Int,
    aspect: Aspect,
    straightenDeg: Float = 0f,
    zoomCrop: Float = 1f,
): Pair<Int, Int>? {
    if (bitmapWidth <= 0 || bitmapHeight <= 0) return null
    if (nx !in 0f..1f || ny !in 0f..1f) return null
    val portrait = bitmapHeight >= bitmapWidth
    val ratio = if (portrait) min(aspect.portrait, 1f / aspect.portrait) else max(aspect.portrait, 1f / aspect.portrait)
    val current = bitmapWidth.toFloat() / bitmapHeight.toFloat()
    val (cropW, cropH) = if (ratio < current) ratio / current to 1f else 1f to current / ratio
    val zoom = zoomCrop.coerceAtLeast(1f) * if (straightenDeg == 0f) 1f else {
        1f / Developer.straightenScale(bitmapWidth, bitmapHeight, cropW, cropH, straightenDeg)
    }
    val dx = (nx - 0.5f) * (cropW * bitmapWidth) / zoom
    val dy = (ny - 0.5f) * (cropH * bitmapHeight) / zoom
    val rad = Math.toRadians(straightenDeg.toDouble())
    val c = cos(rad).toFloat()
    val s = sin(rad).toFloat()
    val srcDx = dx * c + dy * s
    val srcDy = -dx * s + dy * c
    val px = (bitmapWidth * 0.5f + srcDx).roundToInt().coerceIn(0, bitmapWidth - 1)
    val py = (bitmapHeight * 0.5f + srcDy).roundToInt().coerceIn(0, bitmapHeight - 1)
    return px to py
}

private data class LoadedEditorShot(
    val info: ShotInfo,
    val hasRaw: Boolean,
    val hasCameraJpeg: Boolean,
)

@Composable
fun EditorScreen(
    s: Services,
    shot: Shot,
    onBack: () -> Unit,
    onSwitch: (Int) -> Unit = {},
    onFilmChange: (String) -> Unit = {},
) {
    var loadedShot by remember(shot) { mutableStateOf<LoadedEditorShot?>(null) }
    var shotChecked by remember(shot) { mutableStateOf(false) }
    LaunchedEffect(shot) {
        loadedShot = withContext(Dispatchers.IO) {
            val info = shot.read()
            val hasRaw = shot.hasRaw
            val hasCameraJpeg = shot.cameraJpeg.length() > 0
            if (info != null && (hasRaw || hasCameraJpeg)) LoadedEditorShot(info, hasRaw, hasCameraJpeg) else null
        }
        shotChecked = true
    }
    var catalog by remember { mutableStateOf<NegsCatalog?>(null) }
    var failed by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        runCatching { s.developer.catalog() }.onSuccess { catalog = it }.onFailure { failed = it.message ?: "The image engine didn't start." }
    }
    val loaded = loadedShot
    val cat = catalog
    if (loaded == null || cat == null) {
        val gone = shotChecked && loaded == null
        SilvrScreen(
            containerColor = SilvrColors.photoMatte,
            contentColor = SilvrColors.onPhotoMatte,
            topBar = {
                SilvrTopBar(
                    title = "Darkroom",
                    onBack = onBack,
                    containerColor = SilvrColors.photoMatte,
                    contentColor = SilvrColors.onPhotoMatte,
                )
            },
        ) { innerPadding ->
            Box(
                Modifier
                    .fillMaxSize()
                    .background(SilvrColors.photoMatte)
                    .padding(innerPadding)
                    .padding(Space.x6),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(Space.x3),
                ) {
                    if (!gone && failed == null) {
                        DevelopIndicator()
                    }
                    Text(
                        when {
                            gone -> "This photo can't be edited."
                            failed != null -> failed ?: "The darkroom didn't start."
                            else -> "Starting darkroom…"
                        },
                        color = SilvrColors.onPhotoMatteVariant,
                        style = MaterialTheme.typography.bodyLarge,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
        return
    }
    Editor(s, shot, loaded.info, loaded.hasRaw, loaded.hasCameraJpeg, cat, onBack, onSwitch, onFilmChange)
}

@Composable
private fun Editor(
    s: Services,
    shot: Shot,
    info: ShotInfo,
    hasRaw: Boolean,
    hasCameraJpeg: Boolean,
    catalog: NegsCatalog,
    onBack: () -> Unit,
    onSwitch: (Int) -> Unit,
    onFilmChange: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val savedRecipes by s.recipes.recipes.collectAsState()
    val allStocks by s.stocks.collectAsState()
    val appSettings by s.settings.settings.collectAsState(initial = SilvrSettings())

    val renderer = remember(shot) { EditorRenderer(s.engine, catalog, shot) }
    DisposableEffect(renderer) {
        val job = renderer.start(scope)
        onDispose { job.cancel() }
    }
    var cameraImage by remember { mutableStateOf<ImageBitmap?>(null) }
    var cameraImageWb by remember { mutableStateOf<NeutralWbState?>(null) }
    LaunchedEffect(shot, hasCameraJpeg) { if (hasCameraJpeg) cameraImage = withContext(Dispatchers.IO) { renderer.cameraImage() } }

    var advisorOpen by remember(shot) { mutableStateOf(false) }
    var sceneAnalysis by remember(shot) { mutableStateOf<EditorSceneAnalysis?>(null) }
    var developedExif by remember(shot) { mutableStateOf<ExifInterface?>(null) }
    var metadataReady by remember(shot) { mutableStateOf(false) }
    var rawPixelsAnalyzed by remember(shot) { mutableStateOf(false) }
    val needsPixelRefinement = info.scene == null || !info.scene.toneMeasured
    LaunchedEffect(shot, info, hasCameraJpeg) {
        val devExif = withContext(Dispatchers.IO) {
            info.developed?.let { uri ->
                runCatching { context.contentResolver.openInputStream(uri)?.use { ExifInterface(it) } }.getOrNull()
            }
        }
        val initial = withContext(Dispatchers.IO) {
            EditorSceneAnalyzer.analyzeFromMetadataAndTone(shot, info, devExif)
        }
        developedExif = devExif
        sceneAnalysis = initial
        metadataReady = true
        if (needsPixelRefinement && hasCameraJpeg) {
            val refined = withContext(Dispatchers.IO) {
                val measured = EditorSceneAnalyzer.analyzeCameraJpeg(shot.cameraJpeg, detectFaces = info.scene == null)
                    ?: return@withContext null
                EditorSceneAnalyzer.analyzeFromMetadataAndTone(
                    shot = shot,
                    info = info,
                    developedExif = devExif,
                    pixelTone = measured.first,
                    detectedFaces = measured.second,
                )
            }
            if (refined != null) sceneAnalysis = refined
        }
    }
    if (!hasCameraJpeg && needsPixelRefinement) {
        LaunchedEffect(shot, cameraImage, metadataReady, rawPixelsAnalyzed) {
            val img = cameraImage ?: return@LaunchedEffect
            if (!metadataReady || rawPixelsAnalyzed) return@LaunchedEffect
            val refined = withContext(Dispatchers.Default) {
                val (tone, faces) = EditorSceneAnalyzer.analyzeBitmapToneAndFaces(
                    img.asAndroidBitmap(),
                    detectFaces = info.scene == null,
                )
                EditorSceneAnalyzer.analyzeFromMetadataAndTone(
                    shot = shot,
                    info = info,
                    developedExif = developedExif,
                    pixelTone = tone,
                    detectedFaces = faces,
                )
            }
            rawPixelsAnalyzed = true
            if (refined != null) sceneAnalysis = refined
        }
    }

    val baseline = remember(shot) {
        Recipe(film = info.recipe.film, aspect = info.recipe.aspect, format = info.recipe.format, zoom = info.recipe.zoom)
    }
    var saved by remember { mutableStateOf(info.recipe) }
    var committed by remember { mutableStateOf(info.recipe) }
    var recipe by remember { mutableStateOf(info.recipe) }
    val undo = remember { mutableStateListOf<Recipe>() }
    val redo = remember { mutableStateListOf<Recipe>() }
    var comparing by remember { mutableStateOf(false) }
    var pickingNeutral by remember { mutableStateOf(false) }
    var autoExposing by remember(shot) { mutableStateOf(false) }
    var autoEditing by remember(shot) { mutableStateOf(false) }
    var preAutoRecipe by remember(shot) { mutableStateOf<Recipe?>(null) }
    var autoAppliedRecipe by remember(shot) { mutableStateOf<Recipe?>(null) }
    var looksOpen by remember { mutableStateOf(false) }
    var paperOpen by remember { mutableStateOf(false) }
    var saveRecipeOpen by remember { mutableStateOf(false) }
    var keepBalance by rememberSaveable { mutableStateOf(true) }

    // What the ticker says for a few seconds: saving, auto exposure's result, recipes copied.
    var message by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(message) {
        if (message != null) {
            delay(3000)
            message = null
        }
    }
    fun say(text: String) {
        message = text
    }

    // Synchronize the active film stock with the activity-level adaptive SilvrTheme.
    LaunchedEffect(recipe.film) { onFilmChange(recipe.film) }

    if (!hasCameraJpeg) {
        LaunchedEffect(shot, recipe.whiteBalance, recipe.temperature, recipe.wbTint, recipe.rating) {
            val reqRecipe = recipe
            snapshotFlow { renderer.preview != null && !renderer.rendering }.first { it }
            delay(500)
            renderer.rawImage(reqRecipe)?.let { img ->
                cameraImage = img
                cameraImageWb = renderer.developedWhiteBalance(reqRecipe)
            }
        }
    }

    var leaving by remember { mutableStateOf<(() -> Unit)?>(null) }

    LaunchedEffect(renderer) {
        renderer.setThumbnailLook(recipe)
        renderer.request(recipe, quick = false)
    }

    fun change(next: Recipe) {
        recipe = next
        renderer.request(next, quick = true)
    }

    fun commit(next: Recipe = recipe) {
        if (next != committed) {
            undo.add(committed)
            redo.clear()
            committed = next
        }
        recipe = next
        renderer.request(next, quick = false)
        renderer.setThumbnailLook(next)
    }

    fun restore(to: Recipe) {
        committed = to
        recipe = to
        renderer.request(to, quick = false)
        renderer.setThumbnailLook(to)
    }

    fun save(afterwards: () -> Unit = {}) {
        val toSave = committed
        scope.launch {
            val ok = withContext(NonCancellable + Dispatchers.IO) {
                val updated = shot.update { it.copy(recipe = toSave, error = null, needsDevelop = true) } != null
                if (updated) {
                    markShotThumbnailEdited(shot.id)
                    s.developer.develop(shot) { uri ->
                        scope.launch { say(if (uri != null) "Saved to Pictures/Silvr" else "This photo couldn't be saved") }
                    }
                }
                updated
            }
            if (!ok) return@launch
            saved = toSave
            s.haptics.confirm()
            say("Saving")
            afterwards()
        }
    }

    fun leave(then: () -> Unit) {
        if (committed != saved) leaving = then else then()
    }

    val positive = catalog.positive(recipe.film)
    val raw = hasRaw && !(recipe.fromCameraJpeg && hasCameraJpeg)

    var tab by rememberSaveable { mutableStateOf(EditTab.Adjust) }
    var panelOpen by rememberSaveable { mutableStateOf(true) }
    var toolMode by rememberSaveable { mutableStateOf<String?>(null) }
    var hint by remember { mutableStateOf(true) }
    BackHandler(enabled = committed != saved || pickingNeutral) {
        if (pickingNeutral) pickingNeutral = false else leave(onBack)
    }
    LaunchedEffect(Unit) {
        delay(3500)
        hint = false
    }

    fun pickNeutral(nx: Float, ny: Float) {
        val sample = resolveNeutralSample(
            hasCameraJpeg = hasCameraJpeg,
            cameraImage = cameraImage,
            cameraImageWb = cameraImageWb,
            preview = renderer.preview,
            previewRecipe = renderer.previewRecipe,
            fallbackRecipe = recipe,
            wbOf = renderer::developedWhiteBalance,
        ) ?: return
        val bmp = sample.image.asAndroidBitmap()
        val (px, py) = mapFramedPhotoTapToBitmap(
            nx = nx,
            ny = ny,
            bitmapWidth = bmp.width,
            bitmapHeight = bmp.height,
            aspect = recipe.aspect,
            straightenDeg = recipe.straighten,
            zoomCrop = recipe.zoomCrop(raw),
        ) ?: return
        val radius = 6
        var rSum = 0.0
        var gSum = 0.0
        var bSum = 0.0
        var n = 0
        for (yy in max(0, py - radius)..min(bmp.height - 1, py + radius)) {
            for (xx in max(0, px - radius)..min(bmp.width - 1, px + radius)) {
                val p = bmp[xx, yy]
                rSum += ((p ushr 16) and 0xFF).coerceAtLeast(1)
                gSum += ((p ushr 8) and 0xFF).coerceAtLeast(1)
                bSum += (p and 0xFF).coerceAtLeast(1)
                n++
            }
        }
        if (n == 0) return
        val (nextTemp, nextTint) = solveNeutralWhiteBalance(
            r = rSum / n,
            g = gSum / n,
            b = bSum / n,
            currentMode = sample.wb.mode,
            currentTemp = sample.wb.temperature,
            currentTint = sample.wb.tint,
        )
        pickingNeutral = false
        commit(recipe.copy(whiteBalance = WhiteBalance.Custom, temperature = nextTemp, wbTint = nextTint))
        s.haptics.selection()
    }

    fun autoStraighten() {
        val bmp = renderer.preview?.asAndroidBitmap() ?: return
        scope.launch {
            val deg = withContext(Dispatchers.Default) { estimateTilt(bmp) }
            val snapped = (deg * 10f).roundToInt() / 10f
            commit(recipe.copy(straighten = snapped.coerceIn(-10f, 10f)))
            s.haptics.selection()
        }
    }

    fun slide(
        key: String,
        label: String,
        icon: Int,
        value: Float,
        text: String,
        range: ClosedFloatingPointRange<Float>,
        default: Float,
        step: Float = 0.05f,
        live: Boolean = true,
        actionLabel: String? = null,
        actionActive: Boolean = false,
        onAction: (() -> Unit)? = null,
        set: (Float) -> Recipe,
    ) = Tool.Slide(
        key,
        label,
        icon,
        value,
        text,
        range,
        default,
        step,
        actionLabel,
        actionActive,
        onAction,
        onChange = { v -> if (live) change(set(v)) else recipe = set(v) },
        onDone = { commit() },
    )

    val adjustTools = buildList {
        if (hasRaw && hasCameraJpeg) {
            add(
                Tool.Choice("source", "Source", Symbol.Raw.res, listOf("RAW", "Camera JPEG"), if (recipe.fromCameraJpeg) 1 else 0) { i ->
                    commit(recipe.copy(fromCameraJpeg = i == 1))
                },
            )
        }
        add(
            slide(
                "exposure",
                "Exposure",
                Symbol.Exposure.res,
                recipe.rating,
                formatEv(recipe.rating) + " EV",
                -3f..3f,
                0f,
                step = 0.1f,
                actionLabel = "Meter",
                actionActive = autoExposing,
                onAction = {
                    if (autoExposing || autoEditing) return@slide
                    val startFilm = recipe.film
                    val startJpeg = recipe.fromCameraJpeg
                    pickingNeutral = false
                    autoExposing = true
                    s.haptics.selection()
                    scope.launch {
                        try {
                            renderer.placeAutoExposure(recipe).fold(
                                onSuccess = { placement ->
                                    if (recipe.film == startFilm && recipe.fromCameraJpeg == startJpeg) {
                                        commit(recipe.copy(rating = placement.ratingEv))
                                        s.haptics.confirm()
                                        val note = if (placement.highlightLimited) ", highlights kept" else ""
                                        say("Auto exposure ${formatEv(placement.ratingEv)} EV$note")
                                    }
                                },
                                onFailure = { err -> say(err.message ?: "Auto exposure isn't available") },
                            )
                        } finally {
                            autoExposing = false
                        }
                    }
                },
            ) { v ->
                recipe.copy(rating = (v * 10f).roundToInt() / 10f)
            },
        )
        if (raw) {
            add(
                Tool.Choice("wb", "White Balance", Symbol.Sun.res, WhiteBalance.entries.map { it.label }, recipe.whiteBalance.ordinal) { i ->
                    pickingNeutral = false
                    val nextMode = WhiteBalance.entries[i]
                    if (nextMode == WhiteBalance.Custom) {
                        commit(recipe.copy(whiteBalance = WhiteBalance.Custom))
                    } else {
                        commit(recipe.copy(whiteBalance = nextMode, temperature = defaultKelvinFor(nextMode), wbTint = 1f))
                    }
                },
            )
            val customWb = recipe.whiteBalance == WhiteBalance.Custom
            val shownTemp = if (customWb) recipe.temperature else defaultKelvinFor(recipe.whiteBalance)
            val defaultTemp = if (customWb) 5500f else shownTemp
            add(
                slide(
                    "temperature",
                    "Temperature",
                    Symbol.Thermometer.res,
                    shownTemp,
                    if (customWb) "${recipe.temperature.roundToInt()} K" else recipe.whiteBalance.label,
                    2000f..12000f,
                    defaultTemp,
                    step = 50f,
                    actionLabel = "Grey",
                    actionActive = pickingNeutral,
                    onAction = { pickingNeutral = !pickingNeutral; s.haptics.selection() },
                ) { v -> recipe.copy(whiteBalance = WhiteBalance.Custom, temperature = (v / 50f).roundToInt() * 50f) },
            )
            val shownTint = if (customWb) recipe.wbTint else 1f
            add(
                slide(
                    "tint",
                    "Tint",
                    Symbol.Tint.res,
                    shownTint,
                    "%.2f".format(Locale.US, shownTint),
                    0.5f..2f,
                    1f,
                    step = 0.01f,
                    actionLabel = "Grey",
                    actionActive = pickingNeutral,
                    onAction = { pickingNeutral = !pickingNeutral; s.haptics.selection() },
                ) { v -> recipe.copy(whiteBalance = WhiteBalance.Custom, wbTint = (v * 100f).roundToInt() / 100f) },
            )
        }
        if (!positive) {
            add(
                slide("warmth", "Print Warmth", Symbol.Edit.res, recipe.printWarmth, signed(recipe.printWarmth), -15f..15f, 0f, step = 1f) { v ->
                    recipe.copy(printWarmth = v.roundToInt().toFloat())
                },
            )
            add(
                slide("magenta", "Print Tint", Symbol.Tint.res, recipe.printTint, signed(recipe.printTint), -15f..15f, 0f, step = 1f) { v ->
                    recipe.copy(printTint = v.roundToInt().toFloat())
                },
            )
            add(
                slide("preflash", "Paper Preflash", Symbol.Brightness.res, recipe.preflashExposure, "%.2f".format(Locale.US, recipe.preflashExposure), 0f..0.20f, 0f, step = 0.01f) { v ->
                    recipe.copy(preflashExposure = (v * 100f).roundToInt() / 100f)
                },
            )
            add(
                slide("callier", "Condenser", Symbol.Exposure.res, recipe.callierEffect, "${(recipe.callierEffect * 100).roundToInt()}%", 0f..1f, 0f) { v ->
                    recipe.copy(callierEffect = (v * 20f).roundToInt() / 20f)
                },
            )
        }
        val devTimes = catalog.profiles[recipe.film]?.developmentTimes.orEmpty()
        if (devTimes.size > 1) {
            val timeOptions = listOf("Auto") + devTimes.map { d ->
                if (d % 1.0 == 0.0) "${d.toInt()}m" else "${d}m"
            }
            val selectedTime = recipe.developmentTime?.let { t ->
                val idx = devTimes.indices.minByOrNull { kotlin.math.abs(devTimes[it] - t.toDouble()) }
                if (idx != null) idx + 1 else 0
            } ?: 0
            add(
                Tool.Choice("dev_time", "Development Time", Symbol.Edit.res, timeOptions, selectedTime) { i ->
                    commit(recipe.copy(developmentTime = if (i == 0) null else devTimes[i - 1].toFloat()))
                },
            )
        }
        add(
            slide("exhaustion", "Dev Exhaustion", Symbol.Edit.res, recipe.developerExhaustion, "${(recipe.developerExhaustion * 100).roundToInt()}%", 0f..1f, 0f) { v ->
                recipe.copy(developerExhaustion = (v * 20f).roundToInt() / 20f)
            },
        )
        add(
            slide("reciprocity", "Reciprocity", Symbol.Exposure.res, recipe.reciprocityFailure, "${(recipe.reciprocityFailure * 100).roundToInt()}%", 0f..1f, 0f) { v ->
                recipe.copy(reciprocityFailure = (v * 20f).roundToInt() / 20f)
            },
        )
        add(
            Tool.Choice(
                "color_filter",
                "Lens Filter",
                Symbol.Tint.res,
                ColorFilter.entries.map { it.shortLabel },
                recipe.colorFilter.ordinal,
                detail = recipe.colorFilter.label,
            ) { i ->
                commit(recipe.copy(colorFilter = ColorFilter.entries[i]))
            },
        )
    }
    val effectsTools = listOf(
        slide("grain", "Film Grain", Symbol.Grain.res, recipe.grain, "${(recipe.grain * 100).roundToInt()}%", 0f..2f, 1f) { v ->
            recipe.copy(grain = (v * 20f).roundToInt() / 20f)
        },
        slide("halation", "Halation", Symbol.Halation.res, recipe.halation, "${(recipe.halation * 100).roundToInt()}%", 0f..3f, 1f) { v ->
            recipe.copy(halation = (v * 20f).roundToInt() / 20f)
        },
        slide("halo_boost", "Halation Boost", Symbol.Halation.res, recipe.halationBoostEv, "+%.1f EV".format(Locale.US, recipe.halationBoostEv), 0f..3f, 0f, step = 0.1f) { v ->
            recipe.copy(halationBoostEv = (v * 10f).roundToInt() / 10f)
        },
        slide("oblique_halo", "Oblique Glow", Symbol.Halation.res, recipe.obliqueHalation, "${(recipe.obliqueHalation * 100).roundToInt()}%", 0f..1f, 0f) { v ->
            recipe.copy(obliqueHalation = (v * 20f).roundToInt() / 20f)
        },
        slide("diffusion", "Mist Filter", Symbol.Brightness.res, recipe.diffusion, "${(recipe.diffusion * 100).roundToInt()}%", 0f..1f, 0f) { v ->
            recipe.copy(diffusion = (v * 20f).roundToInt() / 20f)
        },
        slide("falloff", "Lens Falloff", Symbol.Exposure.res, recipe.lensFalloff, "${(recipe.lensFalloff * 100).roundToInt()}%", 0f..1f, 0f) { v ->
            recipe.copy(lensFalloff = (v * 20f).roundToInt() / 20f)
        },
        Tool.Choice(
            "sharpen",
            "Scan Sharpen",
            Symbol.Style.res,
            listOf("Natural", "Off"),
            if (recipe.sharpen) 0 else 1,
        ) { i ->
            commit(recipe.copy(sharpen = i == 0))
        },
    )
    val borders = Border.entries.filter { it.fits(recipe.aspect) }
    val cropTools = listOf(
        Tool.Choice("frame", "Aspect Ratio", Symbol.Crop.res, Aspect.entries.map { it.label }, recipe.aspect.ordinal) { i ->
            val a = Aspect.entries[i]
            commit(recipe.copy(aspect = a, border = if (recipe.border.fits(a)) recipe.border else Border.None))
        },
        Tool.Choice(
            "format",
            "Film Format",
            Symbol.Frame.res,
            FilmFormat.entries.map { it.label },
            recipe.format.ordinal,
            defaultIndex = FilmFormat.Small.ordinal,
        ) { i ->
            commit(recipe.copy(format = FilmFormat.entries[i]))
        },
        slide(
            "straighten",
            "Straighten",
            Symbol.Straighten.res,
            recipe.straighten,
            "%.1f°".format(Locale.US, recipe.straighten),
            -10f..10f,
            0f,
            step = 0.1f,
            live = false,
            actionLabel = "Level",
            onAction = ::autoStraighten,
        ) { v -> recipe.copy(straighten = (v * 10f).roundToInt() / 10f) },
        Tool.Choice(
            "border",
            "Print Border",
            Symbol.Frame.res,
            borders.map { border ->
                when (border) {
                    Border.None -> "None"
                    Border.White -> "White"
                    Border.Keyline -> "Keyline"
                    Border.Film -> "Film"
                    Border.Film35 -> "35mm"
                }
            },
            borders.indexOf(recipe.border).coerceAtLeast(0),
        ) { i ->
            commit(recipe.copy(border = borders[i]))
        },
    )

    val tools = when (tab) {
        EditTab.Style -> emptyList()
        EditTab.Adjust -> adjustTools
        EditTab.Effects -> effectsTools
        EditTab.Crop -> cropTools
    }
    val tool = tools.firstOrNull { it.key == toolMode } ?: tools.firstOrNull { it is Tool.Slide } ?: tools.firstOrNull()

    // Tapping the selected tool's word again toggles it between its default and its last value.
    val savedDialValues = remember(shot.id) { mutableStateMapOf<String, Float>() }
    fun pickTool(picked: Tool) {
        pickingNeutral = false
        if (picked.key == tool?.key && picked is Tool.Slide) {
            if (abs(picked.value - picked.default) >= 0.005f) {
                savedDialValues[picked.key] = picked.value
                picked.onChange(picked.default)
                picked.onDone()
            } else {
                val prev = savedDialValues[picked.key]
                if (prev != null && abs(prev - picked.default) >= 0.005f) {
                    picked.onChange(prev)
                    picked.onDone()
                }
            }
        } else {
            toolMode = picked.key
        }
    }

    // The FILM tab: the film type, its films (as prints of this photo), and the print paper.
    var group by remember { mutableStateOf(catalog.profiles[recipe.film]?.group() ?: FilmType.Negative) }
    LaunchedEffect(recipe.film) {
        catalog.profiles[recipe.film]?.group()?.let { group = it }
    }
    val papers = remember(recipe.film, recipe.paper) { catalog.papersFor(recipe.film, recipe.paper) }
    val stocks = remember(group) {
        catalog.profiles.values.filter { !it.paper && it.group() == group }.sortedWith(
            compareBy<NegsCatalog.Profile>(
                { stockLabel(it.name).first.lowercase() },
                { Regex("\\d+").find(stockLabel(it.name).second)?.value?.toIntOrNull() ?: Int.MAX_VALUE },
                { it.name },
            ),
        )
    }
    fun paperLabel(id: String?) = id?.let { catalog.profiles[it]?.shortName()?.removePrefix("Professional ") }
    val autoPaper = paperLabel(catalog.paperFor(recipe.film))
    val paperName = if (positive) null else paperLabel(recipe.paper) ?: autoPaper

    val advisorStocks = remember(allStocks, catalog) {
        if (allStocks.any { !it.baked }) allStocks else FilmLibrary.withNegs(allStocks, catalog)
    }
    val editorAdvice = remember(sceneAnalysis, advisorStocks, recipe.film) {
        val analysis = sceneAnalysis ?: return@remember null
        val activeStock = advisorStocks.firstOrNull { it.id == recipe.film }
            ?: advisorStocks.firstOrNull()
            ?: return@remember null
        SceneStockAdvisor.evaluate(
            stocks = advisorStocks,
            activeStock = activeStock,
            inputs = analysis.inputs,
            preferBaked = false,
        )
    }
    val advisorUi = remember(editorAdvice, advisorOpen, appSettings.stockAdvisor) {
        resolveEditorAdvisorPresentation(
            advice = editorAdvice,
            advisorOpen = advisorOpen,
            passiveHintsEnabled = appSettings.stockAdvisor,
        )
    }

    val autoEditActive = EditorAutoEdit.isToggleActive(committed, autoAppliedRecipe)

    fun toggleUniversalAuto() {
        if (autoEditing || autoExposing) return
        if (autoEditActive) {
            val previous = preAutoRecipe ?: baseline
            preAutoRecipe = null
            autoAppliedRecipe = null
            pickingNeutral = false
            commit(previous)
            s.haptics.selection()
            say("Auto off")
            return
        }
        val startRecipe = committed
        pickingNeutral = false
        autoEditing = true
        s.haptics.selection()
        scope.launch {
            try {
                var analysis = sceneAnalysis
                val bmpForAnalysis = cameraImage?.asAndroidBitmap() ?: renderer.preview?.asAndroidBitmap()
                if (analysis == null && bmpForAnalysis != null) {
                    analysis = withContext(Dispatchers.Default) {
                        val (tone, faces) = EditorSceneAnalyzer.analyzeBitmapToneAndFaces(
                            bmpForAnalysis,
                            detectFaces = info.scene == null,
                        )
                        EditorSceneAnalyzer.analyzeFromMetadataAndTone(
                            shot = shot,
                            info = info,
                            developedExif = developedExif,
                            pixelTone = tone,
                            detectedFaces = faces,
                        )
                    }
                    if (analysis != null) sceneAnalysis = analysis
                }
                val advice = analysis?.let { resolved ->
                    val activeStock = advisorStocks.firstOrNull { it.id == startRecipe.film }
                        ?: advisorStocks.firstOrNull()
                    if (activeStock != null) {
                        SceneStockAdvisor.evaluate(
                            stocks = advisorStocks,
                            activeStock = activeStock,
                            inputs = resolved.inputs,
                            preferBaked = false,
                        )
                    } else {
                        null
                    }
                }
                val seed = EditorAutoEdit.prepareExposureSeed(
                    current = startRecipe,
                    catalog = catalog,
                    stocks = advisorStocks,
                    analysis = analysis,
                    advice = advice,
                )
                val placedEv = renderer.placeAutoExposure(seed).getOrNull()?.ratingEv
                val tiltDeg = bmpForAnalysis?.let { bmp ->
                    withContext(Dispatchers.Default) { estimateTilt(bmp) }
                }
                val result = EditorAutoEdit.finalize(
                    current = startRecipe,
                    seed = seed,
                    catalog = catalog,
                    placedRatingEv = placedEv,
                    estimatedTiltDeg = tiltDeg,
                )
                if (committed == startRecipe) {
                    preAutoRecipe = startRecipe
                    autoAppliedRecipe = result.recipe
                    commit(result.recipe)
                    s.haptics.confirm()
                    say(result.summary)
                }
            } finally {
                autoEditing = false
            }
        }
    }

    val filmName = catalog.profiles[recipe.film]?.name ?: recipe.film
    val choiceNote = (tool as? Tool.Choice)?.let { t ->
        if (t.key == "border" && !Border.Film35.fits(recipe.aspect)) "35mm needs 4:3 or 3:2" else t.detail
    }
    val styleWarning = if (tab == EditTab.Style) advisorUi.passiveWarning else null
    val statusPillText = when {
        message != null -> message
        renderer.error != null -> renderer.error
        comparing -> if (hasCameraJpeg) "Camera original" else "RAW, no film"
        pickingNeutral -> "Tap something grey"
        autoEditing -> "Auto editing"
        autoExposing -> "Metering"
        hint -> "Hold the photo to compare"
        styleWarning != null -> styleWarning
        tab != EditTab.Style && choiceNote != null -> choiceNote
        else -> null
    }
    val statusTone = editorStatusTone(
        hasError = renderer.error != null && statusPillText == renderer.error,
        pickingNeutral = pickingNeutral && statusPillText == "Tap something grey",
        autoEditing = autoEditing && statusPillText == "Auto editing",
        autoExposing = autoExposing && statusPillText == "Metering",
        showingStyleWarning = styleWarning != null && statusPillText == styleWarning,
    )
    var lastStatusText by remember { mutableStateOf("") }
    var lastStatusTone by remember { mutableStateOf(StatusTone.Neutral) }
    if (statusPillText != null) {
        lastStatusText = statusPillText
        lastStatusTone = statusTone
    }

    val haptics = LocalHaptics.current
    val reducedMotion = rememberReducedMotion()
    val unsaved = committed != saved
    val zoomScale = remember(shot.id) { Animatable(1f) }
    val zoomOffsetX = remember(shot.id) { Animatable(0f) }
    val zoomOffsetY = remember(shot.id) { Animatable(0f) }
    val zoomSpatialSpec = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.defaultSpatialSpec()
    val statusFadeSpec = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.fastEffectsSpec()

    val slideTool = tool as? Tool.Slide
    val autoAction = slideTool?.onAction
    val filmChanged = recipe.film != info.recipe.film || recipe.paper != info.recipe.paper
    val isStyleTab = tab == EditTab.Style
    val universalAutoEnabled = !autoExposing &&
        (autoEditActive || autoEditing || sceneAnalysis != null || cameraImage != null || renderer.preview != null)
    val toolActionLabel = if (isStyleTab) "Advise" else slideTool?.actionLabel
    val toolActionDescription = when {
        isStyleTab && advisorUi.passiveWarning != null -> "Film advisor, warning for current film"
        isStyleTab -> "Film advisor"
        toolActionLabel == "Meter" -> "Auto exposure"
        toolActionLabel == "Grey" -> "Pick neutral grey"
        toolActionLabel == "Level" -> "Auto straighten"
        else -> null
    }

    app.silvr.glass.GlassScope(
        modifier = Modifier
            .fillMaxSize()
            .background(SilvrColors.photoMatte),
        appearance = SilvrGlass.StillAppearance,
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .background(SilvrColors.photoMatte),
        ) {
            // Floating achromatic optical-glass top bar over the neutral darkroom matte.
            Row(
                Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(
                        androidx.compose.foundation.layout.WindowInsets.statusBars
                            .union(androidx.compose.foundation.layout.WindowInsets.displayCutout)
                            .only(androidx.compose.foundation.layout.WindowInsetsSides.Top + androidx.compose.foundation.layout.WindowInsetsSides.Horizontal),
                    )
                    .padding(horizontal = Space.x3, vertical = Space.x2),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.x2),
            ) {
                app.silvr.ui.expressive.GlassTopIconButton(
                    symbol = Symbol.ArrowBack,
                    description = "Back",
                    onClick = { leave(onBack) },
                    neutralMatte = true,
                )
                Box(
                    Modifier
                        .weight(1f)
                        .adaptiveGlass(
                            cornerRadius = SilvrGlass.CornerFull,
                            tint = SilvrColors.photoMatteGlass.copy(alpha = SilvrGlass.TintAlphaPhoto),
                            appearance = SilvrGlass.StillAppearance,
                        )
                        .padding(horizontal = Space.x3, vertical = Space.x1),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            shortFilmOrPaperName(filmName),
                            color = SilvrColors.onPhotoMatte,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                        val editorSubtitle = when {
                            positive -> "Slide scan"
                            paperName != null -> paperName
                            else -> null
                        }
                        if (editorSubtitle != null) {
                            Text(
                                editorSubtitle,
                                color = SilvrColors.onPhotoMatteVariant,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Box(
                    Modifier
                        .heightIn(min = SilvrSize.TouchTarget)
                        .clickable(
                            role = androidx.compose.ui.semantics.Role.Button,
                            onClick = {
                                haptics?.tick()
                                looksOpen = true
                            },
                        )
                        .semantics { contentDescription = "Looks and recipes" },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .heightIn(min = SilvrSize.ButtonHeightSmall)
                            .adaptiveGlass(
                                cornerRadius = SilvrGlass.CornerFull,
                                tint = SilvrColors.photoMatteGlass.copy(alpha = SilvrGlass.TintAlphaPhoto),
                                appearance = SilvrGlass.StillAppearance,
                            )
                            .padding(horizontal = Space.x3, vertical = Space.x2),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Looks", color = SilvrColors.onPhotoMatte, style = MaterialTheme.typography.labelLarge)
                    }
                }
                app.silvr.ui.expressive.GlassTopIconButton(
                    symbol = Symbol.Undo,
                    description = "Undo",
                    onClick = { undo.removeLastOrNull()?.let { redo.add(committed); restore(it) } },
                    enabled = undo.isNotEmpty(),
                    neutralMatte = true,
                )
                app.silvr.ui.expressive.GlassTopIconButton(
                    symbol = Symbol.Redo,
                    description = "Redo",
                    onClick = { redo.removeLastOrNull()?.let { undo.add(committed); restore(it) } },
                    enabled = redo.isNotEmpty(),
                    neutralMatte = true,
                )
            }

            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(SilvrColors.photoMatte)
                    .clipToBounds()
                    .semantics { contentDescription = "Photo. Pinch or double-tap to zoom, hold to compare without the film, swipe for the next or previous shot." }
                    .pointerInput(shot.id, pickingNeutral) {
                        val swipeThreshold = (Space.x16 + Space.x8).toPx()
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            var panAccumX = 0f
                            var panAccumY = 0f
                            var transforming = false
                            var swipingShot = false
                            val holdJob = if (!pickingNeutral) {
                                scope.launch {
                                    delay(250L)
                                    if (!transforming && !swipingShot) {
                                        comparing = true
                                        hint = false
                                    }
                                }
                            } else {
                                null
                            }
                            try {
                                do {
                                    val event = awaitPointerEvent()
                                    val pressed = event.changes.count { it.pressed }
                                    if (pressed >= 2) {
                                        holdJob?.cancel()
                                        if (comparing) comparing = false
                                        transforming = true
                                        swipingShot = false
                                        val zoomChange = event.calculateZoom()
                                        val pan = event.calculatePan()
                                        val centroid = event.calculateCentroid(useCurrent = false)
                                        val oldScale = zoomScale.value
                                        val nextScale = (oldScale * zoomChange).coerceIn(1f, 4f)
                                        val scaleRatio = if (oldScale > 0f) nextScale / oldScale else 1f
                                        val cx = size.width / 2f
                                        val cy = size.height / 2f
                                        val rawX = zoomOffsetX.value * scaleRatio + (centroid.x - cx) * (1f - scaleRatio) + pan.x
                                        val rawY = zoomOffsetY.value * scaleRatio + (centroid.y - cy) * (1f - scaleRatio) + pan.y
                                        val clamped = if (nextScale <= 1.01f) {
                                            Offset.Zero
                                        } else {
                                            clampEditorPan(rawX, rawY, size.width.toFloat(), size.height.toFloat(), nextScale)
                                        }
                                        scope.launch {
                                            zoomScale.snapTo(if (nextScale <= 1.01f) 1f else nextScale)
                                            zoomOffsetX.snapTo(clamped.x)
                                            zoomOffsetY.snapTo(clamped.y)
                                        }
                                        event.changes.forEach { if (it.positionChanged()) it.consume() }
                                    } else if (pressed == 1) {
                                        val pan = event.calculatePan()
                                        panAccumX += pan.x
                                        panAccumY += pan.y
                                        if (hypot(panAccumX, panAccumY) > viewConfiguration.touchSlop) {
                                            holdJob?.cancel()
                                            if (!comparing) {
                                                if (zoomScale.value > 1.02f) {
                                                    transforming = true
                                                    val clamped = clampEditorPan(
                                                        zoomOffsetX.value + pan.x,
                                                        zoomOffsetY.value + pan.y,
                                                        size.width.toFloat(),
                                                        size.height.toFloat(),
                                                        zoomScale.value,
                                                    )
                                                    scope.launch {
                                                        zoomOffsetX.snapTo(clamped.x)
                                                        zoomOffsetY.snapTo(clamped.y)
                                                    }
                                                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                                                } else if (!pickingNeutral && !transforming && abs(panAccumX) > abs(panAccumY) * 1.2f) {
                                                    swipingShot = true
                                                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                                                }
                                            }
                                        }
                                    }
                                } while (event.changes.any { it.pressed })
                                if (swipingShot && !transforming && zoomScale.value <= 1.02f && abs(panAccumX) > swipeThreshold) {
                                    leave { onSwitch(if (panAccumX < 0) 1 else -1) }
                                }
                            } finally {
                                holdJob?.cancel()
                                if (comparing) comparing = false
                            }
                        }
                    }
                    .pointerInput(shot.id, pickingNeutral) {
                        if (pickingNeutral) return@pointerInput
                        detectTapGestures(
                            onDoubleTap = { at ->
                                val targetScale = if (zoomScale.value > 1.02f) 1f else 2.5f
                                val cx = size.width / 2f
                                val cy = size.height / 2f
                                val targetOffset = if (targetScale <= 1f) {
                                    Offset.Zero
                                } else {
                                    clampEditorPan(
                                        (cx - at.x) * (targetScale - 1f),
                                        (cy - at.y) * (targetScale - 1f),
                                        size.width.toFloat(),
                                        size.height.toFloat(),
                                        targetScale,
                                    )
                                }
                                scope.launch { zoomScale.animateTo(targetScale, zoomSpatialSpec) }
                                scope.launch { zoomOffsetX.animateTo(targetOffset.x, zoomSpatialSpec) }
                                scope.launch { zoomOffsetY.animateTo(targetOffset.y, zoomSpatialSpec) }
                            },
                        )
                    }
                    .padding(horizontal = Space.x2, vertical = Space.x2),
                contentAlignment = Alignment.Center,
            ) {
                val reference = cameraImage.takeIf { comparing }
                val shown = reference ?: renderer.preview
                if (shown != null) {
                    val zoomCrop = when {
                        reference != null -> if (hasCameraJpeg) 1f else recipe.zoomCrop(true)
                        else -> recipe.zoomCrop(raw)
                    }
                    Box(
                        Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                scaleX = zoomScale.value
                                scaleY = zoomScale.value
                                translationX = zoomOffsetX.value
                                translationY = zoomOffsetY.value
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        FramedPhoto(
                            shown,
                            recipe.aspect,
                            recipe.border,
                            filmId = recipe.film,
                            straighten = if (reference != null) 0f else recipe.straighten,
                            zoomCrop = zoomCrop,
                            onTapPhoto = if (pickingNeutral) ::pickNeutral else null,
                        )
                    }
                } else {
                    DevelopIndicator()
                }

                // Floating optical-glass status pill over the bottom of the photo viewport.
                app.silvr.ui.expressive.GlassReveal(
                    visible = statusPillText != null,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = Space.x2),
                ) {
                    StatusPill(
                        text = statusPillText ?: lastStatusText,
                        tone = if (statusPillText != null) statusTone else lastStatusTone,
                        announce = message != null,
                        neutralMatte = true,
                    )
                }
            }

            Column(
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(top = Space.x2, bottom = Space.x3),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Space.x3),
            ) {
                app.silvr.ui.expressive.GlassReveal(
                    visible = panelOpen,
                ) {
                    EditorFloatingPanel(
                        rendering = renderer.rendering,
                        canReset = if (isStyleTab) filmChanged else tool?.isEdited() == true,
                        resetDescription = when {
                            isStyleTab -> "Back to ${catalog.profiles[info.recipe.film]?.name ?: info.recipe.film}"
                            tool != null -> "Reset ${tool.label}"
                            else -> "Reset"
                        },
                        onReset = {
                            when {
                                isStyleTab -> commit(recipe.switchFilm(info.recipe.film, keepBalance).copy(paper = info.recipe.paper))
                                tool is Tool.Slide -> {
                                    tool.onChange(tool.default)
                                    tool.onDone()
                                }
                                tool is Tool.Choice -> tool.onPick(tool.defaultIndex)
                                else -> Unit
                            }
                        },
                        universalAutoEnabled = universalAutoEnabled,
                        universalAutoActive = autoEditActive,
                        universalAutoRunning = autoEditing,
                        onToggleUniversalAuto = ::toggleUniversalAuto,
                        toolActionLabel = toolActionLabel,
                        toolActionEnabled = if (isStyleTab) advisorUi.canOpen else (autoAction != null && !autoEditing),
                        toolActionActive = if (isStyleTab) advisorUi.adviseLedOn else slideTool?.actionActive == true,
                        toolActionWarning = isStyleTab && advisorUi.passiveWarning != null,
                        toolActionDescription = toolActionDescription,
                        onToolAction = {
                            if (isStyleTab) {
                                if (advisorUi.canOpen) advisorOpen = true
                            } else {
                                autoAction?.invoke()
                            }
                        },
                    ) {
                        val tabSlidePx = with(LocalDensity.current) { Space.x4.roundToPx() }
                        val tabSpatial = if (reducedMotion) snap<IntOffset>() else MaterialTheme.motionScheme.fastSpatialSpec()
                        AnimatedContent(
                            targetState = tab,
                            transitionSpec = {
                                if (reducedMotion) {
                                    fadeIn(statusFadeSpec) togetherWith fadeOut(statusFadeSpec)
                                } else {
                                    val forward = targetState.ordinal > initialState.ordinal
                                    (slideInHorizontally(tabSpatial) { if (forward) tabSlidePx else -tabSlidePx } + fadeIn(statusFadeSpec)) togetherWith
                                        (slideOutHorizontally(tabSpatial) { if (forward) -tabSlidePx else tabSlidePx } + fadeOut(statusFadeSpec))
                                }
                            },
                            label = "editorTabWorkspace",
                        ) { activeTab ->
                            Column(verticalArrangement = Arrangement.spacedBy(Space.x2)) {
                                if (activeTab == EditTab.Style) {
                                    FilmWorkspaceHeader(
                                        group = group,
                                        onGroup = { group = it },
                                        film = catalog.profiles[recipe.film],
                                        filmId = recipe.film,
                                        paperName = paperName,
                                        paperChosen = recipe.paper != null,
                                        onPaper = if (!positive && papers.isNotEmpty()) ({ paperOpen = true }) else null,
                                        keepBalance = keepBalance,
                                        onToggleKeep = { keepBalance = !keepBalance },
                                    )
                                    FilmStrip(
                                        stocks = stocks,
                                        current = recipe.film,
                                        thumbnail = { renderer.thumbnails[it] },
                                        generation = renderer.thumbGeneration,
                                        onVisible = renderer::thumbnail,
                                        onPick = { commit(recipe.switchFilm(it, keepBalance)) },
                                        recommendedIds = advisorUi.recommendedIds,
                                    )
                                } else {
                                    val tabTools = when (activeTab) {
                                        EditTab.Style -> emptyList()
                                        EditTab.Adjust -> adjustTools
                                        EditTab.Effects -> effectsTools
                                        EditTab.Crop -> cropTools
                                    }
                                    val tabTool = tabTools.firstOrNull { it.key == toolMode }
                                        ?: tabTools.firstOrNull { it is Tool.Slide }
                                        ?: tabTools.firstOrNull()
                                    ToolChipRow(tabTools, tabTool, ::pickTool)
                                    ToolControlArea(tabTool)
                                }
                            }
                        }
                    }
                }

                SilvrFloatingToolbar(
                    neutralMatte = true,
                    items = EditTab.entries.map { entry ->
                        val symbol = when (entry) {
                            EditTab.Style -> Symbol.FilmRoll
                            EditTab.Adjust -> Symbol.Edit
                            EditTab.Effects -> Symbol.Grain
                            EditTab.Crop -> Symbol.Crop
                        }
                        ToolbarItem(
                            symbol = symbol,
                            label = entry.label,
                            selected = entry == tab,
                            onClick = {
                                haptics?.selection()
                                if (entry == tab) {
                                    panelOpen = !panelOpen
                                } else {
                                    tab = entry
                                    toolMode = null
                                    pickingNeutral = false
                                    panelOpen = true
                                }
                            },
                        )
                    },
                    primary = ToolbarItem(
                        symbol = Symbol.Check,
                        label = if (unsaved) "Save the photo" else "Save the photo again",
                        onClick = { save() },
                        emphasized = unsaved,
                    ),
                )
            }
        }
    }

    if (looksOpen) {
        fun applyLookWithBalance(next: Recipe): Recipe = if (!keepBalance) {
            next
        } else {
            next.copy(
                rating = recipe.rating,
                whiteBalance = recipe.whiteBalance,
                temperature = recipe.temperature,
                wbTint = recipe.wbTint,
                printWarmth = recipe.printWarmth,
                printTint = recipe.printTint,
            )
        }
        LooksSheet(
            keepBalance = keepBalance,
            onKeepBalance = { keepBalance = it },
            saved = savedRecipes,
            presets = BUILT_IN_PRESETS,
            catalog = catalog,
            onApplySaved = { look ->
                looksOpen = false
                commit(applyLookWithBalance(look.applyLookTo(recipe)))
            },
            onDeleteSaved = { look -> s.recipes.delete(look.id) },
            onApplyPreset = { preset ->
                looksOpen = false
                commit(preset.applyTo(recipe, catalog, keepBalance))
            },
            onSaveLook = {
                looksOpen = false
                saveRecipeOpen = true
            },
            onCopy = {
                looksOpen = false
                val json = RecipeCodec.encode(UserRecipe(id = "", name = filmName, recipe = recipe))
                context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Silvr Recipe", json))
                s.haptics.confirm()
                say("Copied the recipe")
            },
            onPaste = {
                looksOpen = false
                val rawText = context.getSystemService(ClipboardManager::class.java)
                    ?.primaryClip
                    ?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)
                    ?.coerceToText(context)
                    ?.toString()
                    .orEmpty()
                val validFilms = catalog.profiles.filterValues { !it.paper }.keys
                val validPapers = catalog.profiles.filterValues { it.paper }.keys
                RecipeCodec.decode(rawText, validFilms = validFilms, validPapers = validPapers).fold(
                    onSuccess = { imported ->
                        val film = imported.recipe.film
                        val sanitized = imported.copy(
                            recipe = imported.recipe.copy(
                                paper = if (catalog.positive(film)) null else imported.recipe.paper,
                                developmentTime = imported.recipe.developmentTime?.takeIf {
                                    catalog.profiles[film]?.developmentTimes?.isNotEmpty() == true
                                },
                            ),
                        )
                        commit(applyLookWithBalance(sanitized.applyLookTo(recipe)))
                        s.haptics.confirm()
                        say("Applied ${imported.name}")
                    },
                    onFailure = { err -> say(err.message ?: "No Silvr recipe to paste") },
                )
            },
            canStartOver = committed != baseline,
            onStartOver = {
                looksOpen = false
                pickingNeutral = false
                preAutoRecipe = null
                autoAppliedRecipe = null
                commit(baseline)
            },
            onDismiss = { looksOpen = false },
        )
    }

    if (paperOpen) {
        PaperSheet(
            papers = papers,
            current = recipe.paper,
            autoPaper = autoPaper,
            onPick = { id ->
                paperOpen = false
                commit(recipe.copy(paper = id))
            },
            onDismiss = { paperOpen = false },
        )
    }

    if (advisorOpen) {
        val analysis = sceneAnalysis
        val advice = editorAdvice
        if (analysis != null && advice != null) {
            AdvisorSheet(
                analysis = analysis,
                advice = advice,
                currentFilmId = recipe.film,
                onPick = { id ->
                    advisorOpen = false
                    commit(recipe.switchFilm(id, keepBalance))
                    s.haptics.selection()
                },
                onDismiss = { advisorOpen = false },
            )
        } else {
            advisorOpen = false
        }
    }

    if (saveRecipeOpen) {
        val suggested = RecipeCodec.sanitizeName("$filmName look")
        SaveRecipeDialog(
            initialName = suggested,
            onDismiss = { saveRecipeOpen = false },
            onSave = { name ->
                val created = s.recipes.save(name, recipe)
                saveRecipeOpen = false
                s.haptics.confirm()
                say("Saved ${created.name}")
            },
        )
    }

    leaving?.let { then ->
        SilvrDialog(
            title = "Save changes?",
            message = "Saving replaces this photo in Pictures/Silvr. Your source file is kept either way.",
            onDismiss = { leaving = null },
            confirmLabel = "Save",
            onConfirm = { leaving = null; save(afterwards = then) },
            dismissLabel = "Discard",
            onDismissAction = { leaving = null; then() },
        )
    }
}
