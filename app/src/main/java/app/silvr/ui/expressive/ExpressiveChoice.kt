package app.silvr.ui.expressive

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.ToggleButtonShapes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import app.silvr.ui.SilvrColors
import app.silvr.ui.SilvrShape
import app.silvr.ui.SilvrSize
import app.silvr.ui.SilvrTabularType
import app.silvr.ui.LocalHaptics
import app.silvr.ui.Space
import app.silvr.ui.rememberReducedMotion

/** Where a button sits in a connected group, which sets its corner treatment. */
internal enum class GroupPosition { Only, Leading, Middle, Trailing }

internal fun groupPosition(index: Int, count: Int): GroupPosition = when {
    count <= 1 -> GroupPosition.Only
    index == 0 -> GroupPosition.Leading
    index == count - 1 -> GroupPosition.Trailing
    else -> GroupPosition.Middle
}

@Composable
private fun connectedShapes(position: GroupPosition): ToggleButtonShapes = when (position) {
    GroupPosition.Only -> ToggleButtonDefaults.shapesFor(SilvrSize.ButtonHeightSmall)
    GroupPosition.Leading -> ButtonGroupDefaults.connectedLeadingButtonShapes()
    GroupPosition.Middle -> ButtonGroupDefaults.connectedMiddleButtonShapes()
    GroupPosition.Trailing -> ButtonGroupDefaults.connectedTrailingButtonShapes()
}

/**
 * One choice among 2 to 5 options as a real M3 Expressive [ButtonGroup] with neighbour-squish press
 * physics (`animateWidth`): the selected button fills in the dynamic film tint and rounds fully.
 * [dimmedSelected] shows the selected option in the live container (e.g. HDR single-frame fallback).
 */
@Composable
fun <T> ConnectedChoice(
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
    val reducedMotion = rememberReducedMotion()
    val colors = ToggleButtonDefaults.colors(
        containerColor = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        checkedContainerColor = if (dimmedSelected) SilvrColors.liveContainer else MaterialTheme.colorScheme.primary,
        checkedContentColor = if (dimmedSelected) SilvrColors.onLiveContainer else MaterialTheme.colorScheme.onPrimary,
    )
    val labelStyle = MaterialTheme.typography.labelLarge
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(modifier.fillMaxWidth()) {
        // A label too long for its button at a large font size wraps to a second line instead of
        // being cut off; the tallest label sets every button's height, so the group stays even.
        val gap = ButtonGroupDefaults.ConnectedSpaceBetween
        val count = options.size.coerceAtLeast(1)
        val labelWidth = (maxWidth - gap * (count - 1)) / count - Space.x2 * 2
        val buttonHeight = with(LocalDensity.current) {
            val widthPx = labelWidth.roundToPx().coerceAtLeast(1)
            val tallest = options.maxOfOrNull { option ->
                measurer.measure(label(option), labelStyle, maxLines = 2, constraints = Constraints(maxWidth = widthPx)).size.height
            } ?: 0
            maxOf(SilvrSize.ButtonHeightSmall, tallest.toDp() + Space.x2 * 2)
        }
        ButtonGroup(
            overflowIndicator = {},
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup()
                .semantics { contentDescription = description },
            expandedRatio = if (reducedMotion) 0f else ButtonGroupDefaults.ExpandedRatio,
            horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
        ) {
            options.forEachIndexed { index, option ->
                val on = option == selected
                customItem(
                    buttonGroupContent = {
                        val interactionSource = remember { MutableInteractionSource() }
                        ToggleButton(
                            checked = on,
                            onCheckedChange = {
                                if (!on) {
                                    haptics?.selection()
                                    onSelect(option)
                                }
                            },
                            interactionSource = interactionSource,
                            modifier = Modifier
                                .weight(1f)
                                .animateWidth(interactionSource)
                                .heightIn(min = buttonHeight)
                                .semantics {
                                    role = Role.RadioButton
                                    optionDescription?.let { contentDescription = it(option) }
                                    if (on && dimmedSelected) stateDescription = "Selected, not running"
                                },
                            enabled = enabled(option),
                            shapes = connectedShapes(groupPosition(index, options.size)),
                            contentPadding = PaddingValues(horizontal = Space.x2),
                            colors = colors,
                        ) {
                            Text(label(option), style = labelStyle, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                        }
                    },
                    menuContent = {},
                )
            }
        }
    }
}

/** One choice among many as a scrolling row of filter chips (white balance, aspect, gate). */
@Composable
fun <T> ChipChoice(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    description: String,
    modifier: Modifier = Modifier,
    optionDescription: ((T) -> String)? = null,
) {
    val haptics = LocalHaptics.current
    Row(
        modifier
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
                label = { Text(label(option), style = MaterialTheme.typography.labelLarge) },
                modifier = Modifier
                    .heightIn(min = SilvrSize.TouchTarget)
                    .semantics {
                        role = Role.RadioButton
                        optionDescription?.let { contentDescription = it(option) }
                    },
                shape = SilvrShape.Medium,
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ),
                border = FilterChipDefaults.filterChipBorder(
                    enabled = true,
                    selected = on,
                    borderColor = MaterialTheme.colorScheme.outlineVariant,
                    selectedBorderColor = MaterialTheme.colorScheme.primaryContainer,
                ),
            )
        }
    }
}

/** A titled choice row for sheets: the title, an optional note (tabular numerals), then the choice below. */
@Composable
fun ChoiceRow(
    title: String,
    modifier: Modifier = Modifier,
    note: String? = null,
    noteIsLive: Boolean = false,
    content: @Composable () -> Unit,
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.x2)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            if (note != null) {
                Text(
                    note,
                    style = SilvrTabularType.note,
                    color = if (noteIsLive) SilvrColors.live else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        content()
    }
}
