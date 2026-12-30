package app.silvr.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import app.silvr.Services
import app.silvr.SilvrApp
import app.silvr.capture.ClipDevelopQueue
import app.silvr.capture.ContactSheet
import app.silvr.capture.ContactSheetPaper
import app.silvr.capture.RollBrowser
import app.silvr.capture.RollEntry
import app.silvr.capture.RollFilter
import app.silvr.capture.Shot
import app.silvr.capture.ShotInfo
import app.silvr.capture.orientFromExif
import app.silvr.engine.NegsCatalog
import app.silvr.film.BUILT_IN_PRESETS
import app.silvr.film.VideoStocks
import app.silvr.glass.adaptiveGlass
import app.silvr.ui.expressive.DevelopIndicator
import app.silvr.ui.expressive.PredictiveBackScreen
import app.silvr.ui.expressive.SilvrDialog
import app.silvr.ui.expressive.SilvrFloatingToolbar
import app.silvr.ui.expressive.SilvrHistogramSpark
import app.silvr.ui.expressive.StatusPill
import app.silvr.ui.expressive.ToolbarItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max

/**
 * Silvr Expressive photo viewer (docs/plan-ui-rebuild-m3-expressive.md, phase 4): edge-to-edge
 * zoomable pager on the neutral matte, date/time + film/paper/mode header with grid button,
 * tabular EXIF + histogram spark, Details sheet, and floating toolbar with Edit attached.
 */
@Composable
fun ViewerScreen(
    s: Services,
    startId: String,
    onBack: () -> Unit,
    onEdit: (Shot) -> Unit,
    onPage: (String) -> Unit,
    onFilmChange: (String) -> Unit = {},
    startInGrid: Boolean = false,
) {
    var initialEntries by remember { mutableStateOf<List<RollEntry>?>(null) }
    LaunchedEffect(Unit) {
        initialEntries = withContext(Dispatchers.IO) { RollBrowser.loadEntries(s.roll).reversed() }
    }
    val loaded = initialEntries
    if (loaded == null) {
        Box(Modifier.fillMaxSize().background(SilvrColors.photoMatte))
        return
    }
    if (loaded.isEmpty()) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    ViewerContent(s, startId, loaded, onBack, onEdit, onPage, onFilmChange, startInGrid)
}

@Composable
private fun ViewerContent(
    s: Services,
    startId: String,
    initialEntries: List<RollEntry>,
    onBack: () -> Unit,
    onEdit: (Shot) -> Unit,
    onPage: (String) -> Unit,
    onFilmChange: (String) -> Unit,
    startInGrid: Boolean,
) {
    val context = LocalContext.current
    val appServices = remember(context) { (context.applicationContext as? SilvrApp)?.services }
    val emptyClipProgress = remember { MutableStateFlow(ClipDevelopQueue.Progress()) }
    val clipProgress by (appServices?.clipQueue?.progress ?: emptyClipProgress).collectAsState()
    var entries by remember { mutableStateOf(initialEntries) }
    val pager = rememberPagerState(initialPage = entries.indexOfFirst { it.shot.id == startId }.coerceAtLeast(0)) { entries.size }
    val currentIndex = pager.currentPage.coerceIn(0, entries.lastIndex)
    val entry = entries[currentIndex]
    val shot = entry.shot
    val info = entry.info
    LaunchedEffect(shot.id) { onPage(shot.id) }

    val revisions = remember { mutableStateMapOf<String, Int>() }
    val pendingCount by s.developer.pending.collectAsState()
    LaunchedEffect(s.developer) {
        s.developer.completed.collect { shotId ->
            val target = entries.firstOrNull { it.shot.id == shotId }?.shot
            if (target != null) {
                val refreshed = withContext(Dispatchers.IO) { RollBrowser.loadEntry(target) }
                if (refreshed != null) {
                    entries = entries.map { if (it.shot.id == shotId) refreshed else it }
                }
            }
            revisions[shotId] = (revisions[shotId] ?: 0) + 1
        }
    }
    val waitingForShot = (!entry.isClip || appServices == null) && (pendingCount > 0 || isEntryDeveloping(info))
    LaunchedEffect(waitingForShot, shot.id) {
        if (!waitingForShot) return@LaunchedEffect
        while (true) {
            delay(1200)
            val refreshed = withContext(Dispatchers.IO) { RollBrowser.loadEntry(shot) }
            if (refreshed != null && refreshed != entries.firstOrNull { it.shot.id == shot.id }) {
                entries = entries.map { if (it.shot.id == shot.id) refreshed else it }
            }
        }
    }
    val catalog by produceState<NegsCatalog?>(null) { value = runCatching { s.developer.catalog() }.getOrNull() }
    val activeFilmId = info.recipe.film
    LaunchedEffect(activeFilmId) { onFilmChange(activeFilmId) }

    val savedRecipes by s.recipes.recipes.collectAsState()

    var zoomed by remember { mutableStateOf(false) }
    var chromeVisible by remember { mutableStateOf(true) }
    var pendingDeleteSingle by remember { mutableStateOf<RollEntry?>(null) }
    var pendingCancelClip by remember { mutableStateOf<RollEntry?>(null) }
    var detailsOpen by remember { mutableStateOf(false) }
    var tickerMessage by remember { mutableStateOf<String?>(null) }
    var gridOpen by remember { mutableStateOf(startInGrid) }
    var gridRootedAtCamera by remember { mutableStateOf(startInGrid) }
    var rollFilter by remember { mutableStateOf(RollFilter.All) }
    var filmFilterId by remember { mutableStateOf<String?>(null) }
    var selectMode by remember { mutableStateOf(false) }
    val selectedIds = remember { mutableStateMapOf<String, Boolean>() }
    var applyLookTargets by remember { mutableStateOf<List<RollEntry>?>(null) }
    var contactSheetTargets by remember { mutableStateOf<List<RollEntry>?>(null) }
    val batchProgress by s.developer.batch.collectAsState()
    var sheetPaper by remember { mutableStateOf(ContactSheetPaper.Darkroom) }
    val clipPlayback = remember { ClipPlaybackController() }
    var clipMuted by remember { mutableStateOf(false) }
    LaunchedEffect(gridOpen) {
        if (gridOpen) clipPlayback.pause()
    }
    LaunchedEffect(Unit) {
        val prefs = runCatching { s.settings.settings.first() }.getOrNull()
        if (prefs != null) {
            sheetPaper = if (prefs.contactSheetDarkPaper) ContactSheetPaper.Darkroom else ContactSheetPaper.Archival
        }
    }
    var dragY by remember { mutableFloatStateOf(0f) }
    val scope = rememberCoroutineScope()
    // Another page (swipe, the roll grid) starts unzoomed, so paging and swipe-down work on it.
    LaunchedEffect(pager.currentPage) {
        zoomed = false
        dragY = 0f
        clipPlayback.scrubbing = false
        val next = entries.getOrNull(pager.currentPage)
        if (next != null && next.isClip) chromeVisible = true
    }
    val reducedMotion = rememberReducedMotion()
    val dismissSpatialSpec = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.defaultSpatialSpec()
    // A pinch during a swipe down cancels that swipe without its end: put the photo back.
    LaunchedEffect(zoomed) {
        if (zoomed && dragY != 0f) Animatable(dragY).animateTo(0f, dismissSpatialSpec) { dragY = value }
    }

    LaunchedEffect(tickerMessage) {
        if (tickerMessage != null) {
            delay(3000)
            tickerMessage = null
        }
    }

    BackHandler(enabled = detailsOpen || contactSheetTargets != null || applyLookTargets != null || selectMode) {
        when {
            detailsOpen -> detailsOpen = false
            contactSheetTargets != null -> contactSheetTargets = null
            applyLookTargets != null -> applyLookTargets = null
            selectMode -> {
                selectMode = false
                selectedIds.clear()
            }
        }
    }

    var pendingTrashIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    fun finishRemoveUi(ids: Set<String>) {
        val remaining = entries.filter { it.shot.id !in ids }
        ids.forEach { selectedIds.remove(it) }
        if (selectedIds.isEmpty()) selectMode = false
        if (remaining.isEmpty()) {
            onBack()
        } else {
            entries = remaining
        }
    }
    suspend fun reconcilePendingClips() {
        val pendingIds = entries.filter { it.isClip && it.info.developed == null }.map { it.shot.id }
        if (pendingIds.isEmpty()) return
        val refreshedById = withContext(Dispatchers.IO) {
            pendingIds.associateWith { id -> s.roll.get(id)?.let(RollBrowser::loadEntry) }
        }
        val vanished = refreshedById
            .filterValues { it == null }
            .keys
            .filter { id -> entries.any { it.shot.id == id } }
            .toSet()
        val updated = refreshedById.mapNotNull { (id, item) -> item?.let { id to it } }.toMap()
        if (updated.isNotEmpty()) {
            var changed = false
            val nextEntries = entries.map { item ->
                val fresh = updated[item.shot.id]
                if (fresh != null && fresh != item) {
                    changed = true
                    revisions[item.shot.id] = (revisions[item.shot.id] ?: 0) + 1
                    fresh
                } else {
                    item
                }
            }
            if (changed) entries = nextEntries
        }
        if (vanished.isNotEmpty()) finishRemoveUi(vanished)
    }
    LaunchedEffect(appServices) {
        val svc = appServices ?: return@LaunchedEffect
        // Queue the initial reconcile before suspending on collect: launch runs after
        // clipChanged.collect registers, closing the non-replaying SharedFlow gap from loadEntries.
        launch { reconcilePendingClips() }
        svc.clipChanged.collect { clipId ->
            val refreshed = withContext(Dispatchers.IO) { s.roll.get(clipId)?.let(RollBrowser::loadEntry) }
            if (refreshed != null) {
                if (entries.any { it.shot.id == clipId }) {
                    entries = entries.map { if (it.shot.id == clipId) refreshed else it }
                }
                revisions[clipId] = (revisions[clipId] ?: 0) + 1
            } else if (entries.any { it.shot.id == clipId }) {
                finishRemoveUi(setOf(clipId))
            }
        }
    }
    LaunchedEffect(appServices, clipProgress.clipId, clipProgress.clips) {
        if (appServices != null) reconcilePendingClips()
    }
    fun removeShots(ids: Set<String>) {
        if (ids.isEmpty()) return
        val doomed = entries.filter { it.shot.id in ids }.map { it.shot }
        finishRemoveUi(ids)
        s.deleteShots(doomed)
    }
    fun setFavorite(targets: List<Shot>, nextFav: Boolean) {
        if (targets.isEmpty()) return
        val targetIds = targets.mapTo(hashSetOf()) { it.id }
        entries = entries.map { item ->
            if (item.shot.id in targetIds) item.copy(info = item.info.copy(favorite = nextFav)) else item
        }
        s.persistOnIo {
            targets.forEach { target -> target.update { it.copy(favorite = nextFav) } }
        }
    }
    fun retryClip(target: RollEntry) {
        if (!target.isClip) return
        entries = entries.map { item ->
            if (item.shot.id == target.shot.id) item.copy(info = item.info.copy(error = null)) else item
        }
        appServices?.retryClip(target.shot.id)
    }
    val trash = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val ids = pendingTrashIds
        pendingTrashIds = emptySet()
        if (result.resultCode == Activity.RESULT_OK) removeShots(ids)
    }
    fun deleteShots(targets: List<Shot>) {
        if (targets.isEmpty()) return
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                deleteDevelopedMedia(context, targets)
            }
            if (outcome.readyIds.isNotEmpty()) {
                removeShots(outcome.readyIds)
            }
            if (outcome.consentUris.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                pendingTrashIds = outcome.consentIds
                val request = MediaStore.createTrashRequest(context.contentResolver, outcome.consentUris, true)
                trash.launch(IntentSenderRequest.Builder(request.intentSender).build())
            }
        }
    }
    fun deleteEntries(targets: List<RollEntry>) {
        if (targets.isEmpty()) return
        val cancelledIds = linkedSetOf<String>()
        val remainingTargets = mutableListOf<Shot>()
        for (item in targets) {
            if (item.isClip && appServices?.clipQueue?.cancel(item.shot.id) == true) {
                cancelledIds += item.shot.id
            } else {
                remainingTargets += item.shot
            }
        }
        if (cancelledIds.isNotEmpty()) {
            finishRemoveUi(cancelledIds)
        }
        if (remainingTargets.isNotEmpty()) {
            deleteShots(remainingTargets)
        }
    }

    val dismissFraction = (dragY / 600f).coerceIn(0f, 1f)
    val filmProfile = catalog?.profiles?.get(info.recipe.film)
    val filmName = filmProfile?.name ?: info.recipe.film
    val isPositive = filmProfile?.positive == true
    val paperId = when {
        isPositive -> null
        entry.isClip -> info.recipe.paper ?: catalog?.let { VideoStocks.paperForVideo(info.recipe.film, it) }
        else -> info.recipe.paper ?: catalog?.paperFor(info.recipe.film)
    }
    val paperName = paperId?.let { catalog?.profiles?.get(it)?.name ?: it }
    val captureLabel = when {
        info.rawGainEv > 0f -> "RAW HDR"
        entry.hasRaw -> "RAW"
        else -> "JPEG"
    }
    val photoFacts by produceState<FileFacts?>(null, shot.id, entry.isClip, info.developed, revisions[shot.id]) {
        value = if (entry.isClip) null else withContext(Dispatchers.IO) { fileFacts(context, shot, info.developed) }
    }
    val clipFacts by produceState<ClipFacts?>(null, shot.id, entry.isClip, info.developed, revisions[shot.id]) {
        value = if (entry.isClip) withContext(Dispatchers.IO) { clipFileFacts(context, shot, info) } else null
    }
    val inGalleryTrash = if (entry.isClip) clipFacts?.inGalleryTrash == true else photoFacts?.inGalleryTrash == true
    val galleryMissing = if (entry.isClip) clipFacts?.galleryMissing == true else photoFacts?.galleryMissing == true
    val favorite = info.favorite
    val optics = app.silvr.camera.CameraLenses.formatOpticsSummary(
        front = info.front,
        opticalZoom = info.opticalZoom,
        digitalZoom = info.recipe.zoom,
    )
    val currentClipState = if (entry.isClip) clipTileState(shot.id, info, clipProgress) else null
    val isDeveloping = if (currentClipState != null) currentClipState.status == ClipStatus.Developing else isEntryDeveloping(info)
    val isFailed = if (currentClipState != null) currentClipState.status == ClipStatus.Failed else isEntryFailed(info)
    val topSubtitle = when {
        currentClipState != null && currentClipState.status == ClipStatus.Failed -> "Develop failed"
        currentClipState != null && currentClipState.status == ClipStatus.Developing -> clipDevelopLabel(currentClipState)
        info.clip != null -> viewerClipSubtitle(filmName, paperName, info.clip, isPositive)
        isFailed -> "Couldn't save · edit to try again"
        isDeveloping -> "Developing film"
        else -> viewerSubtitle(filmName, paperName, captureLabel, isPositive)
    }

    val allEntries = remember(entries) {
        entries.sortedByDescending { it.info.takenAt }
    }

    val haptics = LocalHaptics.current
    var gridOrigin by remember { mutableStateOf(TransformOrigin.Center) }
    val chromeFade = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.fastEffectsSpec()
    val gridFade = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.defaultEffectsSpec()
    val viewerGridScale by animateFloatAsState(
        targetValue = if (gridOpen && !reducedMotion) 0.90f else 1f,
        animationSpec = dismissSpatialSpec,
        label = "viewerGridScale",
    )
    val toolbarSpec = viewerToolbarSpec(info, inGalleryTrash = inGalleryTrash, galleryMissing = galleryMissing)

    fun toolbarItemFor(action: ViewerAction): ToolbarItem = when (action) {
        ViewerAction.Share -> ToolbarItem(
            symbol = Symbol.Share,
            label = if (entry.isClip) "Share clip" else "Share photo",
            onClick = {
                info.developed?.let { uri ->
                    shareMediaUri(context, uri, if (entry.isClip) "video/mp4" else "image/jpeg")
                }
            },
            enabled = toolbarSpec.shareEnabled,
        )
        ViewerAction.Favorite -> ToolbarItem(
            symbol = Symbol.Favorite,
            label = if (favorite) "Remove from favourites" else "Add to favourites",
            onClick = {
                haptics?.selection()
                setFavorite(listOf(shot), !favorite)
            },
            active = favorite,
        )
        ViewerAction.Details -> ToolbarItem(
            symbol = Symbol.Info,
            label = if (entry.isClip) "Clip details" else "Photo details",
            onClick = { detailsOpen = true },
        )
        ViewerAction.Delete -> ToolbarItem(
            symbol = Symbol.Delete,
            label = if (entry.isClip) "Delete clip" else "Delete photo",
            onClick = { pendingDeleteSingle = entry },
            destructive = true,
        )
        ViewerAction.CancelDevelop -> ToolbarItem(
            symbol = Symbol.Close,
            label = "Cancel develop",
            onClick = { pendingCancelClip = entry },
            destructive = true,
        )
        ViewerAction.Edit -> ToolbarItem(
            symbol = Symbol.Edit,
            label = "Edit photo",
            onClick = { onEdit(shot) },
        )
        ViewerAction.RetryDevelop -> ToolbarItem(
            symbol = Symbol.Reset,
            label = "Retry develop",
            onClick = {
                haptics?.click()
                retryClip(entry)
            },
        )
    }

    val baseGlassConfig = app.silvr.glass.LocalGlassConfig.current
    val viewerGlassConfig = remember(baseGlassConfig, entry.isClip) {
        if (entry.isClip) app.silvr.glass.liveSurfaceGlassConfig(baseGlassConfig) else baseGlassConfig
    }
    Box(Modifier.fillMaxSize().background(SilvrColors.photoMatte)) {
        app.silvr.glass.GlassScope(
            modifier = Modifier.fillMaxSize(),
            appearance = if (entry.isClip) SilvrGlass.LiveAppearance else SilvrGlass.StillAppearance,
            config = viewerGlassConfig,
        ) {
            HorizontalPager(
                pager,
                userScrollEnabled = !zoomed && !gridOpen && !clipPlayback.scrubbing,
                key = { entries[it].shot.id },
                flingBehavior = PagerDefaults.flingBehavior(
                    state = pager,
                    snapPositionalThreshold = 0.28f,
                    snapAnimationSpec = spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = Spring.StiffnessMediumLow,
                    ),
                ),
                modifier = Modifier
                    .fillMaxSize()
                    .background(SilvrColors.photoMatte)
                    .pointerInput(zoomed, clipPlayback.scrubbing) {
                        if (zoomed || clipPlayback.scrubbing) return@pointerInput
                        val slop = viewConfiguration.touchSlop
                        val dismissThresholdPx = (Space.x16 * 2).toPx()
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            if (pager.isScrollInProgress || abs(pager.currentPageOffsetFraction) > 0.01f) {
                                return@awaitEachGesture
                            }
                            var totalDx = 0f
                            var totalDy = 0f
                            var dismissing = false
                            val tracker = VelocityTracker()
                            tracker.addPosition(down.uptimeMillis, down.position)
                            while (true) {
                                val event = awaitPointerEvent()
                                val active = event.changes.firstOrNull { it.id == down.id }
                                if (active == null || !active.pressed || event.changes.count { it.pressed } > 1) {
                                    if (dismissing) {
                                        val vy = tracker.calculateVelocity().y
                                        if (dragY > dismissThresholdPx || vy > 1200f) {
                                            dragY = 0f
                                            onBack()
                                        } else {
                                            scope.launch { Animatable(dragY).animateTo(0f, dismissSpatialSpec, vy) { dragY = value } }
                                        }
                                    }
                                    break
                                }
                                val delta = active.position - active.previousPosition
                                if (!dismissing) {
                                    if (active.isConsumed || pager.isScrollInProgress || abs(pager.currentPageOffsetFraction) > 0.01f) {
                                        return@awaitEachGesture
                                    }
                                    totalDx += delta.x
                                    totalDy += delta.y
                                    if (abs(totalDx) > slop || abs(totalDy) > slop) {
                                        if (totalDy > slop && totalDy > abs(totalDx) * 1.5f) {
                                            dismissing = true
                                            dragY = (dragY + totalDy).coerceAtLeast(0f)
                                            active.consume()
                                            tracker.addPosition(active.uptimeMillis, active.position)
                                        } else {
                                            return@awaitEachGesture
                                        }
                                    }
                                } else {
                                    active.consume()
                                    tracker.addPosition(active.uptimeMillis, active.position)
                                    dragY = (dragY + delta.y).coerceAtLeast(0f)
                                }
                            }
                        }
                    }
                    .graphicsLayer {
                        val shrink = (1f - 0.16f * dismissFraction) * viewerGridScale
                        scaleX = shrink
                        scaleY = shrink
                        translationY = dragY
                        transformOrigin = if (gridOpen || viewerGridScale < 0.999f) gridOrigin else TransformOrigin.Center
                    },
            ) { page ->
                val pageEntry = entries[page]
                val pageRevision = revisions[pageEntry.shot.id] ?: 0
                val pageClip = pageEntry.info.clip
                if (pageClip != null) {
                    ClipPage(
                        shot = pageEntry.shot,
                        info = pageEntry.info,
                        clip = pageClip,
                        revision = pageRevision,
                        current = page == pager.settledPage && !gridOpen,
                        queueProgress = clipProgress,
                        muted = clipMuted,
                        playback = clipPlayback,
                        onTapNonPlaying = { chromeVisible = !chromeVisible },
                        onTogglePlayAndChrome = {
                            if (clipPlayback.playbackError) {
                                chromeVisible = !chromeVisible
                            } else if (clipPlayback.isPlaying) {
                                clipPlayback.togglePlay()
                                chromeVisible = true
                            } else {
                                clipPlayback.togglePlay()
                                chromeVisible = false
                            }
                        },
                        onPlaybackEnded = { chromeVisible = true },
                        onPausedByLifecycle = { chromeVisible = true },
                    )
                } else {
                    ShotPage(
                        pageEntry.shot,
                        pageEntry.info,
                        pageRevision,
                        current = page == pager.currentPage,
                        onTap = { chromeVisible = !chromeVisible },
                        onZoomed = { zoomed = it },
                    )
                }
            }

            // Floating achromatic optical-glass top bar: Back, Date/Time + Film capsule, Roll Grid.
            app.silvr.ui.expressive.GlassReveal(
                visible = chromeVisible,
                modifier = Modifier.align(Alignment.TopCenter),
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .windowInsetsPadding(
                            androidx.compose.foundation.layout.WindowInsets.statusBars
                                .union(androidx.compose.foundation.layout.WindowInsets.displayCutout)
                                .only(androidx.compose.foundation.layout.WindowInsetsSides.Top + androidx.compose.foundation.layout.WindowInsetsSides.Horizontal),
                        )
                        .padding(horizontal = Space.x4, vertical = Space.x2),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.x2),
                ) {
                    app.silvr.ui.expressive.GlassTopIconButton(
                        symbol = Symbol.ArrowBack,
                        description = "Back to the camera",
                        onClick = onBack,
                        neutralMatte = true,
                    )
                    Box(
                        Modifier
                            .weight(1f)
                            .adaptiveGlass(
                                cornerRadius = SilvrGlass.CornerFull,
                                tint = SilvrColors.photoMatteGlass.copy(alpha = SilvrGlass.TintAlphaPhoto),
                                appearance = if (entry.isClip) SilvrGlass.LiveAppearance else SilvrGlass.StillAppearance,
                            )
                            .padding(horizontal = Space.x4, vertical = Space.x1),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                viewerDateTime(info.takenAt),
                                color = SilvrColors.onPhotoMatte,
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                topSubtitle,
                                color = when {
                                    isFailed -> SilvrColors.error
                                    isDeveloping -> SilvrColors.live
                                    else -> SilvrColors.onPhotoMatteVariant
                                },
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    app.silvr.ui.expressive.GlassTopIconButton(
                        symbol = Symbol.GridView,
                        description = "Film roll grid",
                        onClick = {
                            haptics?.tick()
                            gridOrigin = TransformOrigin.Center
                            gridRootedAtCamera = false
                            gridOpen = true
                        },
                        neutralMatte = true,
                    )
                }
            }

            // Bottom floating optical-glass HUD: EXIF/histogram (photo) or GlassMediaControls transport (clip) + toolbar.
            app.silvr.ui.expressive.GlassReveal(
                visible = chromeVisible,
                modifier = Modifier.align(Alignment.BottomCenter),
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = Space.x4, vertical = Space.x3),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(Space.x3),
                ) {
                    tickerMessage?.let { msg ->
                        StatusPill(text = msg, tone = app.silvr.ui.expressive.StatusTone.Neutral, announce = true, neutralMatte = true)
                    }
                    if (currentClipState != null) {
                        if (currentClipState.status == ClipStatus.Developed) {
                            BoundClipTransportBar(
                                playback = clipPlayback,
                                shotId = shot.id,
                                fallbackDurationMs = info.clip?.lengthMs ?: 0L,
                                muted = clipMuted,
                                onToggleMute = { clipMuted = !clipMuted },
                            )
                        }
                    } else {
                        Box(
                            Modifier.adaptiveGlass(
                                cornerRadius = SilvrGlass.CornerFull,
                                tint = SilvrColors.photoMatteGlass.copy(alpha = SilvrGlass.TintAlphaPhoto),
                                appearance = SilvrGlass.StillAppearance,
                            ),
                        ) {
                            Row(
                                Modifier.padding(horizontal = Space.x4, vertical = Space.x2),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Space.x3),
                            ) {
                                Text(
                                    viewerExifSummary(photoFacts?.exposureNs, photoFacts?.iso, optics),
                                    color = SilvrColors.onPhotoMatteVariant,
                                    style = Silvr.tabular.small,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                photoFacts?.histogram?.let { bins ->
                                    SilvrHistogramSpark(
                                        bins = resampleBins(bins, 24),
                                        modifier = Modifier.size(SilvrSize.HistogramWidth, SilvrSize.HistogramHeight),
                                    )
                                }
                            }
                        }
                    }
                    SilvrFloatingToolbar(
                        items = toolbarSpec.items.map(::toolbarItemFor),
                        primary = toolbarSpec.primary?.let(::toolbarItemFor),
                        neutralMatte = true,
                    )
                }
            }
        }

        // What a batch acts on: the selected items the filter shows, never hidden ones.
        val selectedEntries = remember(allEntries, rollFilter, filmFilterId, selectedIds.toMap()) {
            RollBrowser.filterEntries(allEntries, rollFilter, filmFilterId).filter { selectedIds[it.shot.id] == true }
        }

        AnimatedVisibility(
            visible = gridOpen,
            enter = if (reducedMotion) {
                fadeIn(chromeFade)
            } else {
                scaleIn(dismissSpatialSpec, initialScale = 1.08f, transformOrigin = gridOrigin) + fadeIn(gridFade)
            },
            exit = if (reducedMotion) {
                fadeOut(chromeFade)
            } else {
                scaleOut(dismissSpatialSpec, targetScale = 1.12f, transformOrigin = gridOrigin) + fadeOut(chromeFade)
            },
            modifier = Modifier.fillMaxSize(),
        ) {
            PredictiveBackScreen(
                onBack = {
                    gridOrigin = TransformOrigin.Center
                    s.haptics.selection()
                    gridOpen = false
                },
                enabled = !gridRootedAtCamera && !selectMode,
            ) {
                FilmRollGrid(
                    entries = allEntries,
                    catalog = catalog,
                    revisions = revisions,
                    filter = rollFilter,
                    filmFilterId = filmFilterId,
                    selectMode = selectMode,
                    selectedIds = selectedIds,
                    batchDevelopDone = batchProgress?.done ?: 0,
                    batchDevelopTotal = batchProgress?.total ?: 0,
                    onBackToPager = {
                        selectMode = false
                        selectedIds.clear()
                        gridOrigin = TransformOrigin.Center
                        s.haptics.selection()
                        if (gridRootedAtCamera) onBack() else gridOpen = false
                    },
                    onToggleSelectMode = {
                        selectMode = !selectMode
                        if (!selectMode) selectedIds.clear()
                        s.haptics.selection()
                    },
                    onFilter = { f ->
                        rollFilter = f
                        if (f != RollFilter.Film) filmFilterId = null
                        s.haptics.selection()
                    },
                    onFilmFilter = { fid ->
                        filmFilterId = if (filmFilterId == fid) null else fid
                        s.haptics.selection()
                    },
                    onOpenEntry = { clicked, origin ->
                        gridOrigin = origin
                        val pageIdx = entries.indexOfFirst { it.shot.id == clicked.shot.id }
                        if (pageIdx >= 0) {
                            scope.launch { pager.scrollToPage(pageIdx) }
                        }
                        gridRootedAtCamera = false
                        gridOpen = false
                        s.haptics.selection()
                    },
                    onToggleSelect = { clicked ->
                        val id = clicked.shot.id
                        if (selectedIds[id] == true) selectedIds.remove(id) else selectedIds[id] = true
                        s.haptics.selection()
                    },
                    onStartSelectWith = { clicked ->
                        selectMode = true
                        selectedIds[clicked.shot.id] = true
                        s.haptics.selection()
                    },
                    onToggleDay = { dayEntries ->
                        val allPicked = dayEntries.all { selectedIds[it.shot.id] == true }
                        dayEntries.forEach { item ->
                            if (allPicked) selectedIds.remove(item.shot.id) else selectedIds[item.shot.id] = true
                        }
                        s.haptics.selection()
                    },
                    onPrintDay = { dayEntries ->
                        if (RollBrowser.photosOnly(dayEntries).isNotEmpty()) {
                            contactSheetTargets = dayEntries.sortedBy { it.info.takenAt }
                            s.haptics.selection()
                        }
                    },
                    onBatchApplyLook = {
                        if (RollBrowser.photosOnly(selectedEntries).isNotEmpty()) {
                            applyLookTargets = selectedEntries
                            s.haptics.selection()
                        }
                    },
                    onBatchContactSheet = {
                        if (RollBrowser.photosOnly(selectedEntries).isNotEmpty()) {
                            contactSheetTargets = selectedEntries.sortedBy { it.info.takenAt }
                            s.haptics.selection()
                        }
                    },
                    onBatchFavorite = {
                        if (selectedEntries.isNotEmpty()) {
                            val nextFav = !selectedEntries.all { it.info.favorite }
                            setFavorite(selectedEntries.map { it.shot }, nextFav)
                            s.haptics.selection()
                        }
                    },
                    onBatchDelete = {
                        if (selectedEntries.isNotEmpty()) deleteEntries(selectedEntries)
                    },
                    clipProgress = clipProgress,
                    onRetryClip = { failedEntry ->
                        s.haptics.click()
                        retryClip(failedEntry)
                    },
                    onQuickFavorite = { clicked ->
                        setFavorite(listOf(clicked.shot), !clicked.info.favorite)
                    },
                    onQuickEdit = { clicked ->
                        if (!clicked.isClip) onEdit(clicked.shot)
                    },
                    onQuickShare = { clicked ->
                        clicked.info.developed?.let { uri ->
                            shareMediaUri(context, uri, if (clicked.isClip) "video/mp4" else "image/jpeg")
                        }
                    },
                    onQuickDelete = { clicked ->
                        if (clicked.isClip && isEntryDeveloping(clicked.info)) {
                            pendingCancelClip = clicked
                        } else {
                            pendingDeleteSingle = clicked
                        }
                    },
                )
            }
        }
    }

    if (detailsOpen) {
        ViewerDetailsSheet(
            info = info,
            facts = photoFacts,
            filmName = filmName,
            paperName = paperName,
            isPositive = isPositive,
            captureLabel = captureLabel,
            hasRaw = entry.hasRaw,
            optics = optics,
            frameNumber = currentIndex + 1,
            totalFrames = entries.size,
            onOpenInPhotos = info.developed?.let { uri ->
                { openMediaInPhotos(context, uri, if (entry.isClip) "video/mp4" else "image/jpeg") }
            },
            onDismiss = { detailsOpen = false },
            clipFacts = clipFacts,
        )
    }

    pendingCancelClip?.let { doomed ->
        SilvrDialog(
            title = "Cancel developing?",
            message = "This stops developing and permanently deletes the clip and its RAW frames.",
            onDismiss = { pendingCancelClip = null },
            confirmLabel = "Cancel clip",
            dismissLabel = "Keep",
            onConfirm = {
                pendingCancelClip = null
                deleteEntries(listOf(doomed))
            },
            destructive = true,
        )
    }

    pendingDeleteSingle?.let { doomed ->
        val isFailedClip = doomed.isClip && doomed.info.developed == null
        SilvrDialog(
            title = if (doomed.isClip) "Delete clip?" else "Delete photo?",
            message = when {
                isFailedClip -> "This permanently deletes the failed clip and its RAW frames."
                doomed.isClip -> "This removes the clip from Silvr and moves its gallery copy to trash."
                else -> "This removes the photo from Silvr and moves its gallery copy to trash."
            },
            onDismiss = { pendingDeleteSingle = null },
            confirmLabel = "Delete",
            onConfirm = {
                pendingDeleteSingle = null
                deleteEntries(listOf(doomed))
            },
            destructive = true,
        )
    }

    applyLookTargets?.let { targets ->
        val photoTargets = remember(targets) { RollBrowser.photosOnly(targets) }
        val skippedClips = targets.size - photoTargets.size
        val lastEditedEntry = remember(allEntries, shot.id) {
            RollBrowser.findLastEdited(allEntries, shot.id)
        }
        val baseRecipe = lastEditedEntry?.info?.recipe ?: info.recipe
        val presetLooks = remember(baseRecipe, catalog) {
            val cat = catalog
            if (cat != null) BUILT_IN_PRESETS.map { it.toUserRecipe(baseRecipe, cat) } else emptyList()
        }
        ApplyLookModal(
            targetCount = photoTargets.size,
            lastEditedEntry = lastEditedEntry,
            savedLooks = savedRecipes,
            presetLooks = presetLooks,
            catalog = catalog,
            onPickLook = { pickedLook ->
                applyLookTargets = null
                selectMode = false
                selectedIds.clear()
                scope.launch {
                    val updatedEntries = withContext(Dispatchers.IO) {
                        RollBrowser.applyLookToShots(photoTargets.map { it.shot }, pickedLook)
                            .mapNotNull(RollBrowser::loadEntry)
                    }
                    if (updatedEntries.isEmpty()) return@launch
                    val byId = updatedEntries.associateBy { it.shot.id }
                    entries = entries.map { byId[it.shot.id] ?: it }
                    updatedEntries.forEach { markShotThumbnailEdited(it.shot.id) }
                    s.developer.developBatch(updatedEntries.map { it.shot }, keepOriginal = false)
                    s.haptics.confirm()
                    tickerMessage = "Queued ${updatedEntries.size} photo${if (updatedEntries.size == 1) "" else "s"} to develop"
                }
            },
            onDismiss = { applyLookTargets = null },
            skippedClips = skippedClips,
        )
    }

    contactSheetTargets?.let { targets ->
        val photoTargets = remember(targets) { RollBrowser.photosOnly(targets) }
        val skippedClips = targets.size - photoTargets.size
        ContactSheetModal(
            entries = photoTargets,
            catalog = catalog,
            revisions = revisions,
            initialPaper = sheetPaper,
            onPaperChanged = { paper ->
                sheetPaper = paper
                scope.launch {
                    s.settings.update { it.copy(contactSheetDarkPaper = paper == ContactSheetPaper.Darkroom) }
                }
            },
            onExport = { options, shareAfter ->
                val resultUri = withContext(Dispatchers.IO) {
                    val tmp = File(context.cacheDir, "silvr_contact_sheet_${System.currentTimeMillis()}.jpg")
                    try {
                        val rendered = ContactSheet.renderToFile(context, photoTargets, catalog, options, tmp)
                        if (!rendered) return@withContext null
                        s.store.saveContactSheet(tmp, options.title, photoTargets.firstOrNull()?.info?.takenAt ?: System.currentTimeMillis())
                    } finally {
                        tmp.delete()
                    }
                }
                if (resultUri != null) {
                    contactSheetTargets = null
                    s.haptics.confirm()
                    if (shareAfter) {
                        shareMediaUri(context, resultUri, "image/jpeg")
                    } else {
                        tickerMessage = "Saved the contact sheet to Pictures/Silvr"
                    }
                } else {
                    tickerMessage = "Couldn't make the contact sheet"
                }
            },
            onDismiss = { contactSheetTargets = null },
            skippedClips = skippedClips,
        )
    }
}

@Composable
private fun ShotPage(shot: Shot, info: ShotInfo?, revision: Int, current: Boolean, onTap: () -> Unit, onZoomed: (Boolean) -> Unit) {
    val context = LocalContext.current
    val developed = info?.developed
    val image by produceState<ImageBitmap?>(null, shot.id, developed, info?.recipe, revision) {
        value = withContext(Dispatchers.IO) { loadImage(context, shot, developed) }
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        image?.let { ZoomableImage(it, shot.id, current, onTap, onZoomed) }
        if (info != null && isEntryDeveloping(info)) {
            DevelopIndicator()
        }
    }
}

@Composable
private fun ZoomableImage(image: ImageBitmap, key: String, current: Boolean, onTap: () -> Unit, onZoomed: (Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    val reducedMotion = rememberReducedMotion()
    val zoomSpatialSpec = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.defaultSpatialSpec()
    val scale = remember(key) { Animatable(1f) }
    val offsetX = remember(key) { Animatable(0f) }
    val offsetY = remember(key) { Animatable(0f) }
    // A page left zoomed is unzoomed when you come back to it, as the viewer expects.
    LaunchedEffect(current) {
        if (!current) {
            scale.snapTo(1f)
            offsetX.snapTo(0f)
            offsetY.snapTo(0f)
        }
    }
    fun clamp(x: Float, y: Float, w: Float, h: Float, sc: Float): Offset {
        val mx = w * (sc - 1f) / 2f
        val my = h * (sc - 1f) / 2f
        return Offset(x.coerceIn(-mx, mx), y.coerceIn(-my, my))
    }
    Image(
        image,
        contentDescription = "Photo",
        contentScale = ContentScale.Fit,
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(key) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val fingers = event.changes.count { it.pressed }
                        if (fingers >= 2 || scale.value > 1f) {
                            val nextScale = (scale.value * event.calculateZoom()).coerceIn(1f, 5f)
                            val pan = event.calculatePan()
                            val nextOffset = if (nextScale <= 1f) Offset.Zero else clamp(offsetX.value + pan.x, offsetY.value + pan.y, size.width.toFloat(), size.height.toFloat(), nextScale)
                            scope.launch {
                                scale.snapTo(nextScale)
                                offsetX.snapTo(nextOffset.x)
                                offsetY.snapTo(nextOffset.y)
                            }
                            onZoomed(nextScale > 1f)
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            .pointerInput(key) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = { at ->
                        val targetScale = if (scale.value > 1f) 1f else 2.5f
                        val center = Offset(size.width / 2f, size.height / 2f)
                        val targetOffset = if (targetScale <= 1f) Offset.Zero else clamp((center.x - at.x) * 1.5f, (center.y - at.y) * 1.5f, size.width.toFloat(), size.height.toFloat(), targetScale)
                        onZoomed(targetScale > 1f)
                        scope.launch { scale.animateTo(targetScale, zoomSpatialSpec) }
                        scope.launch { offsetX.animateTo(targetOffset.x, zoomSpatialSpec) }
                        scope.launch { offsetY.animateTo(targetOffset.y, zoomSpatialSpec) }
                    },
                )
            }
            .graphicsLayer {
                scaleX = scale.value
                scaleY = scale.value
                translationX = offsetX.value
                translationY = offsetY.value
            },
    )
}

private fun loadImage(context: Context, shot: Shot, developed: Uri?): ImageBitmap? {
    fun sampled(open: () -> java.io.InputStream?): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open()?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 2400) sample *= 2
        return open()?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
    }
    return runCatching {
        developed?.let { uri -> sampled { context.contentResolver.openInputStream(uri) } }?.asImageBitmap()
            ?: shot.viewfinder.takeIf { it.length() > 0 }?.let { f -> sampled { f.inputStream() } }?.asImageBitmap()
            ?: shot.cameraJpeg.takeIf { it.length() > 0 }?.let { f ->
                sampled { f.inputStream() }?.let { decoded ->
                    decoded.orientFromExif(f).also { oriented ->
                        if (oriented !== decoded) decoded.recycle()
                    }
                }?.asImageBitmap()
            }
    }.getOrNull()
}

internal fun dayGroupKey(millis: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
    val cal = Calendar.getInstance(timeZone).apply { timeInMillis = millis }
    return "%04d%02d%02d".format(
        Locale.US,
        cal.get(Calendar.YEAR),
        cal.get(Calendar.MONTH) + 1,
        cal.get(Calendar.DAY_OF_MONTH),
    )
}

internal fun formatDay(
    millis: Long,
    nowMillis: Long = System.currentTimeMillis(),
    locale: Locale = Locale.getDefault(),
    timeZone: TimeZone = TimeZone.getDefault(),
): String {
    val taken = Calendar.getInstance(timeZone).apply { timeInMillis = millis }
    val today = Calendar.getInstance(timeZone).apply { timeInMillis = nowMillis }
    val yesterday = Calendar.getInstance(timeZone).apply {
        timeInMillis = nowMillis
        add(Calendar.DAY_OF_YEAR, -1)
    }
    fun sameDay(a: Calendar, b: Calendar) =
        a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
    return when {
        sameDay(taken, today) -> "Today"
        sameDay(taken, yesterday) -> "Yesterday"
        taken.get(Calendar.YEAR) == today.get(Calendar.YEAR) ->
            SimpleDateFormat("d MMM", locale).apply { this.timeZone = timeZone }.format(Date(millis))
        else ->
            SimpleDateFormat("d MMM yyyy", locale).apply { this.timeZone = timeZone }.format(Date(millis))
    }
}

private fun shareMediaUri(context: Context, uri: Uri, mimeType: String) {
    val send = Intent(Intent.ACTION_SEND)
        .setType(mimeType)
        .putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    runCatching { context.startActivity(Intent.createChooser(send, null)) }
        .onFailure { Log.w("ViewerScreen", "Couldn't open share chooser for $uri", it) }
}

private fun openMediaInPhotos(context: Context, uri: Uri, mimeType: String) {
    val attempts = listOf(
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, mimeType).setPackage(VIEWER_GOOGLE_PHOTOS),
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

private const val VIEWER_GOOGLE_PHOTOS = "com.google.android.apps.photos"

private data class DeleteOutcome(
    val readyIds: Set<String>,
    val consentIds: Set<String>,
    val consentUris: List<Uri>,
)

/**
 * Deletes or trashes each shot's gallery copy without triggering a second OS confirmation dialog
 * whenever Silvr owns the MediaStore row; falls back to [MediaStore.createTrashRequest] only for
 * rows owned externally (for example after an uninstall/reinstall or manual import).
 */
private fun deleteDevelopedMedia(context: Context, targets: List<Shot>): DeleteOutcome {
    val resolver = context.contentResolver
    val readyIds = linkedSetOf<String>()
    val consentIds = linkedSetOf<String>()
    val consentUris = mutableListOf<Uri>()
    for (shot in targets) {
        val uri = shot.read()?.developed
        if (uri == null) {
            readyIds.add(shot.id)
            continue
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            runCatching { resolver.delete(uri, null, null) }
            readyIds.add(shot.id)
            continue
        }
        if (isUriInGalleryTrash(resolver, uri)) {
            readyIds.add(shot.id)
            continue
        }
        val (inStore, owner) = runCatching {
            resolver.query(uri, arrayOf(MediaStore.MediaColumns.OWNER_PACKAGE_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) true to c.getString(0) else false to null
            } ?: (false to null)
        }.getOrElse { true to null }
        if (!inStore) {
            val missing = runCatching { resolver.openFileDescriptor(uri, "r")?.close() }.exceptionOrNull() is java.io.FileNotFoundException
            if (missing) {
                readyIds.add(shot.id)
                continue
            }
        }
        val trashed = runCatching {
            val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 1) }
            resolver.update(uri, values, null, null)
        }
        if ((trashed.getOrNull() ?: 0) > 0) {
            Log.i("ViewerScreen", "Trashed owned photo without system prompt: $uri")
            readyIds.add(shot.id)
            continue
        }
        val trashErr = trashed.exceptionOrNull()
        if (owner == context.packageName) {
            val deleted = runCatching { resolver.delete(uri, null, null) }
            if ((deleted.getOrNull() ?: 0) > 0) {
                Log.w("ViewerScreen", "Direct IS_TRASHED failed (${trashErr?.message}); deleted owned photo directly: $uri")
                readyIds.add(shot.id)
                continue
            }
        }
        Log.w("ViewerScreen", "Falling back to system trash consent (owner=$owner, err=${trashErr?.message}): $uri")
        consentIds.add(shot.id)
        consentUris.add(uri)
    }
    return DeleteOutcome(readyIds, consentIds, consentUris)
}

/** [bins] averaged down to [count] bins, scaled so the fullest is 1. */
internal fun resampleBins(bins: FloatArray, count: Int): FloatArray {
    if (bins.isEmpty() || count <= 0) return FloatArray(0)
    val out = FloatArray(count) { i ->
        val from = i * bins.size / count
        val to = ((i + 1) * bins.size / count).coerceAtLeast(from + 1)
        var sum = 0f
        for (k in from until to) sum += bins[k]
        sum / (to - from)
    }
    val top = out.maxOrNull()?.takeIf { it > 0f } ?: return out
    return FloatArray(count) { out[it] / top }
}
