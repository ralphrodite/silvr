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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
 * (replaces opaque `ModalBottomSheet` over the live viewfinder). Supports tap-outside scrim dismiss,
 * system back, swipe-down drag on the header, and optional built-in Compose M3 [PrimaryTabRow] tabs.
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
                        .background(Color.White.copy(alpha = SilvrGlass.DragHandleAlpha))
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
                    divider = { HorizontalDivider(color = Color.White.copy(alpha = SilvrGlass.HairlineAlpha)) },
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

/** Built-in Compose Material 3 [SingleChoiceSegmentedButtonRow] styled cleanly for glass surfaces. */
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
    val activeBg = if (dimmedSelected) {
        SilvrColors.liveContainer.copy(alpha = SilvrGlass.TintAlphaPanel)
    } else {
        Color.White.copy(alpha = SilvrGlass.TintAlphaGlassActive)
    }
    val activeFg = if (dimmedSelected) SilvrColors.onLiveContainer else SilvrColors.onPhotoMatte
    val activeBorder = if (dimmedSelected) {
        SilvrColors.onLiveContainer.copy(alpha = SilvrGlass.ActiveRimAlpha)
    } else {
        Color.White.copy(alpha = SilvrGlass.ActiveRimAlpha)
    }
    val hairline = Color.White.copy(alpha = SilvrGlass.HairlineAlpha)
    val showCheck = options.size <= 4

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
                    inactiveContainerColor = Color.White.copy(alpha = SilvrGlass.TintAlphaGlassChip),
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
    val hairline = Color.White.copy(alpha = SilvrGlass.HairlineAlpha)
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
                    containerColor = Color.White.copy(alpha = SilvrGlass.TintAlphaGlassChip),
                    labelColor = SilvrColors.onPhotoMatte,
                    selectedContainerColor = Color.White.copy(alpha = SilvrGlass.TintAlphaGlassActive),
                    selectedLabelColor = SilvrColors.onPhotoMatte,
                    selectedLeadingIconColor = SilvrColors.onPhotoMatte,
                ),
                border = FilterChipDefaults.filterChipBorder(
                    enabled = true,
                    selected = on,
                    borderColor = hairline,
                    selectedBorderColor = Color.White.copy(alpha = SilvrGlass.ActiveRimAlpha),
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

/** Built-in Compose Material 3 [Slider] for EV over translucent MaterialGlass controls. */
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

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.x1)) {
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
                    color = if (shifted) SilvrColors.live else SilvrColors.onPhotoMatte,
                )
                TextButton(
                    onClick = {
                        haptics?.tick()
                        onReset()
                    },
                    enabled = shifted,
                ) {
                    Text(
                        text = "Reset",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (shifted) SilvrColors.onPhotoMatte else SilvrColors.onPhotoMatteVariant.copy(alpha = 0.55f),
                    )
                }
            }
        }
        key(min, max, stepCount) {
            val sliderState = rememberSliderState(
                value = ev.coerceIn(min, max),
                steps = stepCount,
                trackRange = min..max,
            )
            val clampedEv = ev.coerceIn(min, max)
            LaunchedEffect(clampedEv) {
                if (abs(sliderState.value - clampedEv) > 1e-3f) {
                    sliderState.value = clampedEv
                }
            }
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
                colors = SliderDefaults.colors(
                    thumbColor = SilvrColors.onPhotoMatte,
                    activeTrackColor = scheme.primary,
                    inactiveTrackColor = Color.White.copy(alpha = SilvrGlass.HairlineAlpha),
                    activeTickColor = Color.White.copy(alpha = 0.55f),
                    inactiveTickColor = Color.White.copy(alpha = 0.30f),
                ),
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
                    color = if (noteIsLive) SilvrColors.onLiveContainer else SilvrColors.onPhotoMatteVariant,
                )
            }
        }
        content()
    }
}

// ---- Settings SG1: GlassScope cards + built-in Compose M3 ListItem & DropdownMenu ------------------

/** Floating liquid-glass header bar for Settings, refracting scrolling cards as they pass beneath. */
@Composable
fun GlassSettingsTopBar(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = Space.x4, vertical = Space.x3),
        horizontalArrangement = Arrangement.spacedBy(Space.x3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GlassTopIconButton(
            symbol = Symbol.ArrowBack,
            description = "Back",
            onClick = onBack,
            neutralMatte = true,
        )
        Box(
            modifier = Modifier
                .height(SilvrSize.GlassHeaderHeight)
                .adaptiveGlass(
                    cornerRadius = SilvrGlass.CornerFull,
                    tint = SilvrColors.photoMatteGlass.copy(alpha = SilvrGlass.TintAlphaCrystalSheet),
                    appearance = SilvrGlass.StillAppearance,
                )
                .padding(horizontal = Space.x4),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = SilvrColors.onPhotoMatte,
                modifier = Modifier.semantics { heading() },
            )
        }
    }
}

/** Refractive liquid-glass section container for Settings, grouping M3 [ListItem] rows. */
@Composable
fun GlassSettingsSection(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Space.x2),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = scheme.primary,
            modifier = Modifier
                .padding(horizontal = Space.x2)
                .semantics { heading() },
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .adaptiveGlass(
                    corners = GlassCorners(SilvrGlass.CornerCardLarge),
                    tint = SilvrColors.photoMatteGlass.copy(alpha = SilvrGlass.TintAlphaGlassCard),
                    appearance = SilvrGlass.SettingsCardAppearance,
                ),
            content = content,
        )
    }
}

/** Subtle glass hairline divider between M3 [ListItem] rows inside a [GlassSettingsSection]. */
@Composable
fun GlassListDivider() {
    HorizontalDivider(
        color = Color.White.copy(alpha = SilvrGlass.HairlineAlpha),
        modifier = Modifier.padding(horizontal = Space.x4),
    )
}

/**
 * Single-line Compose Material 3 [ListItem] inside a glass card with a trailing glass pill that
 * opens a built-in M3 [DropdownMenu] picker.
 */
@Composable
fun <T> GlassPickerListItem(
    title: String,
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    description: String? = null,
    optionNote: ((T) -> String?)? = null,
    leading: Symbol? = null,
) {
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    var expanded by remember { mutableStateOf(false) }

    Box(modifier = modifier.fillMaxWidth()) {
        ListItem(
            modifier = Modifier.clickable(onClickLabel = "Choose $title") {
                haptics?.tick()
                expanded = true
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
                Box {
                    Surface(
                        shape = SilvrShape.Full,
                        color = Color.White.copy(alpha = SilvrGlass.TintAlphaGlassPill),
                        border = BorderStroke(Space.StateStroke, Color.White.copy(alpha = SilvrGlass.HairlineAlpha)),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = Space.x3, vertical = Space.x1),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Space.x1),
                        ) {
                            Text(
                                text = label(selected),
                                style = MaterialTheme.typography.labelLarge,
                                color = SilvrColors.onPhotoMatte,
                                maxLines = 1,
                            )
                            Text(
                                text = "▾",
                                style = MaterialTheme.typography.labelSmall,
                                color = SilvrColors.onPhotoMatteVariant,
                            )
                        }
                    }

                    DropdownMenu(
                        expanded = expanded,
                        onDismissRequest = { expanded = false },
                        shape = SilvrShape.LargeIncreased,
                        containerColor = scheme.surfaceContainerHigh,
                        border = BorderStroke(Space.Hairline, Color.White.copy(alpha = SilvrGlass.SpecularRimAlpha)),
                        modifier = Modifier.widthIn(min = SilvrSize.GlassDropdownMinWidth),
                    ) {
                        options.forEach { option ->
                            val isSelected = option == selected
                            val note = optionNote?.invoke(option)
                            DropdownMenuItem(
                                text = {
                                    Column(verticalArrangement = Arrangement.spacedBy(Space.x1)) {
                                        Text(
                                            text = label(option),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = if (isSelected) scheme.primary else scheme.onSurface,
                                        )
                                        if (note != null) {
                                            Text(
                                                text = note,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = scheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                },
                                trailingIcon = if (isSelected) {
                                    {
                                        Icon(
                                            painterResource(Symbol.Check.res),
                                            contentDescription = null,
                                            tint = scheme.primary,
                                            modifier = Modifier.size(SilvrSize.IconSmall),
                                        )
                                    }
                                } else null,
                                onClick = {
                                    expanded = false
                                    if (!isSelected) {
                                        haptics?.selection()
                                        onSelect(option)
                                    }
                                },
                            )
                        }
                    }
                }
            },
        ) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
        }
    }
}

/** Compose Material 3 [ListItem] with a built-in M3 [Switch] inside a glass card; whole row toggles. */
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
                        uncheckedTrackColor = Color.White.copy(alpha = SilvrGlass.TintAlphaGlassChip),
                        uncheckedBorderColor = Color.White.copy(alpha = SilvrGlass.HairlineAlpha),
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
            color = Color.White.copy(alpha = SilvrGlass.TintAlphaGlassChip),
            border = BorderStroke(Space.StateStroke, Color.White.copy(alpha = SilvrGlass.HairlineAlpha)),
        ) {
            rowContent(Modifier)
        }
    } else {
        rowContent(modifier)
    }
}

/** Compose Material 3 [ListItem] for navigation, info, or action rows inside a glass card. */
@Composable
fun GlassActionListItem(
    title: String,
    modifier: Modifier = Modifier,
    description: String? = null,
    value: String? = null,
    valueColor: Color = MaterialTheme.colorScheme.primary,
    leading: Symbol? = null,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val haptics = LocalHaptics.current
    ListItem(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) {
                    Modifier.clickable {
                        haptics?.tick()
                        onClick()
                    }
                } else {
                    Modifier
                },
            ),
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
        trailingContent = when {
            trailing != null -> trailing
            value != null -> {
                {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.x1),
                    ) {
                        Text(value, style = MaterialTheme.typography.labelLarge, color = valueColor, maxLines = 1)
                        if (onClick != null) {
                            Icon(
                                painterResource(Symbol.ChevronForward.res),
                                contentDescription = null,
                                tint = SilvrColors.onPhotoMatteVariant,
                                modifier = Modifier.size(SilvrSize.IconCheckSmall),
                            )
                        }
                    }
                }
            }
            else -> null
        },
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
    }
}
