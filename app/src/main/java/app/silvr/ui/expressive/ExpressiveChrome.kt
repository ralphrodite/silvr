package app.silvr.ui.expressive

import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import app.silvr.glass.GlassButtonSize
import app.silvr.glass.GlassIconButton
import app.silvr.glass.GlassIconButtonWidth
import app.silvr.glass.glassShrink
import app.silvr.ui.LocalHaptics
import app.silvr.ui.Silvr
import app.silvr.ui.SilvrColors
import app.silvr.ui.SilvrGlass
import app.silvr.ui.SilvrShape
import app.silvr.ui.SilvrSize
import app.silvr.ui.Space
import app.silvr.ui.Symbol
import app.silvr.ui.rememberReducedMotion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

// ---- Sheets and dialogs ---------------------------------------------------------------------------

/**
 * Silvr's bottom sheet: a Material 3 modal sheet, fully expanded, 28 dp top corners with a subtle
 * dark-room specular top hairline rim on `surfaceContainerLow`, a title row with optional [note]
 * and [headerAction]. Set [dismissEnabled] to false while an export or destructive operation runs.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SilvrSheet(
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    note: String? = null,
    dismissEnabled: Boolean = true,
    headerAction: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val canDismiss = rememberUpdatedState(dismissEnabled)
    val confirmValueChange = remember(canDismiss) {
        { value: SheetValue -> canDismiss.value || value != SheetValue.Hidden }
    }
    val enabledValues = remember { setOf(SheetValue.Hidden, SheetValue.Expanded) }
    val state = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        confirmValueChange = confirmValueChange,
        enabledValues = enabledValues,
    )
    val scheme = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = { if (dismissEnabled) onDismiss() },
        modifier = modifier,
        sheetState = state,
        shape = SilvrShape.SheetTop,
        containerColor = scheme.surfaceContainerLow,
        contentColor = scheme.onSurface,
        scrimColor = SilvrColors.scrim,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = dismissEnabled),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.x4)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(Space.x4),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier
                        .weight(1f)
                        .semantics { heading() },
                )
                if (note != null) {
                    Text(note, style = Silvr.tabular.note, color = scheme.onSurfaceVariant)
                }
                headerAction?.invoke()
            }
            content()
        }
    }
}

/**
 * Floating optical-glass icon button for Viewer, Roll Grid, Editor, and Film Picker top bars:
 * 40 dp liquid glass inside a 48 dp accessible touch target. Set [neutralMatte] over photographs
 * to keep glass strictly achromatic (`#181818`).
 */
@Composable
fun GlassTopIconButton(
    symbol: Symbol,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    neutralMatte: Boolean = false,
    wide: Boolean = false,
) {
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    GlassIconButton(
        onClick = {
            haptics?.tick()
            onClick()
        },
        modifier = modifier.semantics { contentDescription = description },
        enabled = enabled,
        size = GlassButtonSize.Small,
        width = if (wide) GlassIconButtonWidth.Wide else GlassIconButtonWidth.Default,
        containerColor = if (neutralMatte) SilvrColors.photoMatteGlass else scheme.surfaceContainerHigh,
        contentColor = if (neutralMatte) SilvrColors.onPhotoMatte else scheme.onSurface,
        tintAlpha = SilvrGlass.TintAlphaPhoto,
        appearance = SilvrGlass.StillAppearance,
        minTouchTarget = SilvrSize.TouchTarget,
    ) {
        Icon(painterResource(symbol.res), contentDescription = null, modifier = Modifier.size(SilvrSize.IconSmall))
    }
}

/**
 * Overlay-safe show/hide transition for elements inside a [app.silvr.glass.GlassScope]: drives
 * [app.silvr.glass.glassShrink] so the refracted glass surface and its content shrink and fade
 * together cleanly, removing the child from composition once hidden (`progress <= 0.005f`).
 */
@Composable
fun GlassReveal(
    visible: Boolean,
    modifier: Modifier = Modifier,
    aboutEachCenter: Boolean = true,
    content: @Composable () -> Unit,
) {
    val reducedMotion = rememberReducedMotion()
    // Expressive spatial spring for enter, critically damped effects spring for exit so hiding
    // runs strictly monotonically 1f -> 0f without undershooting and remounting content().
    val spec = when {
        reducedMotion -> snap<Float>()
        visible -> MaterialTheme.motionScheme.fastSpatialSpec()
        else -> MaterialTheme.motionScheme.fastEffectsSpec()
    }
    val rawProgress by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = spec,
        label = "glassReveal",
    )
    val progress = rawProgress.coerceIn(0f, 1f)
    if (visible || progress > 0.005f) {
        Box(
            modifier = modifier.glassShrink(aboutEachCenter = aboutEachCenter) { progress },
            contentAlignment = Alignment.Center,
        ) {
            content()
        }
    }
}

/**
 * Silvr's dialog: Material 3 alert dialog, dismissive action on
 * the left. [destructive] writes the confirm action in the error colour (Delete, Purge). Use
 * [onDismissAction] when tapping the dismiss button differs from backing out (e.g. Discard).
 */
@Composable
fun SilvrDialog(
    title: String,
    message: String,
    onDismiss: () -> Unit,
    confirmLabel: String,
    onConfirm: () -> Unit,
    modifier: Modifier = Modifier,
    dismissLabel: String = "Cancel",
    onDismissAction: () -> Unit = onDismiss,
    destructive: Boolean = false,
) {
    val haptics = LocalHaptics.current
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = {
                haptics?.click()
                onConfirm()
            }) {
                Text(
                    confirmLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (destructive) SilvrColors.error else MaterialTheme.colorScheme.primary,
                )
            }
        },
        modifier = modifier,
        dismissButton = {
            TextButton(onClick = onDismissAction) {
                Text(dismissLabel, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
            }
        },
        title = { Text(title, style = MaterialTheme.typography.headlineSmall) },
        text = { Text(message, style = MaterialTheme.typography.bodyMedium) },
        shape = SilvrShape.ExtraLarge,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

// ---- Segmented lists ------------------------------------------------------------------------------

/** The corner shape of row [index] of [count] in a segmented list group. */
internal fun listRowShape(index: Int, count: Int): Shape = when {
    count <= 1 -> SilvrShape.ListOnly
    index == 0 -> SilvrShape.ListFirst
    index == count - 1 -> SilvrShape.ListLast
    else -> SilvrShape.ListMiddle
}

/** A section header in the film tint (Settings, sheets). */
@Composable
fun SectionHeader(text: String, modifier: Modifier = Modifier, first: Boolean = false) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier
            .padding(start = Space.x1, top = if (first) Space.x2 else Space.x5, bottom = Space.x2)
            .semantics { heading() },
    )
}

/**
 * An M3 Expressive segmented list group: [count] rows 2 dp apart, the
 * group's outer corners rounded. [row] draws row `index` and is handed its corner shape.
 */
@Composable
fun ListGroup(
    count: Int,
    modifier: Modifier = Modifier,
    title: String? = null,
    first: Boolean = false,
    row: @Composable (index: Int, shape: Shape) -> Unit,
) {
    Column(modifier.fillMaxWidth()) {
        if (title != null) SectionHeader(title, first = first)
        Column(verticalArrangement = Arrangement.spacedBy(SilvrSize.ListGap)) {
            for (index in 0 until count) row(index, listRowShape(index, count))
        }
    }
}

/** A list row: optional leading symbol or [leadingContent], title, description, trailing value or [trailing] slot. */
@Composable
fun ListRow(
    title: String,
    shape: Shape,
    modifier: Modifier = Modifier,
    description: String? = null,
    value: String? = null,
    valueColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    leading: Symbol? = null,
    leadingContent: (@Composable () -> Unit)? = null,
    showChevron: Boolean = false,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = SilvrSize.ListRowMin)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier),
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Row(
            Modifier.padding(horizontal = Space.x4, vertical = Space.x3),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.x4),
        ) {
            if (leadingContent != null) {
                leadingContent()
            } else if (leading != null) {
                Icon(
                    painterResource(leading.res),
                    contentDescription = null,
                    tint = onSurfaceVariant,
                    modifier = Modifier.size(SilvrSize.Icon),
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.x1)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                if (description != null) {
                    Text(description, style = MaterialTheme.typography.bodySmall, color = onSurfaceVariant)
                }
            }
            if (value != null || (showChevron && onClick != null && trailing == null)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.x1),
                ) {
                    if (value != null) {
                        Text(
                            value,
                            style = if (showChevron) MaterialTheme.typography.labelLarge else MaterialTheme.typography.bodyMedium,
                            color = valueColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (showChevron && onClick != null && trailing == null) {
                        Icon(
                            painterResource(Symbol.ChevronForward.res),
                            contentDescription = null,
                            tint = onSurfaceVariant,
                            modifier = Modifier.size(SilvrSize.IconCheckSmall),
                        )
                    }
                }
            }
            trailing?.invoke()
        }
    }
}

/**
 * Segmented list-group picker row: shows [title], optional [description], and a trailing tonal
 * value pill with a Material Symbol chevron. Tapping anywhere on the row opens a film-harmonized
 * [SilvrSheet] presenting every option as a spacious segmented radio row with clear selection state.
 */
@Composable
fun <T> PickerListRow(
    title: String,
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    shape: Shape,
    modifier: Modifier = Modifier,
    description: String? = null,
    optionNote: ((T) -> String?)? = null,
    leading: Symbol? = null,
) {
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    var expanded by remember { mutableStateOf(false) }

    ListRow(
        title = title,
        shape = shape,
        modifier = modifier,
        description = description,
        leading = leading,
        onClick = {
            haptics?.tick()
            expanded = true
        },
        trailing = {
            Surface(
                shape = SilvrShape.Full,
                color = scheme.secondaryContainer,
                contentColor = scheme.onSecondaryContainer,
            ) {
                Row(
                    modifier = Modifier.padding(start = Space.x3, end = Space.x2, top = Space.x1, bottom = Space.x1),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.x1),
                ) {
                    Text(
                        text = label(selected),
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Icon(
                        painterResource(Symbol.ChevronUp.res),
                        contentDescription = null,
                        tint = scheme.onSecondaryContainer.copy(alpha = 0.78f),
                        modifier = Modifier
                            .size(SilvrSize.IconCheckSmall)
                            .graphicsLayer { rotationZ = 180f },
                    )
                }
            }
        },
    )

    if (expanded) {
        SilvrSheet(
            title = title,
            note = label(selected),
            onDismiss = { expanded = false },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = SilvrSize.SheetMaxHeight)
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = Space.x4),
            ) {
                ListGroup(
                    count = options.size,
                    modifier = Modifier.selectableGroup(),
                ) { index, optionShape ->
                    val option = options[index]
                    val isSelected = option == selected
                    val note = optionNote?.invoke(option)
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = SilvrSize.ListRowMin)
                            .selectable(
                                selected = isSelected,
                                role = Role.RadioButton,
                                onClick = {
                                    expanded = false
                                    if (!isSelected) {
                                        haptics?.selection()
                                        onSelect(option)
                                    }
                                },
                            ),
                        shape = optionShape,
                        color = if (isSelected) scheme.primaryContainer else scheme.surfaceContainer,
                        contentColor = if (isSelected) scheme.onPrimaryContainer else scheme.onSurface,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = Space.x4, vertical = Space.x3),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Space.x4),
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(Space.x1),
                            ) {
                                Text(
                                    text = label(option),
                                    style = MaterialTheme.typography.titleSmall,
                                )
                                if (note != null) {
                                    Text(
                                        text = note,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (isSelected) scheme.onPrimaryContainer else scheme.onSurfaceVariant,
                                    )
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .size(SilvrSize.Badge)
                                    .then(
                                        if (isSelected) {
                                            Modifier.background(scheme.primary, SilvrShape.Full)
                                        } else {
                                            Modifier.border(Space.StateStroke, scheme.outline, SilvrShape.Full)
                                        },
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (isSelected) {
                                    Icon(
                                        painterResource(Symbol.Check.res),
                                        contentDescription = null,
                                        tint = scheme.onPrimary,
                                        modifier = Modifier.size(SilvrSize.TileBadgeIcon),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** A list row with a Material 3 switch; the whole row toggles. */
@Composable
fun SwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    shape: Shape,
    modifier: Modifier = Modifier,
    description: String? = null,
    leading: Symbol? = null,
) {
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    ListRow(
        title = title,
        shape = shape,
        modifier = modifier,
        description = description,
        leading = leading,
        onClick = {
            haptics?.selection()
            onCheckedChange(!checked)
        },
        trailing = {
            Switch(
                checked = checked,
                onCheckedChange = { next ->
                    haptics?.selection()
                    onCheckedChange(next)
                },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = scheme.onPrimary,
                    checkedTrackColor = scheme.primary,
                    uncheckedThumbColor = scheme.outline,
                    uncheckedTrackColor = scheme.surfaceContainerHighest,
                    uncheckedBorderColor = scheme.outline,
                ),
            )
        },
    )
}

// ---- Screens ----------------------------------------------------------------------------------------

/** Segmented list-group row holding a title, optional caption, and selector control below. */
@Composable
fun ChoiceListRow(
    title: String,
    shape: Shape,
    modifier: Modifier = Modifier,
    description: String? = null,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(
            Modifier.padding(horizontal = Space.x4, vertical = Space.x3),
            verticalArrangement = Arrangement.spacedBy(Space.x2),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(Space.x1)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                if (description != null) {
                    Text(
                        description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            content()
        }
    }
}

/** Tonal crimson confirmation trigger (`Purge`, `Delete`) paired with a destructive [SilvrDialog]. */
@Composable
fun SilvrDestructiveButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentDescription: String = label,
) {
    val haptics = LocalHaptics.current
    val reducedMotion = rememberReducedMotion()
    Button(
        onClick = {
            haptics?.tick()
            onClick()
        },
        enabled = enabled,
        modifier = modifier
            .defaultMinSize(minHeight = SilvrSize.TouchTarget)
            .semantics { this.contentDescription = contentDescription },
        shapes = ButtonDefaults.shapes(
            shape = SilvrShape.Full,
            pressedShape = if (reducedMotion) SilvrShape.Full else SilvrShape.Medium,
        ),
        colors = ButtonDefaults.buttonColors(
            containerColor = SilvrColors.errorContainer,
            contentColor = SilvrColors.onErrorContainer,
            disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f),
        ),
        border = BorderStroke(
            Space.StateStroke,
            if (enabled) SilvrColors.error.copy(alpha = 0.45f) else MaterialTheme.colorScheme.outlineVariant,
        ),
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
}

/**
 * M3 Expressive collapsing medium top bar for Settings and RAW Archive, driven by
 * [scrollBehavior] (`TopAppBarDefaults.exitUntilCollapsedScrollBehavior()`).
 */
@Composable
fun SilvrCollapsingTopBar(
    title: String,
    onBack: () -> Unit,
    scrollBehavior: TopAppBarScrollBehavior,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    tabularSubtitle: Boolean = false,
    backDescription: String = "Back",
    actions: @Composable RowScope.() -> Unit = {},
) {
    val reducedMotion = rememberReducedMotion()
    MediumFlexibleTopAppBar(
        title = {
            Text(
                title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
        },
        subtitle = if (subtitle != null) {
            {
                val baseStyle = LocalTextStyle.current
                Text(
                    subtitle,
                    style = if (tabularSubtitle) baseStyle.copy(fontFeatureSettings = "tnum") else baseStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            null
        },
        modifier = modifier,
        navigationIcon = {
            IconButton(
                onClick = onBack,
                modifier = Modifier.semantics { contentDescription = backDescription },
                shapes = IconButtonDefaults.shapes(
                    shape = SilvrShape.Full,
                    pressedShape = if (reducedMotion) SilvrShape.Full else SilvrShape.Medium,
                ),
            ) {
                Icon(painterResource(Symbol.ArrowBack.res), contentDescription = null)
            }
        },
        actions = actions,
        windowInsets = TopAppBarDefaults.windowInsets.union(
            WindowInsets.displayCutout.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
        ),
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.surface,
            scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
            navigationIconContentColor = MaterialTheme.colorScheme.onSurface,
            titleContentColor = MaterialTheme.colorScheme.onSurface,
            actionIconContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
        scrollBehavior = scrollBehavior,
    )
}

/** A top bar: back, a title with an optional subtitle, then [actions]. */
@Composable
fun SilvrTopBar(
    title: String?,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    backDescription: String = "Back",
    backSymbol: Symbol = Symbol.ArrowBack,
    containerColor: Color = Color.Unspecified,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    subtitleColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    titleStyle: TextStyle = MaterialTheme.typography.titleLarge,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val reducedMotion = rememberReducedMotion()
    Row(
        modifier
            .fillMaxWidth()
            .then(if (containerColor != Color.Unspecified) Modifier.background(containerColor) else Modifier)
            .windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .heightIn(min = SilvrSize.TopBar)
            .padding(horizontal = Space.x1),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) {
            IconButton(
                onClick = onBack,
                modifier = Modifier.semantics { contentDescription = backDescription },
                shapes = IconButtonDefaults.shapes(
                    shape = SilvrShape.Full,
                    pressedShape = if (reducedMotion) SilvrShape.Full else SilvrShape.Medium,
                ),
            ) {
                Icon(painterResource(backSymbol.res), contentDescription = null, tint = contentColor)
            }
        }
        Column(
            Modifier
                .weight(1f)
                .padding(start = Space.x1),
        ) {
            if (title != null) {
                Text(
                    title,
                    color = contentColor,
                    style = titleStyle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
            }
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = subtitleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        actions()
    }
}

/** A screen scaffold on the dynamic surface (or [SilvrColors.photoMatte] for photo screens). */
@Composable
fun SilvrScreen(
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surface,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    topBar: @Composable () -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) {
    Scaffold(
        modifier = modifier,
        topBar = topBar,
        bottomBar = bottomBar,
        containerColor = containerColor,
        contentColor = contentColor,
        contentWindowInsets = WindowInsets.safeDrawing,
        content = content,
    )
}

// ---- Floating toolbar --------------------------------------------------------------------------

/**
 * One item in a floating toolbar. [selected] expands into a filled pill with its [label] (editor
 * tabs); [active] stays an icon button in its filled symbol and film tint (e.g. a starred photo).
 * On [primary] FAB items, [emphasized] false softens the FAB to `secondaryContainer` (clean save).
 */
@Immutable
data class ToolbarItem(
    val symbol: Symbol,
    val label: String,
    val onClick: () -> Unit,
    val selected: Boolean = false,
    val active: Boolean = false,
    val destructive: Boolean = false,
    val enabled: Boolean = true,
    val emphasized: Boolean = true,
)

private const val DISABLED_TOOLBAR_ALPHA = 0.38f

/** M3E spring entrance for [SilvrFloatingToolbar] (`defaultSpatialSpec` slide + `fastEffectsSpec` fade). */
@Composable
internal fun silvrToolbarEnter(reducedMotion: Boolean): EnterTransition {
    if (reducedMotion) return fadeIn(snap())
    val slideSpec = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()
    val fadeSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    return slideInVertically(animationSpec = slideSpec) { it } + fadeIn(animationSpec = fadeSpec)
}

/** M3E spring exit for [SilvrFloatingToolbar] (`defaultSpatialSpec` slide + `fastEffectsSpec` fade). */
@Composable
internal fun silvrToolbarExit(reducedMotion: Boolean): ExitTransition {
    if (reducedMotion) return fadeOut(snap())
    val slideSpec = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()
    val fadeSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    return slideOutVertically(animationSpec = slideSpec) { it } + fadeOut(animationSpec = fadeSpec)
}

/**
 * MaterialGlass floating toolbar (viewer actions, roll selection actions, and editor tabs) with an
 * optional [primary] FAB that smoothly beads out of and tucks back into the glass pill via a shared
 * travel-merge `GlassGroup`.
 *
 * When items carry a [ToolbarItem.selected] tab state (Darkroom Editor), each item uses
 * [app.silvr.glass.GlassToolbarItem] with a sliding stretch-and-catch-up selection pill and
 * continuous finger-sweep switching. On photo screens, set [neutralMatte] to keep the resting glass
 * strictly achromatic (`#181818`).
 */
@Composable
fun SilvrFloatingToolbar(
    items: List<ToolbarItem>,
    modifier: Modifier = Modifier,
    primary: ToolbarItem? = null,
    neutralMatte: Boolean = false,
) {
    val haptics = LocalHaptics.current
    val reducedMotion = rememberReducedMotion()
    val scheme = MaterialTheme.colorScheme
    val colorSpec = if (reducedMotion) snap<Color>() else MaterialTheme.motionScheme.fastEffectsSpec()
    val hasSelectableTabs = items.any { it.selected }

    val toolbarBg = if (neutralMatte) SilvrColors.photoMatteGlass else scheme.surfaceContainerHigh
    val toolbarFg = if (neutralMatte) SilvrColors.onPhotoMatte else scheme.onSurface

    val lastPrimary = remember { arrayOfNulls<ToolbarItem>(1) }
    if (primary != null) lastPrimary[0] = primary
    val shownPrimary = primary ?: lastPrimary[0]

    val fabBg by animateColorAsState(
        targetValue = when {
            shownPrimary == null -> scheme.primary
            !shownPrimary.enabled -> scheme.surfaceContainerHighest
            shownPrimary.destructive -> SilvrColors.errorContainer
            shownPrimary.emphasized -> scheme.primary
            else -> scheme.secondaryContainer
        },
        animationSpec = colorSpec,
        label = "toolbarFabBg",
    )
    val fabFg by animateColorAsState(
        targetValue = when {
            shownPrimary == null -> scheme.onPrimary
            !shownPrimary.enabled -> scheme.onSurfaceVariant.copy(alpha = DISABLED_TOOLBAR_ALPHA)
            shownPrimary.destructive -> SilvrColors.onErrorContainer
            shownPrimary.emphasized -> scheme.onPrimary
            else -> scheme.onSecondaryContainer
        },
        animationSpec = colorSpec,
        label = "toolbarFabFg",
    )

    val colors = app.silvr.glass.GlassFloatingToolbarDefaults.colors(
        toolbarContainerColor = toolbarBg,
        toolbarContentColor = toolbarFg,
        fabContainerColor = fabBg,
        fabContentColor = fabFg,
    )

    app.silvr.glass.GlassHorizontalFloatingToolbar(
        showFab = primary != null,
        onFabClick = {
            if (primary != null && primary.enabled) {
                haptics?.click()
                primary.onClick()
            }
        },
        modifier = modifier,
        colors = colors,
        fabSize = app.silvr.glass.GlassFabSize.Baseline,
        fabEnabled = primary?.enabled == true,
        fabDescription = primary?.label,
        appearance = app.silvr.ui.SilvrGlass.ToolbarAppearance,
        tintAlpha = app.silvr.ui.SilvrGlass.TintAlphaPhoto,
        fabIcon = {
            val iconRes = shownPrimary?.symbol?.res ?: Symbol.Check.res
            Icon(painterResource(iconRes), contentDescription = null)
        },
    ) {
        items.forEach { item ->
            if (hasSelectableTabs) {
                app.silvr.glass.GlassToolbarItem(
                    selected = item.selected,
                    onClick = { item.onClick() },
                    enabled = item.enabled,
                    selectedContainerColor = scheme.primary,
                    selectedContentColor = scheme.onPrimary,
                    contentColor = toolbarFg,
                    modifier = Modifier.semantics { contentDescription = item.label },
                ) {
                    Icon(
                        painterResource(if (item.selected) item.symbol.filled else item.symbol.res),
                        contentDescription = null,
                        modifier = Modifier.size(SilvrSize.Icon),
                    )
                }
            } else {
                val contentColor by animateColorAsState(
                    targetValue = when {
                        item.destructive -> SilvrColors.error
                        item.active -> scheme.primary
                        else -> toolbarFg
                    },
                    animationSpec = colorSpec,
                    label = "toolbarIconColor",
                )
                app.silvr.glass.GlassToolbarAction(
                    onClick = {
                        haptics?.tick()
                        item.onClick()
                    },
                    enabled = item.enabled,
                    contentColor = contentColor,
                    modifier = Modifier.semantics { contentDescription = item.label },
                ) {
                    Icon(
                        painterResource(if (item.active) item.symbol.filled else item.symbol.res),
                        contentDescription = null,
                        modifier = Modifier.size(SilvrSize.Icon),
                    )
                }
            }
        }
    }
}

/** Compact circular status dot (`live` amber for warnings/advisor, `primary` for edited markers). */
@Composable
fun StatusDot(live: Boolean, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(SilvrSize.SwatchDot)
            .background(if (live) SilvrColors.live else MaterialTheme.colorScheme.primary, SilvrShape.Full),
    )
}

// ---- Develop indicators and histogram -------------------------------------------------------------

/**
 * A shot or clip developing, over its frame: the M3E loading indicator in the live colour inside
 * an optical-glass circular badge, with an optional live status pill beneath.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DevelopIndicator(
    modifier: Modifier = Modifier,
    label: String? = null,
) {
    if (label == null) {
        Box(modifier.semantics { contentDescription = "Developing" }) {
            ContainedLoadingIndicator(
                containerColor = SilvrColors.photoMatteGlass.copy(alpha = app.silvr.ui.SilvrGlass.TintAlphaPanel),
                indicatorColor = SilvrColors.live,
            )
        }
    } else {
        Column(
            modifier = modifier.semantics(mergeDescendants = true) { contentDescription = label },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Space.x3),
        ) {
            ContainedLoadingIndicator(
                containerColor = SilvrColors.photoMatteGlass.copy(alpha = app.silvr.ui.SilvrGlass.TintAlphaPanel),
                indicatorColor = SilvrColors.live,
            )
            StatusPill(text = label, tone = StatusTone.Caution)
        }
    }
}

/**
 * A tile developing in the roll grid: compact wavy ring in the live colour over the dark overlay.
 * When [progress] is non-null (`0f..1f`), renders determinate progress for an active clip develop.
 */
@Composable
fun TileDevelopRing(
    modifier: Modifier = Modifier,
    progress: Float? = null,
) {
    val strokePx = with(LocalDensity.current) { SilvrSize.SelectedOutline.toPx() }
    val stroke = remember(strokePx) { Stroke(width = strokePx) }
    val clamped = progress?.coerceIn(0f, 1f)
    Box(
        modifier
            .size(SilvrSize.TileDevelop)
            .background(Silvr.overlay, SilvrShape.Full)
            .padding(Space.x1)
            .semantics {
                contentDescription = if (clamped != null) "Developing, ${(clamped * 100).toInt()}%" else "Developing"
            },
        contentAlignment = Alignment.Center,
    ) {
        if (clamped != null) {
            CircularWavyProgressIndicator(
                progress = { clamped },
                modifier = Modifier.fillMaxSize(),
                color = SilvrColors.live,
                trackColor = SilvrColors.liveContainer,
                stroke = stroke,
                trackStroke = stroke,
            )
        } else {
            CircularWavyProgressIndicator(
                modifier = Modifier.fillMaxSize(),
                color = SilvrColors.live,
                trackColor = SilvrColors.liveContainer,
                stroke = stroke,
                trackStroke = stroke,
            )
        }
    }
}

/** Indeterminate M3E wavy linear progress bar for storage measurement and batch scans. */
@Composable
fun SilvrWavyLinearProgress(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    trackColor: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
) {
    val strokePx = with(LocalDensity.current) { SilvrSize.ProgressStroke.toPx() }
    val stroke = remember(strokePx) { Stroke(width = strokePx, cap = StrokeCap.Round) }
    LinearWavyProgressIndicator(
        modifier = modifier.fillMaxWidth(),
        color = color,
        trackColor = trackColor,
        stroke = stroke,
        trackStroke = stroke,
    )
}

/** Determinate M3E wavy linear progress bar for storage breakdown fractions. */
@Composable
fun SilvrWavyLinearProgress(
    progress: () -> Float,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    trackColor: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
) {
    val strokePx = with(LocalDensity.current) { SilvrSize.ProgressStroke.toPx() }
    val stroke = remember(strokePx) { Stroke(width = strokePx, cap = StrokeCap.Round) }
    LinearWavyProgressIndicator(
        progress = progress,
        modifier = modifier.fillMaxWidth(),
        color = color,
        trackColor = trackColor,
        stroke = stroke,
        trackStroke = stroke,
    )
}

/** Smooth-bar luminance histogram sparkline for the viewer matte and details sheet. */
@Composable
fun SilvrHistogramSpark(
    bins: FloatArray,
    modifier: Modifier = Modifier,
    color: Color = SilvrColors.onPhotoMatte.copy(alpha = 0.78f),
    trackColor: Color = SilvrColors.onPhotoMatte.copy(alpha = 0.16f),
) {
    Canvas(modifier.semantics { contentDescription = "Luminance histogram" }) {
        if (bins.isEmpty()) return@Canvas
        val col = size.width / bins.size
        val barW = (col * 0.72f).coerceAtLeast(1f)
        val radius = CornerRadius(barW / 2f, barW / 2f)
        drawLine(trackColor, Offset(0f, size.height - 0.5f), Offset(size.width, size.height - 0.5f), strokeWidth = 1f)
        bins.forEachIndexed { i, v ->
            val h = (v.coerceIn(0f, 1f) * size.height).coerceAtLeast(if (v > 0f) 2f else 0f)
            if (h > 0f) {
                drawRoundRect(
                    color = color,
                    topLeft = Offset(i * col + (col - barW) / 2f, size.height - h),
                    size = Size(barW, h),
                    cornerRadius = radius,
                )
            }
        }
    }
}

/** Wraps a pushed destination so Android's predictive-back gesture scales and rounds the screen cleanly. */
@Composable
fun PredictiveBackScreen(onBack: () -> Unit, enabled: Boolean = true, content: @Composable () -> Unit) {
    val scope = rememberCoroutineScope()
    val progress = remember { Animatable(0f) }
    var edge by remember { mutableFloatStateOf(0f) }
    val reducedMotion = rememberReducedMotion()
    val cancelSpec = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.defaultSpatialSpec()
    PredictiveBackHandler(enabled = enabled) { flow ->
        try {
            flow.collect { event ->
                edge = if (event.swipeEdge == BackEventCompat.EDGE_LEFT) -1f else 1f
                progress.snapTo(event.progress)
            }
            onBack()
        } catch (_: CancellationException) {
            scope.launch { progress.animateTo(0f, cancelSpec) }
        }
    }
    Box(
        Modifier.fillMaxSize().graphicsLayer {
            val p = progress.value
            if (p > 0f) {
                val s = 1f - 0.1f * p
                scaleX = s
                scaleY = s
                translationX = edge * p * size.width * 0.08f
                shape = RoundedCornerShape(Space.x8 * p)
                clip = true
            }
        },
    ) { content() }
}
