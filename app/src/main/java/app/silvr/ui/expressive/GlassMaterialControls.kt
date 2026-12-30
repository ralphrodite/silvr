package app.silvr.ui.expressive

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.snap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import app.silvr.glass.GlassCorners
import app.silvr.glass.adaptiveGlass
import app.silvr.ui.LocalHaptics
import app.silvr.ui.Silvr
import app.silvr.ui.SilvrColors
import app.silvr.ui.SilvrGlass
import app.silvr.ui.SilvrShape
import app.silvr.ui.SilvrSize
import app.silvr.ui.Space
import app.silvr.ui.Symbol
import app.silvr.ui.rememberReducedMotion
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Floating refractive MaterialGlass sheet rendered directly inside an active [app.silvr.glass.GlassScope]
 * over the live viewfinder. Supports tap-outside scrim dismiss, system back, swipe-down drag on
 * the header, and built-in Compose M3 [PrimaryTabRow] tabs.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlassFloatingSheet(
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    note: String? = null,
    tabs: List<String> = emptyList(),
    selectedTab: Int = 0,
    onSelectTab: (Int) -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val scope = rememberCoroutineScope()
    val dragOffsetY = remember { Animatable(0f) }
    val dismissThresholdPx = with(LocalDensity.current) { SilvrSize.GlassBottomClearance.toPx() }
    val settleSpec = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.fastSpatialSpec()

    BackHandler(onBack = onDismiss)

    Box(modifier = modifier.fillMaxSize()) {
        // Gentle tap-to-dismiss scrim keeping the live viewfinder visible above the floating glass sheet.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(SilvrColors.photoMatte.copy(alpha = SilvrGlass.SheetScrimAlpha))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClickLabel = "Close $title",
                    onClick = onDismiss,
                ),
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = Space.x3, vertical = Space.x3)
                .offset { IntOffset(0, dragOffsetY.value.roundToInt().coerceAtLeast(0)) }
                .adaptiveGlass(
                    corners = GlassCorners(SilvrGlass.CornerPanel),
                    tint = SilvrColors.photoMatteGlass.copy(alpha = SilvrGlass.TintAlphaCrystalSheet),
                    appearance = SilvrGlass.SheetAppearance,
                )
                // Absorb clicks inside the glass sheet so taps between controls never dismiss it.
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
                .padding(top = Space.x2, bottom = Space.x4),
            verticalArrangement = Arrangement.spacedBy(Space.x3),
        ) {
            // Draggable header: swipe down to dismiss cleanly.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .pointerInput(dismissThresholdPx) {
                        detectVerticalDragGestures(
                            onVerticalDrag = { _, dragAmount ->
                                scope.launch {
                                    dragOffsetY.snapTo((dragOffsetY.value + dragAmount).coerceAtLeast(0f))
                                }
                            },
                            onDragEnd = {
                                scope.launch {
                                    if (dragOffsetY.value >= dismissThresholdPx) {
                                        onDismiss()
                                    } else {
                                        dragOffsetY.animateTo(0f, settleSpec)
                                    }
                                }
                            },
                            onDragCancel = {
                                scope.launch { dragOffsetY.animateTo(0f, settleSpec) }
                            },
                        )
                    },
                verticalArrangement = Arrangement.spacedBy(Space.x2),
            ) {
                Box(
                    Modifier
                        .width(SilvrSize.DragHandleWidth)
                        .height(SilvrSize.DragHandleHeight)
                        .clip(SilvrShape.Full)
                        .background(SilvrColors.onPhotoMatte.copy(alpha = SilvrGlass.DragHandleAlpha))
                        .align(Alignment.CenterHorizontally),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Space.x4),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        color = SilvrColors.onPhotoMatte,
                        modifier = Modifier.semantics { heading() },
                    )
                    if (note != null) {
                        Text(
                            text = note,
                            style = Silvr.tabular.note,
                            color = SilvrColors.onPhotoMatteVariant,
                        )
                    }
                }
            }

            if (tabs.isNotEmpty()) {
                val safeIndex = selectedTab.coerceIn(0, tabs.lastIndex)
                PrimaryTabRow(
                    selectedTabIndex = safeIndex,
                    containerColor = Color.Transparent,
                    contentColor = SilvrColors.onPhotoMatte,
                    divider = { HorizontalDivider(color = SilvrColors.onPhotoMatte.copy(alpha = SilvrGlass.HairlineAlpha)) },
                    indicator = {
                        TabRowDefaults.PrimaryIndicator(
                            modifier = Modifier.tabIndicatorOffset(safeIndex, matchContentSize = true),
                            color = scheme.primary,
                        )
                    },
                ) {
                    tabs.forEachIndexed { index, label ->
                        val active = index == safeIndex
                        Tab(
                            selected = active,
                            onClick = {
                                if (!active) {
                                    haptics?.selection()
                                    onSelectTab(index)
                                }
                            },
                            text = {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (active) SilvrColors.onPhotoMatte else SilvrColors.onPhotoMatteVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                        )
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Space.x4),
                verticalArrangement = Arrangement.spacedBy(Space.x4),
                content = content,
            )
        }
    }
}

/** Built-in Compose Material 3 [SingleChoiceSegmentedButtonRow] harmonized for glass camera controls. */
@Composable
fun <T> GlassM3SegmentedChoice(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    description: String,
    modifier: Modifier = Modifier,
    enabled: (T) -> Boolean = { true },
    optionDescription: ((T) -> String)? = null,
    dimmedSelected: Boolean = false,
) {
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val activeBg = if (dimmedSelected) SilvrColors.liveContainer else scheme.primaryContainer
    val activeFg = if (dimmedSelected) SilvrColors.onLiveContainer else scheme.onPrimaryContainer
    val activeBorder = if (dimmedSelected) {
        SilvrColors.live.copy(alpha = SilvrGlass.ActiveRimAlpha)
    } else {
        scheme.primary.copy(alpha = SilvrGlass.ActiveRimAlpha)
    }
    val hairline = SilvrColors.onPhotoMatte.copy(alpha = SilvrGlass.HairlineAlpha)
    val showCheck = options.size <= 3
    val itemPadding = if (options.size >= 4) {
        PaddingValues(horizontal = Space.x2, vertical = Space.Zero)
    } else {
        SegmentedButtonDefaults.ContentPadding
    }

    SingleChoiceSegmentedButtonRow(
        modifier = modifier
            .fillMaxWidth()
            .selectableGroup()
            .semantics { contentDescription = description },
    ) {
        options.forEachIndexed { index, option ->
            val on = option == selected
            val itemEnabled = enabled(option)
            SegmentedButton(
                selected = on,
                onClick = {
                    if (!on && itemEnabled) {
                        haptics?.selection()
                        onSelect(option)
                    }
                },
                enabled = itemEnabled,
                shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                contentPadding = itemPadding,
                icon = {
                    if (on && showCheck) {
                        Icon(
                            painterResource(Symbol.Check.res),
                            contentDescription = null,
                            modifier = Modifier.size(SilvrSize.IconCheckSmall),
                        )
                    }
                },
                colors = SegmentedButtonDefaults.colors(
                    activeContainerColor = activeBg,
                    activeContentColor = activeFg,
                    activeBorderColor = activeBorder,
                    inactiveContainerColor = SilvrColors.onPhotoMatte.copy(alpha = SilvrGlass.TintAlphaGlassChip),
                    inactiveContentColor = SilvrColors.onPhotoMatteVariant,
                    inactiveBorderColor = hairline,
                    disabledInactiveContainerColor = Color.Transparent,
                    disabledInactiveContentColor = SilvrColors.onPhotoMatteVariant.copy(alpha = 0.40f),
                    disabledInactiveBorderColor = hairline.copy(alpha = 0.6f),
                ),
                modifier = Modifier.semantics {
                    role = Role.RadioButton
                    optionDescription?.let { contentDescription = it(option) }
                    if (on && dimmedSelected) stateDescription = "Selected, not running"
                },
            ) {
                Text(
                    text = label(option),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Built-in Compose Material 3 [FilterChip] horizontal row styled as sleek pill glass chips. */
@Composable
fun <T> GlassM3ChipChoice(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    description: String,
    modifier: Modifier = Modifier,
    optionDescription: ((T) -> String)? = null,
) {
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val hairline = SilvrColors.onPhotoMatte.copy(alpha = SilvrGlass.HairlineAlpha)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .selectableGroup()
            .semantics { contentDescription = description },
        horizontalArrangement = Arrangement.spacedBy(Space.x2),
    ) {
        options.forEach { option ->
            val on = option == selected
            FilterChip(
                selected = on,
                onClick = {
                    if (!on) {
                        haptics?.selection()
                        onSelect(option)
                    }
                },
                shape = SilvrShape.Full,
                label = {
                    Text(
                        text = label(option),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                    )
                },
                leadingIcon = if (on) {
                    {
                        Icon(
                            painterResource(Symbol.Check.res),
                            contentDescription = null,
                            modifier = Modifier.size(SilvrSize.IconCheckSmall),
                        )
                    }
                } else null,
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = SilvrColors.onPhotoMatte.copy(alpha = SilvrGlass.TintAlphaGlassChip),
                    labelColor = SilvrColors.onPhotoMatte,
                    selectedContainerColor = scheme.primaryContainer,
                    selectedLabelColor = scheme.onPrimaryContainer,
                    selectedLeadingIconColor = scheme.onPrimaryContainer,
                ),
                border = FilterChipDefaults.filterChipBorder(
                    enabled = true,
                    selected = on,
                    borderColor = hairline,
                    selectedBorderColor = scheme.primary.copy(alpha = SilvrGlass.ActiveRimAlpha),
                    borderWidth = Space.StateStroke,
                ),
                modifier = Modifier.semantics {
                    role = Role.RadioButton
                    optionDescription?.let { contentDescription = it(option) }
                },
            )
        }
    }
}

/**
 * Built-in Compose Material 3 centred [Slider] for EV over translucent MaterialGlass controls:
 * anchors at `0.0 EV` with zero misleading active fill at default, draws whole-stop ticks only,
 * and ticks haptically across each camera step and the zero detent.
 */
@Composable
fun GlassM3ExposureControl(
    ev: Float,
    min: Float,
    max: Float,
    step: Float,
    onEv: (Float) -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val range = min..max
    val centred = min < 0f && 0f < max
    val shifted = abs(ev) > 0.05f
    var lastHapticStep by remember(min, step) {
        mutableFloatStateOf(if (step > 0f) (ev / step).roundToInt().toFloat() else ev)
    }
    val stepCount = if (step > 0f) (((max - min) / step).roundToInt() - 1).coerceIn(0, 24) else 0
    val evText = when {
        abs(ev) < 0.05f -> "0.0 EV"
        ev > 0f -> "+%.1f EV".format(ev)
        else -> "−%.1f EV".format(abs(ev))
    }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.Zero)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Exposure", style = MaterialTheme.typography.labelLarge, color = SilvrColors.onPhotoMatte)
            Row(
                horizontalArrangement = Arrangement.spacedBy(Space.x2),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = evText,
                    style = Silvr.tabular.note,
                    color = if (shifted) SilvrColors.live else SilvrColors.onPhotoMatteVariant,
                )
                TextButton(
                    onClick = {
                        haptics?.tick()
                        onReset()
                    },
                    enabled = shifted,
                    contentPadding = PaddingValues(horizontal = Space.x2),
                    modifier = Modifier.defaultMinSize(minHeight = SilvrSize.TouchTarget),
                ) {
                    Text(
                        text = "Reset",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (shifted) scheme.primary else SilvrColors.onPhotoMatteVariant.copy(alpha = 0.40f),
                    )
                }
            }
        }
        key(min, max, stepCount) {
            val sliderState = rememberSliderState(
                value = ev.coerceIn(min, max),
                steps = stepCount,
                trackRange = range,
            )
            val clampedEv = ev.coerceIn(min, max)
            LaunchedEffect(clampedEv) {
                if (abs(sliderState.value - clampedEv) > 1e-3f) {
                    sliderState.value = clampedEv
                }
            }
            val colors = SliderDefaults.colors(
                thumbColor = scheme.primary,
                activeTrackColor = scheme.primary,
                inactiveTrackColor = SilvrColors.onPhotoMatte.copy(alpha = SilvrGlass.HairlineAlpha),
                activeTickColor = scheme.onPrimary,
                inactiveTickColor = SilvrColors.onPhotoMatteVariant.copy(alpha = 0.45f),
            )
            Slider(
                state = sliderState,
                onValueChange = { raw ->
                    val snapped = if (step > 0f) {
                        ((raw / step).roundToInt() * step).coerceIn(min, max)
                    } else {
                        raw.coerceIn(min, max)
                    }
                    sliderState.value = snapped
                    val notch = if (step > 0f) (snapped / step).roundToInt().toFloat() else snapped
                    if (notch != lastHapticStep) {
                        lastHapticStep = notch
                        haptics?.tick()
                    }
                    onEv(snapped)
                },
                colors = colors,
                track = { state ->
                    val drawTick: DrawScope.(Offset, Color) -> Unit = { offset, color ->
                        if (size.width > 0f && showsTick(offset.x / size.width, range, stepCount, tickEvery = 1f)) {
                            drawCircle(color = color, center = offset, radius = SliderDefaults.TickSize.toPx() / 2f)
                        }
                    }
                    if (centred) {
                        SliderDefaults.CenteredTrack(sliderState = state, colors = colors, enabled = true, drawTick = drawTick)
                    } else {
                        SliderDefaults.Track(sliderState = state, colors = colors, enabled = true, drawTick = drawTick)
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = "Exposure compensation, $evText" },
            )
        }
    }
}

/** Labeled section row inside a [GlassFloatingSheet]. */
@Composable
fun GlassControlSection(
    title: String,
    modifier: Modifier = Modifier,
    note: String? = null,
    noteIsLive: Boolean = false,
    content: @Composable () -> Unit,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.x2)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, style = MaterialTheme.typography.labelLarge, color = SilvrColors.onPhotoMatte)
            if (note != null) {
                Text(
                    text = note,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (noteIsLive) SilvrColors.live else SilvrColors.onPhotoMatteVariant,
                )
            }
        }
        content()
    }
}

/** Compose Material 3 [ListItem] with a built-in M3 [Switch] inside a [GlassFloatingSheet]; whole row toggles. */
@Composable
fun GlassSwitchListItem(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    description: String? = null,
    leading: Symbol? = null,
    framed: Boolean = false,
) {
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val rowContent: @Composable (Modifier) -> Unit = { rowMod ->
        ListItem(
            modifier = rowMod
                .fillMaxWidth()
                .clickable(role = Role.Switch) {
                    haptics?.selection()
                    onCheckedChange(!checked)
                },
            colors = ListItemDefaults.colors(
                containerColor = Color.Transparent,
                headlineColor = SilvrColors.onPhotoMatte,
                supportingColor = SilvrColors.onPhotoMatteVariant,
                leadingIconColor = SilvrColors.onPhotoMatteVariant,
            ),
            leadingContent = leading?.let {
                {
                    Icon(
                        painterResource(it.res),
                        contentDescription = null,
                        modifier = Modifier.size(SilvrSize.IconSmall),
                    )
                }
            },
            supportingContent = description?.let {
                { Text(it, style = MaterialTheme.typography.bodySmall) }
            },
            trailingContent = {
                Switch(
                    checked = checked,
                    onCheckedChange = { next ->
                        haptics?.selection()
                        onCheckedChange(next)
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = scheme.onPrimary,
                        checkedTrackColor = scheme.primary,
                        uncheckedThumbColor = SilvrColors.onPhotoMatteVariant,
                        uncheckedTrackColor = SilvrColors.onPhotoMatte.copy(alpha = SilvrGlass.TintAlphaGlassChip),
                        uncheckedBorderColor = SilvrColors.onPhotoMatte.copy(alpha = SilvrGlass.HairlineAlpha),
                    ),
                )
            },
        ) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
        }
    }
    if (framed) {
        Surface(
            modifier = modifier.fillMaxWidth(),
            shape = SilvrShape.Large,
            color = SilvrColors.onPhotoMatte.copy(alpha = SilvrGlass.TintAlphaGlassChip),
            border = BorderStroke(Space.StateStroke, SilvrColors.onPhotoMatte.copy(alpha = SilvrGlass.HairlineAlpha)),
        ) {
            rowContent(Modifier)
        }
    } else {
        rowContent(modifier)
    }
}
