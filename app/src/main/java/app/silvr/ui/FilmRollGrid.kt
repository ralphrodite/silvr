package app.silvr.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import app.silvr.capture.ClipDevelopQueue
import app.silvr.capture.RollBrowser
import app.silvr.capture.RollEntry
import app.silvr.capture.RollFilter
import app.silvr.capture.ShotInfo
import app.silvr.engine.NegsCatalog
import app.silvr.film.FILM_MAKERS
import app.silvr.ui.expressive.ChipChoice
import app.silvr.ui.expressive.SilvrDialog
import app.silvr.ui.expressive.SilvrFloatingToolbar
import app.silvr.ui.expressive.SilvrScreen
import app.silvr.ui.expressive.SilvrTopBar
import app.silvr.ui.expressive.StatusPill
import app.silvr.ui.expressive.StatusTone
import app.silvr.ui.expressive.TileDevelopRing
import app.silvr.ui.expressive.ToolbarItem
import app.silvr.ui.expressive.silvrToolbarEnter
import app.silvr.ui.expressive.silvrToolbarExit
import java.util.Locale

// Silvr Expressive roll grid (docs/plan-ui-rebuild-m3-expressive.md, docs/plan-video-mode.md Step 3):
// dynamic top bar and scrollable ChipChoice filter bar over a three-column grid on the neutral matte,
// developing photo and clip tiles marked with the wavy ring, and selection mode driven by a contextual
// top bar and floating toolbar.

internal fun rollFilterLabel(filter: RollFilter): String = when (filter) {
    RollFilter.All -> "All"
    RollFilter.Favorites -> "Favs"
    RollFilter.Clips -> "Clips"
    RollFilter.RawHdr -> "HDR"
    RollFilter.Film -> "Film"
}

internal fun rollFilterDescription(filter: RollFilter): String = when (filter) {
    RollFilter.All -> "All shots"
    RollFilter.Favorites -> "Favourites"
    RollFilter.Clips -> "Video clips"
    RollFilter.RawHdr -> "RAW HDR shots"
    RollFilter.Film -> "Filter by film stock"
}

/** Whether a shot is still waiting for its developed image without an error. */
internal fun isEntryDeveloping(info: ShotInfo): Boolean =
    (info.developed == null || info.needsDevelop) && info.error == null

/** Whether a shot's last develop failed and hasn't produced its developed image yet. */
internal fun isEntryFailed(info: ShotInfo): Boolean =
    (info.developed == null || info.needsDevelop) && info.error != null

/** Tabular elapsed or total video timestamp: `"0:00"`, `"0:12"`, `"1:05"`, `"1:02:03"`. */
internal fun formatTimestamp(ms: Long): String {
    val totalSec = ms.coerceAtLeast(0L) / 1000L
    val hours = totalSec / 3600L
    val minutes = (totalSec % 3600L) / 60L
    val seconds = totalSec % 60L
    return if (hours > 0L) {
        "%d:%02d:%02d".format(Locale.US, hours, minutes, seconds)
    } else {
        "%d:%02d".format(Locale.US, minutes, seconds)
    }
}

/** Tabular clip duration pill: `"0:12"`, `"1:05"`, or null when length is unknown (<= 0). */
internal fun formatClipDuration(ms: Long): String? =
    if (ms <= 0L) null else formatTimestamp(ms.coerceAtLeast(1000L))

internal enum class ClipStatus { Developing, Developed, Failed }

internal data class ClipTileState(
    val status: ClipStatus,
    val durationText: String?,
    val progress: Float?,
    val percent: Int?,
    val activeInQueue: Boolean,
    val paused: Boolean,
)

/** Derives a clip's roll-tile and Viewer state from its persisted [info] and live [queueProgress]. */
internal fun clipTileState(
    shotId: String,
    info: ShotInfo,
    queueProgress: ClipDevelopQueue.Progress = ClipDevelopQueue.Progress(),
    hasDeveloped: Boolean = info.developed != null,
): ClipTileState {
    val status = when {
        hasDeveloped -> ClipStatus.Developed
        info.error != null -> ClipStatus.Failed
        else -> ClipStatus.Developing
    }
    val durationText = info.clip?.let { formatClipDuration(it.lengthMs) }
    if (status != ClipStatus.Developing) {
        return ClipTileState(
            status = status,
            durationText = durationText,
            progress = null,
            percent = null,
            activeInQueue = false,
            paused = false,
        )
    }
    val active = queueProgress.clipId == shotId
    val hasTotal = active && queueProgress.total > 0
    val progress = if (hasTotal) {
        (queueProgress.done.toFloat() / queueProgress.total.toFloat()).coerceIn(0f, 1f)
    } else {
        null
    }
    val percent = if (hasTotal) queueProgress.percent else null
    return ClipTileState(
        status = status,
        durationText = durationText,
        progress = progress,
        percent = percent,
        activeInQueue = active,
        paused = active && queueProgress.paused,
    )
}

/** Live status copy for a developing clip (`"Developing clip · 37%"`, `"Waiting to develop"`, etc.). */
internal fun clipDevelopLabel(state: ClipTileState): String = when {
    state.paused && state.percent != null -> "Paused · ${state.percent}%"
    state.paused -> "Paused"
    state.activeInQueue && state.percent != null -> "Developing clip · ${state.percent}%"
    state.activeInQueue -> "Developing clip"
    else -> "Waiting to develop"
}

/** Note shown when a photo-only batch tool skips clips (`"Photos only · 1 clip skipped"`). */
internal fun clipSkipNote(skippedClips: Int): String? = when {
    skippedClips <= 0 -> null
    skippedClips == 1 -> "Photos only · 1 clip skipped"
    else -> "Photos only · $skippedClips clips skipped"
}

internal data class RollSelectionSummary(
    val totalCount: Int,
    val photoCount: Int,
    val clipCount: Int,
    val inFlightClipCount: Int,
    val canApplyLook: Boolean,
    val canContactSheet: Boolean,
    val allFavorite: Boolean,
    val clipSkipNote: String?,
)

/** Batch capability and skip-note rules for a roll selection of photos and/or clips. */
internal fun summarizeRollSelection(
    selected: List<RollEntry>,
    isDeveloping: (RollEntry) -> Boolean = { isEntryDeveloping(it.info) },
): RollSelectionSummary {
    val clips = selected.count { it.isClip }
    val photos = selected.size - clips
    val inFlight = selected.count { it.isClip && isDeveloping(it) }
    val mixed = photos > 0 && clips > 0
    return RollSelectionSummary(
        totalCount = selected.size,
        photoCount = photos,
        clipCount = clips,
        inFlightClipCount = inFlight,
        canApplyLook = photos > 0,
        canContactSheet = photos > 0,
        allFavorite = selected.isNotEmpty() && selected.all { it.info.favorite },
        clipSkipNote = if (mixed) clipSkipNote(clips) else null,
    )
}

internal fun batchDeleteDialogCopy(summary: RollSelectionSummary): Pair<String, String> {
    val title = when {
        summary.clipCount == 0 -> "Delete ${summary.photoCount} ${if (summary.photoCount == 1) "photo" else "photos"}?"
        summary.photoCount == 0 -> "Delete ${summary.clipCount} ${if (summary.clipCount == 1) "clip" else "clips"}?"
        else -> "Delete ${summary.totalCount} items?"
    }
    val message = when {
        summary.inFlightClipCount > 0 && summary.inFlightClipCount == summary.totalCount ->
            if (summary.inFlightClipCount == 1) {
                "This cancels developing and deletes the clip and its RAW frames."
            } else {
                "Developing clips will be cancelled and deleted immediately."
            }
        summary.inFlightClipCount > 0 ->
            "Developing clips will be cancelled and deleted; saved items will move to trash."
        summary.photoCount == 0 ->
            "Selected clips will be removed from Silvr and moved to trash."
        summary.clipCount == 0 ->
            "Selected photos will be removed from Silvr and moved to trash."
        else ->
            "Selected photos and clips will be removed from Silvr and moved to trash."
    }
    return title to message
}

internal fun dayCountSubtitle(entries: List<RollEntry>): String =
    photosAndClipsCount(entries.size, entries.count { it.isClip })

/** "3 shots", "1 clip", or "3 shots · 1 clip" for [total] items of which [clips] are clips. */
internal fun photosAndClipsCount(total: Int, clips: Int): String {
    val photos = total - clips
    return when {
        clips == 0 -> "$photos ${if (photos == 1) "shot" else "shots"}"
        photos == 0 -> "$clips ${if (clips == 1) "clip" else "clips"}"
        else -> "$photos ${if (photos == 1) "shot" else "shots"} · $clips ${if (clips == 1) "clip" else "clips"}"
    }
}

/**
 * Subtitle under "Roll" in the top bar: what's shown, counted as the day sections count it (shots
 * and clips), plus developing status when work is active.
 */
internal fun rollHeaderSubtitle(
    shownCount: Int,
    developingCount: Int,
    batchDone: Int = 0,
    batchTotal: Int = 0,
    clipCount: Int = 0,
): String {
    if (batchTotal > 0) return "Developing $batchDone of $batchTotal"
    val shots = photosAndClipsCount(shownCount, clipCount)
    return if (developingCount > 0) "$shots · $developingCount developing" else shots
}

@Composable
internal fun FilmRollGrid(
    entries: List<RollEntry>,
    catalog: NegsCatalog?,
    revisions: Map<String, Int>,
    filter: RollFilter,
    filmFilterId: String?,
    selectMode: Boolean,
    selectedIds: Map<String, Boolean>,
    batchDevelopDone: Int,
    batchDevelopTotal: Int,
    onBackToPager: () -> Unit,
    onToggleSelectMode: () -> Unit,
    onFilter: (RollFilter) -> Unit,
    onFilmFilter: (String) -> Unit,
    onOpenEntry: (RollEntry, TransformOrigin) -> Unit,
    onToggleSelect: (RollEntry) -> Unit,
    onStartSelectWith: (RollEntry) -> Unit,
    onToggleDay: (List<RollEntry>) -> Unit,
    onPrintDay: (List<RollEntry>) -> Unit,
    onBatchApplyLook: () -> Unit,
    onBatchContactSheet: () -> Unit,
    onBatchFavorite: () -> Unit,
    onBatchDelete: () -> Unit,
    clipProgress: ClipDevelopQueue.Progress = ClipDevelopQueue.Progress(),
    onRetryClip: (RollEntry) -> Unit = {},
) {
    val distinctFilms = remember(entries) { RollBrowser.distinctFilmIds(entries) }
    val filtered = remember(entries, filter, filmFilterId) { RollBrowser.filterEntries(entries, filter, filmFilterId) }
    val grouped = remember(filtered) { filtered.groupBy { dayGroupKey(it.info.takenAt) } }
    val selectedFiltered = filtered.filter { selectedIds[it.shot.id] == true }
    val selection = summarizeRollSelection(selectedFiltered)
    val chosenCount = selection.totalCount
    val hasSelection = chosenCount > 0
    val developingCount = remember(filtered) { filtered.count { isEntryDeveloping(it.info) } }
    var confirmDelete by remember { mutableStateOf(false) }
    val reducedMotion = rememberReducedMotion()
    val fadeSpec = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.fastEffectsSpec()
    var rootCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val tileOrigins = remember { mutableMapOf<String, TransformOrigin>() }

    fun theme(filmId: String): FilmTheme {
        val profile = catalog?.profiles?.get(filmId)
        return FilmPalette.forId(
            id = filmId,
            name = profile?.name ?: filmId,
            bw = profile?.bw == true,
            reversal = profile?.positive == true,
            cine = profile?.cine == true,
        )
    }

    fun filmWord(filmId: String): String {
        val name = catalog?.profiles?.get(filmId)?.name ?: return theme(filmId).code
        val maker = name.substringBefore(' ')
        return if (' ' in name && maker.lowercase() in FILM_MAKERS) name.substringAfter(' ') else name
    }

    val headerSubtitle = if (selectMode) {
        if (hasSelection) "$chosenCount of ${filtered.size}" else "Tap items to select"
    } else {
        rollHeaderSubtitle(
            shownCount = filtered.size,
            developingCount = developingCount,
            batchDone = batchDevelopDone,
            batchTotal = batchDevelopTotal,
            clipCount = filtered.count { it.isClip },
        )
    }
    val headerSubtitleIsLive = !selectMode && (batchDevelopTotal > 0 || developingCount > 0)

    val scheme = MaterialTheme.colorScheme
    SilvrScreen(
        containerColor = scheme.surface,
        topBar = {
            SilvrTopBar(
                title = if (selectMode) {
                    if (hasSelection) "$chosenCount selected" else "Select items"
                } else {
                    "Roll"
                },
                subtitle = headerSubtitle,
                onBack = if (selectMode) onToggleSelectMode else onBackToPager,
                backDescription = if (selectMode) "Stop selecting" else "Back",
                backSymbol = if (selectMode) Symbol.Close else Symbol.ArrowBack,
                containerColor = if (selectMode) scheme.surfaceContainer else scheme.surface,
                subtitleColor = if (headerSubtitleIsLive) SilvrColors.live else scheme.onSurfaceVariant,
            ) {
                TextButton(
                    onClick = onToggleSelectMode,
                    modifier = Modifier
                        .defaultMinSize(minHeight = SilvrSize.TouchTarget)
                        .semantics { contentDescription = if (selectMode) "Stop selecting" else "Select items" },
                ) {
                    Text(
                        if (selectMode) "Done" else "Select",
                        color = scheme.primary,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        },
    ) { innerPadding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(top = innerPadding.calculateTopPadding()),
        ) {
            // Dynamic tonal filter header above the neutral photo matte (5-chip scrollable bar).
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(scheme.surface)
                    .padding(start = Space.x4, end = Space.x4, top = Space.x1, bottom = Space.x3),
                verticalArrangement = Arrangement.spacedBy(Space.x2),
            ) {
                ChipChoice(
                    options = RollFilter.entries,
                    selected = filter,
                    label = ::rollFilterLabel,
                    onSelect = onFilter,
                    description = "Filter roll",
                    optionDescription = ::rollFilterDescription,
                )
                if (filter == RollFilter.Film && distinctFilms.isNotEmpty()) {
                    ChipChoice(
                        options = listOf<String?>(null) + distinctFilms,
                        selected = filmFilterId,
                        label = { it?.let(::filmWord) ?: "Any" },
                        onSelect = { fid -> if (fid == null) filmFilterId?.let(onFilmFilter) else onFilmFilter(fid) },
                        description = "Film stock",
                    )
                }
            }

            // Neutral Matte Rule: the photo and clip grid and its day headers sit on achromatic #0E0E0E.
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(SilvrColors.photoMatte)
                    .onGloballyPositioned { rootCoords = it },
            ) {
                AnimatedContent(
                    targetState = filtered.isEmpty(),
                    transitionSpec = { fadeIn(fadeSpec) togetherWith fadeOut(fadeSpec) },
                    label = "rollGridEmpty",
                ) { empty ->
                if (empty) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            when (filter) {
                                RollFilter.All -> "No shots in this roll yet."
                                RollFilter.Favorites -> "No favourite shots yet."
                                RollFilter.Clips -> "No video clips yet."
                                RollFilter.RawHdr -> "No RAW HDR or Night shots."
                                RollFilter.Film -> "No shots on this film."
                            },
                            Modifier.padding(Space.x6),
                            color = SilvrColors.onPhotoMatteVariant,
                            style = MaterialTheme.typography.bodyLarge,
                            textAlign = TextAlign.Center,
                        )
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = Space.x1,
                            end = Space.x1,
                            top = Space.x2,
                            bottom = innerPadding.calculateBottomPadding() + when {
                                selectMode && hasSelection && selection.clipSkipNote != null ->
                                    SilvrSize.FloatingToolbarClearance + Space.x12
                                selectMode && hasSelection -> SilvrSize.FloatingToolbarClearance
                                else -> Space.x6
                            },
                        ),
                        horizontalArrangement = Arrangement.spacedBy(Space.x1),
                        verticalArrangement = Arrangement.spacedBy(Space.x1),
                    ) {
                        grouped.forEach { (dayKey, dayEntries) ->
                            val dayLabel = formatDay(dayEntries.first().info.takenAt)
                            item(key = "header_$dayKey", span = { GridItemSpan(maxLineSpan) }) {
                                val allDaySelected = dayEntries.all { selectedIds[it.shot.id] == true }
                                val dayHasPhotos = dayEntries.any { !it.isClip }
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .animateItem()
                                        .padding(horizontal = Space.x3, vertical = Space.x2),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(Space.x2),
                                ) {
                                    Column(Modifier.weight(1f).semantics(mergeDescendants = true) { heading() }) {
                                        Text(
                                            dayLabel,
                                            color = SilvrColors.onPhotoMatte,
                                            style = MaterialTheme.typography.titleSmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            dayCountSubtitle(dayEntries),
                                            color = SilvrColors.onPhotoMatteVariant,
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                    if (!selectMode && dayHasPhotos) {
                                        TextButton(
                                            onClick = { onPrintDay(dayEntries) },
                                            colors = ButtonDefaults.textButtonColors(contentColor = SilvrColors.onPhotoMatte),
                                            modifier = Modifier
                                                .defaultMinSize(minHeight = SilvrSize.TouchTarget)
                                                .semantics { contentDescription = "Contact sheet of $dayLabel" },
                                        ) {
                                            Text("Contact sheet", style = MaterialTheme.typography.labelMedium)
                                        }
                                    } else if (selectMode) {
                                        TextButton(
                                            onClick = { onToggleDay(dayEntries) },
                                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.primary),
                                            modifier = Modifier
                                                .defaultMinSize(minHeight = SilvrSize.TouchTarget)
                                                .semantics {
                                                    contentDescription = if (allDaySelected) "Deselect $dayLabel" else "Select all of $dayLabel"
                                                },
                                        ) {
                                            Text(if (allDaySelected) "None" else "All", style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                }
                            }
                            items(dayEntries, key = { it.shot.id }) { entry ->
                                Box(
                                    Modifier
                                        .animateItem()
                                        .onGloballyPositioned { coords ->
                                            val root = rootCoords
                                            if (root != null && root.isAttached && coords.isAttached && root.size.width > 0 && root.size.height > 0) {
                                                val box = root.localBoundingBoxOf(coords, clipBounds = false)
                                                tileOrigins[entry.shot.id] = TransformOrigin(
                                                    (box.center.x / root.size.width).coerceIn(0f, 1f),
                                                    (box.center.y / root.size.height).coerceIn(0f, 1f),
                                                )
                                            }
                                        },
                                ) {
                                    RollTile(
                                        entry = entry,
                                        revision = revisions[entry.shot.id] ?: 0,
                                        code = theme(entry.filmId).code,
                                        film = filmWord(entry.filmId),
                                        clipState = if (entry.isClip) clipTileState(entry.shot.id, entry.info, clipProgress) else null,
                                        selectMode = selectMode,
                                        picked = selectedIds[entry.shot.id] == true,
                                        onClick = {
                                            if (selectMode) {
                                                onToggleSelect(entry)
                                            } else {
                                                onOpenEntry(entry, tileOrigins[entry.shot.id] ?: TransformOrigin.Center)
                                            }
                                        },
                                        onLongClick = { if (!selectMode) onStartSelectWith(entry) },
                                        onRetryClip = { onRetryClip(entry) },
                                    )
                                }
                            }
                        }
                    }
                }
                }

                // Floating selection toolbar (plan, "Roll grid"): Apply look, Contact sheet, Favourite, Delete.
                androidx.compose.animation.AnimatedVisibility(
                    visible = selectMode && hasSelection,
                    enter = silvrToolbarEnter(reducedMotion),
                    exit = silvrToolbarExit(reducedMotion),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(bottom = Space.x4),
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(Space.x2),
                    ) {
                        selection.clipSkipNote?.let { note ->
                            StatusPill(text = note, tone = StatusTone.Neutral)
                        }
                        SilvrFloatingToolbar(
                            items = listOf(
                                ToolbarItem(
                                    symbol = Symbol.Style,
                                    label = "Apply look",
                                    onClick = onBatchApplyLook,
                                    enabled = selection.canApplyLook,
                                ),
                                ToolbarItem(
                                    symbol = Symbol.Frame,
                                    label = "Contact sheet",
                                    onClick = onBatchContactSheet,
                                    enabled = selection.canContactSheet,
                                ),
                                ToolbarItem(
                                    symbol = Symbol.Favorite,
                                    label = if (selection.allFavorite) "Remove from favourites" else "Add to favourites",
                                    onClick = onBatchFavorite,
                                    active = selection.allFavorite,
                                ),
                                ToolbarItem(
                                    symbol = Symbol.Delete,
                                    label = "Delete selected",
                                    onClick = { confirmDelete = true },
                                    destructive = true,
                                ),
                            ),
                        )
                    }
                }
            }
        }
    }

    if (confirmDelete && hasSelection) {
        val (deleteTitle, deleteMessage) = batchDeleteDialogCopy(selection)
        SilvrDialog(
            title = deleteTitle,
            message = deleteMessage,
            onDismiss = { confirmDelete = false },
            confirmLabel = "Delete",
            onConfirm = {
                confirmDelete = false
                onBatchDelete()
            },
            destructive = true,
        )
    }
}

/** One photo or clip tile on the neutral matte: corner tags, wavy develop ring, and selection state. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RollTile(
    entry: RollEntry,
    revision: Int,
    code: String,
    film: String,
    clipState: ClipTileState?,
    selectMode: Boolean,
    picked: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onRetryClip: () -> Unit,
) {
    val developing = if (clipState != null) clipState.status == ClipStatus.Developing else isEntryDeveloping(entry.info)
    val failed = if (clipState != null) clipState.status == ClipStatus.Failed else isEntryFailed(entry.info)
    val described = listOfNotNull(
        if (clipState != null) "Clip" else "Photo",
        film,
        clipState?.durationText,
        if (entry.isHdr) "HDR" else null,
        when {
            clipState != null && developing -> clipDevelopLabel(clipState)
            developing -> "developing"
            else -> null
        },
        if (failed) "develop failed" else null,
        if (entry.info.favorite) "favourite" else null,
    ).joinToString(", ")

    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(SilvrShape.ExtraSmall)
            .then(
                if (picked) {
                    Modifier.border(SilvrSize.SelectedOutline, MaterialTheme.colorScheme.primary, SilvrShape.ExtraSmall)
                } else {
                    Modifier
                },
            ),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .combinedClickable(
                    role = if (selectMode) Role.Checkbox else Role.Button,
                    onClickLabel = if (selectMode) null else "Open",
                    onLongClickLabel = if (selectMode) null else "Select",
                    onClick = onClick,
                    onLongClick = onLongClick,
                )
                .clearAndSetSemantics {
                    contentDescription = described
                    if (selectMode) selected = picked
                },
        ) {
            Thumb(entry.shot, revision, Modifier.fillMaxSize())

            if (clipState != null) {
                when (clipState.status) {
                    ClipStatus.Developing -> {
                        TileDevelopRing(
                            modifier = Modifier.align(Alignment.TopEnd).padding(Space.x1),
                            progress = clipState.progress,
                        )
                    }
                    ClipStatus.Failed -> {
                        Box(Modifier.fillMaxSize().background(SilvrColors.scrim))
                    }
                    ClipStatus.Developed -> Unit
                }
            } else if (developing) {
                TileDevelopRing(Modifier.align(Alignment.Center))
            } else if (failed) {
                Surface(
                    Modifier.align(Alignment.Center),
                    shape = SilvrShape.Small,
                    color = SilvrColors.errorContainer,
                ) {
                    Text(
                        "Failed",
                        Modifier.padding(horizontal = Space.x2, vertical = Space.x1),
                        color = SilvrColors.onErrorContainer,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                    )
                }
            }

            if (selectMode) {
                Box(
                    Modifier
                        .align(Alignment.TopStart)
                        .padding(Space.x2)
                        .size(SilvrSize.Icon)
                        .clip(SilvrShape.Full)
                        .background(if (picked) MaterialTheme.colorScheme.primary else Silvr.overlay)
                        .border(
                            Space.StateStroke,
                            if (picked) MaterialTheme.colorScheme.primary else SilvrColors.onPhotoMatte.copy(alpha = 0.7f),
                            SilvrShape.Full,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (picked) {
                        Icon(
                            painterResource(Symbol.Check.res),
                            contentDescription = null,
                            modifier = Modifier.size(SilvrSize.TileBadgeIcon),
                            tint = MaterialTheme.colorScheme.onPrimary,
                        )
                    }
                }
            }

            val topEndBusy = clipState != null && developing
            if (entry.info.favorite && (!topEndBusy || !selectMode)) {
                Box(
                    Modifier
                        .align(if (topEndBusy) Alignment.TopStart else Alignment.TopEnd)
                        .padding(Space.x1)
                        .size(SilvrSize.Icon)
                        .clip(SilvrShape.Full)
                        .background(Silvr.overlay),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painterResource(Symbol.Favorite.filled),
                        contentDescription = null,
                        modifier = Modifier.size(SilvrSize.TileBadgeIcon),
                        tint = SilvrColors.onPhotoMatte,
                    )
                }
            }

            if (!(clipState != null && failed)) {
                Surface(
                    Modifier.align(Alignment.BottomStart).padding(Space.x1),
                    shape = SilvrShape.ExtraSmall,
                    color = Silvr.overlay,
                ) {
                    Text(
                        if (entry.isHdr) "$code · HDR" else code,
                        Modifier.padding(horizontal = Space.x1),
                        color = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                    )
                }
            }

            if (clipState != null) {
                ClipDurationPill(
                    durationText = clipState.durationText,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(Space.x1),
                )
            }
        }

        if (clipState != null && failed) {
            ClipFailedTileOverlay(
                showRetry = !selectMode,
                onRetry = onRetryClip,
                modifier = Modifier.align(Alignment.Center),
            )
        }
    }
}

/** Bottom-end tabular duration pill (`"0:12"` on `Silvr.overlay`) for clip tiles. */
@Composable
internal fun ClipDurationPill(
    durationText: String?,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = SilvrShape.ExtraSmall,
        color = Silvr.overlay,
    ) {
        if (durationText != null) {
            Text(
                durationText,
                Modifier.padding(horizontal = Space.x1),
                color = MaterialTheme.colorScheme.onSurface,
                style = Silvr.tabular.small,
                maxLines = 1,
            )
        } else {
            Icon(
                painterResource(Symbol.Videocam.res),
                contentDescription = null,
                modifier = Modifier.padding(Space.x1).size(SilvrSize.TileBadgeIcon),
                tint = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

/** Centered failure state over a failed clip tile's poster: `"Develop failed"` + crimson `Retry`. */
@Composable
internal fun ClipFailedTileOverlay(
    showRetry: Boolean,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(horizontal = Space.x1),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Space.x1),
    ) {
        Text(
            "Develop failed",
            color = SilvrColors.onPhotoMatte,
            style = MaterialTheme.typography.labelSmall,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (showRetry) {
            Surface(
                onClick = onRetry,
                shape = SilvrShape.Full,
                color = SilvrColors.errorContainer,
                contentColor = SilvrColors.onErrorContainer,
                border = BorderStroke(Space.StateStroke, SilvrColors.error.copy(alpha = 0.45f)),
                modifier = Modifier.semantics { contentDescription = "Retry developing clip" },
            ) {
                Row(
                    Modifier.padding(horizontal = Space.x2, vertical = Space.x1),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.x1),
                ) {
                    Icon(
                        painterResource(Symbol.Reset.res),
                        contentDescription = null,
                        modifier = Modifier.size(SilvrSize.TileBadgeIcon),
                    )
                    Text("Retry", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                }
            }
        }
    }
}
