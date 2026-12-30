package app.silvr.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import app.silvr.capture.Roll
import app.silvr.capture.orientFromExif
import app.silvr.glass.adaptiveGlass
import app.silvr.ui.expressive.ConnectedChoice
import app.silvr.ui.expressive.HeroBadge
import app.silvr.ui.expressive.SilvrCollapsingTopBar
import app.silvr.ui.expressive.SilvrDestructiveButton
import app.silvr.ui.expressive.SilvrDialog
import app.silvr.ui.expressive.SilvrScreen
import app.silvr.ui.expressive.SilvrWavyLinearProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// M3 Expressive RAW archive: collapsing medium header, wavy byte-share progress, connected filter
// group, 3-column DNG tile grid, and tonal destructive purge confirmation.

internal enum class RawFilter(val label: String) {
    All("All"),
    Old(">30 days"),
    Hdr("HDR"),
}

@Composable
fun RawFilesScreen(roll: Roll, @Suppress("UNUSED_PARAMETER") haptics: Haptics, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<Roll.RawEntry>?>(null) }
    var filter by remember { mutableStateOf(RawFilter.All) }
    var selecting by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var confirmPurge by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { entries = withContext(Dispatchers.IO) { roll.rawEntries() } }
    LaunchedEffect(message) {
        if (message != null) {
            delay(3000)
            message = null
        }
    }

    fun stopSelecting() {
        selecting = false
        selected = emptySet()
    }
    BackHandler(enabled = selecting) { stopSelecting() }

    val now = remember { System.currentTimeMillis() }
    val all = entries.orEmpty()
    val shown = all.filter {
        when (filter) {
            RawFilter.All -> true
            RawFilter.Old -> now - it.takenAt > Roll.OLD_RAW_MS
            RawFilter.Hdr -> it.hdr
        }
    }
    val chosen = shown.filter { it.shot.id in selected }
    val bytesShown = (if (selecting) chosen else shown).sumOf { it.rawBytes }
    val unsaved = chosen.count { it.developed == null }

    fun toggle(ids: Collection<String>, on: Boolean) {
        selected = if (on) selected + ids else selected - ids
        selecting = true
    }

    fun purge() {
        val doomed = chosen.map { it.shot }
        if (doomed.isEmpty()) return
        scope.launch {
            val freed = withContext(Dispatchers.IO) { roll.removeRaws(doomed) }
            entries = withContext(Dispatchers.IO) { roll.rawEntries() }
            stopSelecting()
            message = "Purged ${doomed.size} RAW${if (doomed.size == 1) "" else "s"}, freed ${formatBytes(freed)}"
        }
    }

    RawFilesContent(
        entries = entries,
        filter = filter,
        selecting = selecting,
        selected = selected,
        now = now,
        message = message,
        thumbnailFor = { entry ->
            val thumbnail by produceState<ImageBitmap?>(null, entry.shot.id) {
                value = withContext(Dispatchers.IO) { loadThumbnail(context, entry) }
            }
            thumbnail
        },
        onFilter = { filter = it },
        onToggleSelecting = { if (selecting) stopSelecting() else selecting = true },
        onToggle = ::toggle,
        onPurgeClick = { confirmPurge = true },
        onBack = { if (selecting) stopSelecting() else onBack() },
    )

    if (confirmPurge && chosen.isNotEmpty()) {
        val count = chosen.size
        val detail = if (unsaved > 0) {
            "$unsaved never saved: purging permanently deletes them. Saved gallery photos stay."
        } else {
            "Frees ${formatBytes(bytesShown)}. Gallery photos stay; purged RAWs can't be edited again."
        }
        SilvrDialog(
            title = "Purge $count RAW ${if (count == 1) "file" else "files"}?",
            message = detail,
            confirmLabel = "Purge",
            onConfirm = {
                confirmPurge = false
                purge()
            },
            onDismiss = { confirmPurge = false },
            dismissLabel = "Cancel",
            destructive = true,
        )
    }
}

@Composable
internal fun RawFilesContent(
    entries: List<Roll.RawEntry>?,
    filter: RawFilter,
    selecting: Boolean,
    selected: Set<String>,
    now: Long,
    message: String?,
    thumbnailFor: @Composable (Roll.RawEntry) -> ImageBitmap?,
    onFilter: (RawFilter) -> Unit,
    onToggleSelecting: () -> Unit,
    onToggle: (Collection<String>, Boolean) -> Unit,
    onPurgeClick: () -> Unit,
    onBack: () -> Unit,
) {
    val all = entries.orEmpty()
    val shown = all.filter {
        when (filter) {
            RawFilter.All -> true
            RawFilter.Old -> now - it.takenAt > Roll.OLD_RAW_MS
            RawFilter.Hdr -> it.hdr
        }
    }
    val chosen = shown.filter { it.shot.id in selected }
    val days = shown.groupBy { dayOf(it.takenAt) }
    val allShown = shown.isNotEmpty() && shown.all { it.shot.id in selected }

    val countShown = if (selecting) chosen.size else shown.size
    val bytesShown = (if (selecting) chosen else shown).sumOf { it.rawBytes }
    val totalBytes = all.sumOf { it.rawBytes }
    val unsaved = chosen.count { it.developed == null }
    val statusText: String? = when {
        message != null -> message
        entries == null -> null
        selecting && chosen.isEmpty() -> "Tap RAW files to select them"
        selecting && unsaved > 0 -> "$unsaved never saved: purging loses them"
        selecting -> "Gallery photos stay after a purge"
        else -> null
    }
    val statusWarn = selecting && unsaved > 0
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()

    app.silvr.glass.GlassScope(
        modifier = Modifier.fillMaxSize(),
        appearance = SilvrGlass.StillAppearance,
    ) {
        Box(Modifier.fillMaxSize()) {
            SilvrScreen(
                modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
                topBar = {
                    SilvrCollapsingTopBar(
                        title = if (selecting) "${chosen.size} selected" else "RAW archive",
                        subtitle = if (entries == null) {
                            "Measuring…"
                        } else {
                            val unit = when {
                                selecting -> "selected"
                                countShown == 1 -> "RAW"
                                else -> "RAWs"
                            }
                            "$countShown $unit · ${formatBytes(bytesShown)}"
                        },
                        tabularSubtitle = true,
                        onBack = onBack,
                        scrollBehavior = scrollBehavior,
                    ) {
                        if (all.isNotEmpty()) {
                            TextButton(
                                onClick = onToggleSelecting,
                                shapes = ButtonDefaults.shapes(
                                    shape = SilvrShape.Full,
                                    pressedShape = if (reducedMotion) SilvrShape.Full else SilvrShape.Medium,
                                ),
                                modifier = Modifier
                                    .defaultMinSize(minHeight = SilvrSize.TouchTarget)
                                    .semantics { contentDescription = if (selecting) "Stop selecting" else "Select RAWs" },
                            ) {
                                Text(if (selecting) "Done" else "Select", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                },
            ) { innerPadding ->
                Column(
                    Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                ) {
                    if (entries == null || all.isNotEmpty()) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Space.x4, vertical = Space.x2),
                            verticalArrangement = Arrangement.spacedBy(Space.x2),
                        ) {
                            if (entries == null) {
                                SilvrWavyLinearProgress()
                            } else if (totalBytes > 0L) {
                                val activeBytes = when {
                                    selecting -> bytesShown
                                    filter == RawFilter.All -> all.filter { now - it.takenAt > Roll.OLD_RAW_MS || it.developed == null }.sumOf { it.rawBytes }
                                    else -> bytesShown
                                }
                                if (activeBytes > 0L) {
                                    val activeShare = (activeBytes.toFloat() / totalBytes).coerceIn(0.08f, 1f)
                                    SilvrWavyLinearProgress(
                                        progress = { activeShare },
                                        color = if (statusWarn) SilvrColors.live else scheme.primary,
                                    )
                                }
                            }
                            if (all.isNotEmpty()) {
                                ConnectedChoice(
                                    options = RawFilter.entries,
                                    selected = filter,
                                    label = { it.label },
                                    onSelect = onFilter,
                                    description = "Show",
                                )
                            }
                            if (statusText != null) {
                                Text(
                                    statusText,
                                    color = if (statusWarn) SilvrColors.live else scheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }

                    val fadeSpec = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.fastEffectsSpec()
                    AnimatedContent(
                        targetState = when {
                            entries == null -> 0
                            shown.isEmpty() -> 1
                            else -> 2
                        },
                        modifier = Modifier.weight(1f),
                        transitionSpec = { fadeIn(fadeSpec) togetherWith fadeOut(fadeSpec) },
                        label = "rawArchiveState",
                    ) { state ->
                        when (state) {
                            0 -> Unit
                            1 -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Column(
                                    Modifier
                                        .widthIn(max = SilvrSize.AlertMaxWidth)
                                        .padding(Space.x6),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(Space.x3),
                                ) {
                                    HeroBadge(
                                        symbol = Symbol.Raw,
                                        containerColor = scheme.surfaceContainerHigh,
                                        contentColor = scheme.onSurfaceVariant,
                                    )
                                    Text(
                                        if (all.isEmpty()) "No RAWs kept" else "No matching RAWs",
                                        color = scheme.onSurface,
                                        style = MaterialTheme.typography.headlineSmall,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.semantics { heading() },
                                    )
                                    Text(
                                        when {
                                            all.isEmpty() -> "RAW and HDR shots keep their DNG here so you can develop them again. Gallery photos are never touched."
                                            filter == RawFilter.Old -> "None of your kept RAWs are over 30 days old."
                                            else -> "None of your kept RAWs are merged HDR bursts."
                                        },
                                        color = scheme.onSurfaceVariant,
                                        style = MaterialTheme.typography.bodyMedium,
                                        textAlign = TextAlign.Center,
                                    )
                                    if (all.isNotEmpty()) {
                                        FilledTonalButton(
                                            onClick = { onFilter(RawFilter.All) },
                                            shapes = ButtonDefaults.shapes(
                                                shape = SilvrShape.Full,
                                                pressedShape = if (reducedMotion) SilvrShape.Full else SilvrShape.Medium,
                                            ),
                                            modifier = Modifier
                                                .padding(top = Space.x1)
                                                .defaultMinSize(minHeight = SilvrSize.TouchTarget),
                                        ) {
                                            Text("Show all RAWs", style = MaterialTheme.typography.labelLarge)
                                        }
                                    }
                                }
                            }
                            else -> LazyVerticalGrid(
                                columns = GridCells.Fixed(3),
                                contentPadding = PaddingValues(
                                    start = Space.x2,
                                    end = Space.x2,
                                    top = Space.x2,
                                    bottom = if (selecting) SilvrSize.FloatingToolbarClearance else Space.x6,
                                ),
                                horizontalArrangement = Arrangement.spacedBy(Space.x2),
                                verticalArrangement = Arrangement.spacedBy(Space.x2),
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                days.forEach { (day, items) ->
                                    item(key = "day-$day", span = { GridItemSpan(maxLineSpan) }) {
                                        val label = formatDayLabel(items.first().takenAt, now)
                                        Row(
                                            Modifier
                                                .fillMaxWidth()
                                                .animateItem()
                                                .padding(horizontal = Space.x2, vertical = Space.x1),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(Space.x2),
                                        ) {
                                            Column(
                                                Modifier
                                                    .weight(1f)
                                                    .semantics(mergeDescendants = true) { heading() },
                                            ) {
                                                Text(label, color = scheme.onSurface, style = MaterialTheme.typography.titleSmall)
                                                Text(
                                                    "${items.size} RAW${if (items.size == 1) "" else "s"} · ${formatBytes(items.sumOf { it.rawBytes })}",
                                                    color = scheme.onSurfaceVariant,
                                                    style = Silvr.tabular.small,
                                                )
                                            }
                                            if (selecting) {
                                                val ids = items.map { it.shot.id }
                                                val whole = ids.all { it in selected }
                                                TextButton(
                                                    onClick = { onToggle(ids, !whole) },
                                                    modifier = Modifier
                                                        .defaultMinSize(minHeight = SilvrSize.TouchTarget)
                                                        .semantics {
                                                            contentDescription = if (whole) "Deselect $label" else "Select all of $label"
                                                        },
                                                ) {
                                                    Text(if (whole) "None" else "All", style = MaterialTheme.typography.labelMedium)
                                                }
                                            }
                                        }
                                    }
                                    items(items, key = { it.shot.id }) { entry ->
                                        val on = entry.shot.id in selected
                                        val thumb = thumbnailFor(entry)
                                        Box(Modifier.animateItem()) {
                                            RawTile(entry, thumb, selecting, on, now) { onToggle(listOf(entry.shot.id), !on) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Floating optical-glass selection bar while purging RAWs.
            app.silvr.ui.expressive.GlassReveal(
                visible = selecting,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                    .padding(horizontal = Space.x4, vertical = Space.x3),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .adaptiveGlass(
                            cornerRadius = SilvrGlass.CornerFull,
                            tint = scheme.surfaceContainerHigh.copy(alpha = SilvrGlass.TintAlphaPhoto),
                            appearance = SilvrGlass.ToolbarAppearance,
                        ),
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Space.x4, vertical = Space.x2),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.x2),
                    ) {
                        TextButton(
                            onClick = { onToggle(shown.map { it.shot.id }, !allShown) },
                            enabled = shown.isNotEmpty(),
                            shapes = ButtonDefaults.shapes(
                                shape = SilvrShape.Full,
                                pressedShape = if (reducedMotion) SilvrShape.Full else SilvrShape.Medium,
                            ),
                            modifier = Modifier
                                .defaultMinSize(minHeight = SilvrSize.TouchTarget)
                                .semantics { contentDescription = if (allShown) "Deselect all" else "Select all shown" },
                        ) {
                            Text(if (allShown) "None" else "Select all", style = MaterialTheme.typography.labelLarge)
                        }
                        Spacer(Modifier.weight(1f))
                        SilvrDestructiveButton(
                            label = "Purge",
                            onClick = onPurgeClick,
                            enabled = chosen.isNotEmpty(),
                            contentDescription = "Purge selected RAW files",
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RawTile(
    entry: Roll.RawEntry,
    thumbnail: ImageBitmap?,
    selecting: Boolean,
    on: Boolean,
    now: Long,
    onTap: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val kind = when {
        entry.developed == null -> "Unsaved"
        entry.hdr -> "HDR"
        else -> "RAW"
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(SilvrShape.Medium)
            .background(scheme.surfaceContainer)
            .then(
                if (on) {
                    Modifier.border(SilvrSize.SelectedOutline, scheme.primary, SilvrShape.Medium)
                } else {
                    Modifier.border(Space.Hairline, scheme.outlineVariant, SilvrShape.Medium)
                },
            )
            .combinedClickable(
                role = Role.Checkbox,
                onClick = onTap,
                onLongClick = onTap,
            )
            .clearAndSetSemantics {
                selected = on
                contentDescription = "$kind from ${formatDayLabel(entry.takenAt, now)}, ${formatBytes(entry.rawBytes)}"
            },
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(3f / 4f)
                .background(scheme.surfaceContainerHigh),
        ) {
            thumbnail?.let { Image(it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
            if (selecting) {
                Box(
                    Modifier
                        .align(Alignment.TopStart)
                        .padding(Space.x2)
                        .size(SilvrSize.Badge)
                        .clip(SilvrShape.Full)
                        .background(if (on) scheme.primary else Silvr.overlay)
                        .border(
                            Space.StateStroke,
                            if (on) scheme.primary else scheme.onSurface.copy(alpha = 0.7f),
                            SilvrShape.Full,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (on) {
                        Icon(
                            painterResource(Symbol.Check.res),
                            contentDescription = null,
                            modifier = Modifier.size(SilvrSize.TileBadgeIcon),
                            tint = scheme.onPrimary,
                        )
                    }
                }
            }
        }
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.x2, vertical = Space.x1),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                kind,
                color = if (entry.developed == null) SilvrColors.live else scheme.onSurface,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
            )
            Text(
                formatBytes(entry.rawBytes),
                color = scheme.onSurfaceVariant,
                style = Silvr.tabular.small,
                maxLines = 1,
            )
        }
    }
}

private fun loadThumbnail(context: Context, entry: Roll.RawEntry): ImageBitmap? {
    entry.developed?.let { uri ->
        runCatching { context.contentResolver.loadThumbnail(uri, Size(320, 320), null).asImageBitmap() }
            .getOrNull()
            ?.let { return it }
    }
    for (file in listOf(entry.shot.viewfinder, entry.shot.cameraJpeg)) {
        decodeSmall(file, applyExif = file == entry.shot.cameraJpeg)?.let { return it }
    }
    return null
}

private fun decodeSmall(file: File, applyExif: Boolean): ImageBitmap? {
    if (file.length() == 0L) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 320) sample *= 2
    val bitmap = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
    val oriented = if (applyExif) bitmap.orientFromExif(file) else bitmap
    if (oriented !== bitmap) bitmap.recycle()
    return oriented.asImageBitmap()
}

private fun dayOf(millis: Long): String = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(millis))

private fun formatDayLabel(millis: Long, now: Long): String {
    val day = dayOf(millis)
    return when (day) {
        dayOf(now) -> "Today"
        dayOf(now - 86_400_000L) -> "Yesterday"
        else -> SimpleDateFormat(if (day.take(4) == dayOf(now).take(4)) "d MMM" else "d MMM yyyy", Locale.getDefault()).format(Date(millis))
    }
}
