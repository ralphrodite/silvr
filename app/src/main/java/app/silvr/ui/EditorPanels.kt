package app.silvr.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import app.silvr.engine.NegsCatalog
import app.silvr.film.boxSpeedOf
import app.silvr.glass.adaptiveGlass
import app.silvr.ui.expressive.ChipChoice
import app.silvr.ui.expressive.ConnectedChoice
import app.silvr.ui.expressive.SilvrSlider
import app.silvr.ui.expressive.StatusDot
import app.silvr.ui.expressive.snapToStep
import kotlin.math.roundToInt

// Layout C floating editor rising panel (docs/plan-ui-rebuild-m3-expressive.md, Phase D):
// dynamic stock-tinted tonal container rising above SilvrFloatingToolbar, with M3E tool chips,
// SilvrSlider / ConnectedChoice / ChipChoice, live FilmStrip, and Reset / Auto / tool actions.

/**
 * Floating panel rising above [SilvrFloatingToolbar] in Layout C: holds the active tab's
 * workspace ([FilmWorkspaceHeader] + [FilmStrip], or [ToolChipRow] + [ToolControlArea]) and a
 * shared footer of Reset, universal Auto, contextual tool action, and wavy render feedback.
 */
@Composable
internal fun EditorFloatingPanel(
    rendering: Boolean,
    canReset: Boolean,
    resetDescription: String,
    onReset: () -> Unit,
    universalAutoEnabled: Boolean,
    universalAutoActive: Boolean,
    universalAutoRunning: Boolean,
    onToggleUniversalAuto: () -> Unit,
    toolActionLabel: String?,
    toolActionEnabled: Boolean,
    toolActionActive: Boolean,
    toolActionWarning: Boolean,
    toolActionDescription: String?,
    onToolAction: () -> Unit,
    modifier: Modifier = Modifier,
    workspace: @Composable () -> Unit,
) {
    val reducedMotion = rememberReducedMotion()
    val sizeSpec = if (reducedMotion) snap<IntSize>() else MaterialTheme.motionScheme.fastSpatialSpec()
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Space.x4)
            .animateContentSize(animationSpec = sizeSpec)
            .adaptiveGlass(
                cornerRadius = SilvrGlass.CornerPanel,
                tint = SilvrColors.photoMatteGlass.copy(alpha = SilvrGlass.TintAlphaPanel),
                appearance = SilvrGlass.PanelAppearance,
            ),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.x4, vertical = Space.x3),
            verticalArrangement = Arrangement.spacedBy(Space.x2),
        ) {
            workspace()
            EditorUtilityRow(
                canReset = canReset,
                resetDescription = resetDescription,
                onReset = onReset,
                universalAutoEnabled = universalAutoEnabled,
                universalAutoActive = universalAutoActive,
                universalAutoRunning = universalAutoRunning,
                onToggleUniversalAuto = onToggleUniversalAuto,
                toolActionLabel = toolActionLabel,
                toolActionEnabled = toolActionEnabled,
                toolActionActive = toolActionActive,
                toolActionWarning = toolActionWarning,
                toolActionDescription = toolActionDescription,
                onToolAction = onToolAction,
                rendering = rendering,
            )
        }
    }
}

/**
 * Horizontal row of Material 3 Expressive filter chips for the active tab's tools.
 * Edited tools display a circular indicator dot; tapping the selected slider tool toggles between
 * its default and last value.
 */
@Composable
internal fun ToolChipRow(tools: List<Tool>, selected: Tool?, onPick: (Tool) -> Unit) {
    val haptics = LocalHaptics.current
    val list = rememberLazyListState()
    val at = tools.indexOfFirst { it.key == selected?.key }
    LaunchedEffect(at) { if (at >= 0) list.animateScrollToItem((at - 1).coerceAtLeast(0)) }
    val scheme = MaterialTheme.colorScheme
    LazyRow(
        Modifier
            .fillMaxWidth()
            .selectableGroup()
            .semantics { contentDescription = "Tools" },
        state = list,
        horizontalArrangement = Arrangement.spacedBy(Space.x2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(tools, key = { it.key }) { tool ->
            val isSelected = tool.key == selected?.key
            val edited = tool.isEdited()
            FilterChip(
                selected = isSelected,
                onClick = {
                    haptics?.selection()
                    onPick(tool)
                },
                label = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.x1),
                    ) {
                        Text(tool.word(), style = MaterialTheme.typography.labelLarge, maxLines = 1)
                        if (edited) StatusDot(live = false)
                    }
                },
                shape = SilvrShape.Full,
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = scheme.surfaceContainer,
                    labelColor = if (edited) scheme.onSurface else scheme.onSurfaceVariant,
                    selectedContainerColor = scheme.primaryContainer,
                    selectedLabelColor = scheme.onPrimaryContainer,
                ),
                border = FilterChipDefaults.filterChipBorder(
                    enabled = true,
                    selected = isSelected,
                    borderColor = scheme.outlineVariant,
                    selectedBorderColor = scheme.primary.copy(alpha = 0.4f),
                ),
                modifier = Modifier
                    .heightIn(min = SilvrSize.ButtonHeightSmall)
                    .semantics {
                        contentDescription = tool.label + if (edited) ", changed" else ""
                    },
            )
        }
    }
}

/** Calibrated step count and reference tick interval for an editor slider tool. */
internal fun sliderTickConfig(tool: Tool.Slide): Pair<Int, Float> {
    val span = (tool.range.endInclusive - tool.range.start).coerceAtLeast(0.001f)
    val steps = if (tool.step > 0f) ((span / tool.step).roundToInt() - 1).coerceAtLeast(0) else 0
    val tickEvery = when (tool.key) {
        "exposure" -> 1f
        "temperature" -> 2000f
        "tint" -> 0.5f
        "warmth", "magenta" -> 5f
        "preflash" -> 0.05f
        "straighten" -> 5f
        "grain" -> 0.5f
        "halation", "halo_boost" -> 1f
        else -> 0.25f
    }
    return steps to tickEvery
}

/**
 * Active tool control: label + tabular readout above [SilvrSlider] (for [Tool.Slide]) or
 * [ConnectedChoice] / [ChipChoice] (for [Tool.Choice]).
 */
@Composable
internal fun ToolControlArea(tool: Tool?) {
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val fadeSpec = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.fastEffectsSpec()
    AnimatedContent(
        targetState = tool,
        contentKey = { it?.key },
        transitionSpec = { fadeIn(fadeSpec) togetherWith fadeOut(fadeSpec) },
        label = "editorToolControl",
    ) { active ->
        Column(
            Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(Space.x1),
        ) {
            when (active) {
                is Tool.Slide -> {
                    val (steps, tickEvery) = remember(active.key, active.range, active.step) { sliderTickConfig(active) }
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            active.label,
                            color = scheme.onSurface,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                        )
                        Text(
                            active.text,
                            Modifier.semantics { contentDescription = "${active.label} ${active.text}" },
                            color = if (active.isEdited()) scheme.primary else scheme.onSurfaceVariant,
                            style = Silvr.tabular.medium,
                            maxLines = 1,
                        )
                    }
                    androidx.compose.runtime.key(active.key) {
                        SilvrSlider(
                            value = active.value,
                            onValueChange = { raw -> active.onChange(snapToStep(raw, active.step, active.range)) },
                            range = active.range,
                            description = "${active.label}, ${active.text}",
                            valueText = active.text,
                            default = active.default,
                            steps = steps,
                            onValueChangeFinished = active.onDone,
                            tickEvery = tickEvery,
                        )
                    }
                }
                is Tool.Choice -> {
                    val activeText = active.detail ?: active.options.getOrNull(active.selected).orEmpty()
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            active.label,
                            color = scheme.onSurface,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                        )
                        Text(
                            activeText,
                            color = if (active.isEdited()) scheme.primary else scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = SilvrSize.TouchTarget),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (active.options.size <= 5) {
                            ConnectedChoice(
                                options = active.options.indices.toList(),
                                selected = active.selected,
                                label = { active.options[it] },
                                onSelect = active.onPick,
                                description = active.label,
                            )
                        } else {
                            ChipChoice(
                                options = active.options.indices.toList(),
                                selected = active.selected,
                                label = { active.options[it] },
                                onSelect = active.onPick,
                                description = active.label,
                            )
                        }
                    }
                }
                null -> {
                    Spacer(Modifier.heightIn(min = SilvrSize.TouchTarget + Space.x6))
                }
            }
        }
    }
}

/**
 * Film tab header: film type [ConnectedChoice] group, active film name + tabular ISO, and
 * Paper & Keep balance filter chips.
 */
@Composable
internal fun FilmWorkspaceHeader(
    group: FilmType,
    onGroup: (FilmType) -> Unit,
    film: NegsCatalog.Profile?,
    filmId: String,
    paperName: String?,
    paperChosen: Boolean,
    onPaper: (() -> Unit)?,
    keepBalance: Boolean,
    onToggleKeep: () -> Unit,
) {
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val iso = boxSpeedOf(filmId, film?.name ?: filmId)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.x2)) {
        ConnectedChoice(
            options = FilmType.entries,
            selected = group,
            label = { it.label },
            onSelect = onGroup,
            description = "Film type",
        )
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.x2),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    film?.shortName() ?: filmId,
                    color = scheme.onSurface,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "ISO $iso",
                    color = scheme.onSurfaceVariant,
                    style = Silvr.tabular.small,
                    maxLines = 1,
                )
            }
            if (onPaper != null) {
                FilterChip(
                    selected = paperChosen,
                    onClick = {
                        haptics?.selection()
                        onPaper()
                    },
                    label = { Text("Paper", style = MaterialTheme.typography.labelMedium, maxLines = 1) },
                    shape = SilvrShape.Full,
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = scheme.surfaceContainer,
                        labelColor = scheme.onSurfaceVariant,
                        selectedContainerColor = scheme.primaryContainer,
                        selectedLabelColor = scheme.onPrimaryContainer,
                    ),
                    modifier = Modifier.semantics {
                        contentDescription = "Print paper: ${paperName ?: "auto"}. Change"
                    },
                )
            }
            FilterChip(
                selected = keepBalance,
                onClick = {
                    haptics?.selection()
                    onToggleKeep()
                },
                label = { Text("Keep", style = MaterialTheme.typography.labelMedium, maxLines = 1) },
                shape = SilvrShape.Full,
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = scheme.surfaceContainer,
                    labelColor = scheme.onSurfaceVariant,
                    selectedContainerColor = scheme.primaryContainer,
                    selectedLabelColor = scheme.onPrimaryContainer,
                ),
                modifier = Modifier.semantics {
                    contentDescription = if (keepBalance) {
                        "Keeping exposure and warmth when the film changes. Turn off"
                    } else {
                        "Exposure and warmth follow the film. Keep them"
                    }
                },
            )
        }
    }
}

/**
 * Borderless horizontal strip of live film-stock previews: rounded tiles with stock code beneath,
 * animated [primary] selection outline, and amber [StatusDot] on recommended picks.
 */
@Composable
internal fun FilmStrip(
    stocks: List<NegsCatalog.Profile>,
    current: String,
    thumbnail: (String) -> ImageBitmap?,
    generation: Int,
    onVisible: (String) -> Unit,
    onPick: (String) -> Unit,
    recommendedIds: Set<String> = emptySet(),
) {
    val haptics = LocalHaptics.current
    val reducedMotion = rememberReducedMotion()
    val scheme = MaterialTheme.colorScheme
    val colorSpec = if (reducedMotion) snap<Color>() else MaterialTheme.motionScheme.fastEffectsSpec()
    val list = rememberLazyListState(initialFirstVisibleItemIndex = stocks.indexOfFirst { it.id == current }.coerceAtLeast(0))
    LaunchedEffect(current, stocks) {
        val at = stocks.indexOfFirst { it.id == current }
        if (at >= 0) list.animateScrollToItem((at - 1).coerceAtLeast(0))
    }
    LazyRow(
        Modifier
            .fillMaxWidth()
            .selectableGroup()
            .semantics { contentDescription = "Films" },
        state = list,
        horizontalArrangement = Arrangement.spacedBy(Space.x2),
    ) {
        itemsIndexed(stocks, key = { _, it -> it.id }) { _, stock ->
            LaunchedEffect(stock.id, generation) { onVisible(stock.id) }
            val selected = stock.id == current
            val recommended = stock.id in recommendedIds
            val theme = remember(stock.id) {
                FilmPalette.forId(id = stock.id, name = stock.name, bw = stock.bw, reversal = stock.positive, cine = stock.cine)
            }
            val bg by animateColorAsState(
                targetValue = if (selected) scheme.primaryContainer else scheme.surfaceContainer,
                animationSpec = colorSpec,
                label = "filmStripBg",
            )
            val borderColor by animateColorAsState(
                targetValue = if (selected) scheme.primary else scheme.outlineVariant,
                animationSpec = colorSpec,
                label = "filmStripBorder",
            )
            Column(
                Modifier
                    .width(SilvrSize.FilmTileWidth)
                    .clip(SilvrShape.Medium)
                    .background(bg)
                    .border(
                        if (selected) SilvrSize.SelectedOutline else Space.Hairline,
                        borderColor,
                        SilvrShape.Medium,
                    )
                    .selectable(selected = selected, role = Role.RadioButton) {
                        if (!selected) {
                            haptics?.selection()
                            onPick(stock.id)
                        }
                    }
                    .clearAndSetSemantics {
                        this.selected = selected
                        contentDescription = if (recommended) "${stock.name}, recommended" else stock.name
                    }
                    .padding(Space.x1),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Space.x1),
            ) {
                Box(
                    Modifier
                        .size(SilvrSize.FilmTileImage)
                        .clip(SilvrShape.Small)
                        .background(scheme.surfaceContainerHigh),
                ) {
                    thumbnail(stock.id)?.let {
                        Image(it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    }
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = Space.x1),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Text(
                        theme.code,
                        color = if (selected) scheme.onPrimaryContainer else scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Clip,
                    )
                    if (recommended) {
                        Spacer(Modifier.width(Space.x1))
                        StatusDot(live = true)
                    }
                }
            }
        }
    }
}

/**
 * Compact utility footer inside [EditorFloatingPanel]: Reset, universal Auto toggle, optional
 * contextual action chip (Advise, Meter, Grey, Level), and a wavy rendering indicator.
 */
@Composable
private fun EditorUtilityRow(
    canReset: Boolean,
    resetDescription: String,
    onReset: () -> Unit,
    universalAutoEnabled: Boolean,
    universalAutoActive: Boolean,
    universalAutoRunning: Boolean,
    onToggleUniversalAuto: () -> Unit,
    toolActionLabel: String?,
    toolActionEnabled: Boolean,
    toolActionActive: Boolean,
    toolActionWarning: Boolean,
    toolActionDescription: String?,
    onToolAction: () -> Unit,
    rendering: Boolean,
) {
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val strokePx = with(LocalDensity.current) { SilvrSize.SelectedOutline.toPx() }
    val stroke = remember(strokePx) { Stroke(width = strokePx) }
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.x2),
    ) {
        TextButton(
            onClick = {
                haptics?.selection()
                onReset()
            },
            enabled = canReset,
            colors = ButtonDefaults.textButtonColors(
                contentColor = scheme.onSurface,
                disabledContentColor = scheme.onSurfaceVariant.copy(alpha = 0.52f),
            ),
            contentPadding = PaddingValues(horizontal = Space.x2, vertical = Space.Zero),
            modifier = Modifier
                .defaultMinSize(minHeight = SilvrSize.TouchTarget)
                .semantics { contentDescription = resetDescription },
        ) {
            Text("Reset", style = MaterialTheme.typography.labelLarge, maxLines = 1)
        }

        FilterChip(
            selected = universalAutoActive || universalAutoRunning,
            onClick = onToggleUniversalAuto,
            enabled = universalAutoEnabled,
            label = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.x1),
                ) {
                    if (universalAutoRunning) {
                        CircularWavyProgressIndicator(
                            modifier = Modifier.size(SilvrSize.SwatchLarge),
                            color = scheme.onPrimaryContainer,
                            trackColor = scheme.primaryContainer,
                            stroke = stroke,
                            trackStroke = stroke,
                        )
                    } else {
                        Icon(
                            painterResource(if (universalAutoActive) Symbol.AutoEdit.filled else Symbol.AutoEdit.res),
                            contentDescription = null,
                            modifier = Modifier.size(SilvrSize.IconSmall),
                        )
                    }
                    Text("Auto", style = MaterialTheme.typography.labelLarge, maxLines = 1)
                }
            },
            shape = SilvrShape.Full,
            colors = FilterChipDefaults.filterChipColors(
                containerColor = scheme.surfaceContainerHigh,
                labelColor = scheme.onSurface,
                selectedContainerColor = scheme.primaryContainer,
                selectedLabelColor = scheme.onPrimaryContainer,
            ),
            border = FilterChipDefaults.filterChipBorder(
                enabled = universalAutoEnabled,
                selected = universalAutoActive || universalAutoRunning,
                borderColor = scheme.outlineVariant,
                selectedBorderColor = scheme.primary.copy(alpha = 0.5f),
            ),
            modifier = Modifier.semantics {
                contentDescription = if (universalAutoActive) "Auto edit, turn off" else "Auto edit, turn on"
                stateDescription = when {
                    universalAutoRunning -> "Analyzing"
                    universalAutoActive -> "On"
                    else -> "Off"
                }
            },
        )

        if (toolActionLabel != null) {
            FilterChip(
                selected = toolActionActive,
                onClick = onToolAction,
                enabled = toolActionEnabled,
                label = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.x1),
                    ) {
                        if (toolActionWarning) StatusDot(live = true)
                        Text(toolActionLabel, style = MaterialTheme.typography.labelLarge, maxLines = 1)
                    }
                },
                shape = SilvrShape.Full,
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = scheme.surfaceContainerHigh,
                    labelColor = scheme.onSurface,
                    selectedContainerColor = if (toolActionWarning) SilvrColors.liveContainer else scheme.primaryContainer,
                    selectedLabelColor = if (toolActionWarning) SilvrColors.onLiveContainer else scheme.onPrimaryContainer,
                ),
                border = FilterChipDefaults.filterChipBorder(
                    enabled = toolActionEnabled,
                    selected = toolActionActive,
                    borderColor = scheme.outlineVariant,
                    selectedBorderColor = if (toolActionWarning) SilvrColors.live else scheme.primary.copy(alpha = 0.5f),
                ),
                modifier = Modifier.then(
                    if (toolActionDescription != null) {
                        Modifier.semantics { contentDescription = toolActionDescription }
                    } else {
                        Modifier
                    },
                ),
            )
        }

        Spacer(Modifier.weight(1f))

        if (rendering) {
            CircularWavyProgressIndicator(
                modifier = Modifier
                    .size(SilvrSize.IconSmall)
                    .semantics { contentDescription = "Rendering preview" },
                color = scheme.primary,
                trackColor = scheme.surfaceContainerHighest,
                stroke = stroke,
                trackStroke = stroke,
            )
        }
    }
}
