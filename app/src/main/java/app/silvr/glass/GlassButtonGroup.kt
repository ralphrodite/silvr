/*
 * Adapted from MaterialGlass (https://github.com/Rahkeen/MaterialGlass)
 * Copyright (c) 2026 Rikin Marfatia — MIT License (see LICENSE-MaterialGlass-MIT.txt)
 * Modified for Silvr: per-item enabled/description semantics, dark-glass contrast defaults,
 * reducedMotion support, and 48dp accessible hit target height.
 */
package app.silvr.glass

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import kotlin.math.roundToInt

@Immutable
data class GlassButtonGroupColors(
    val containerColor: Color,
    val contentColor: Color,
    val checkedContainerColor: Color,
    val checkedContentColor: Color,
)

object GlassButtonGroupDefaults {
    val Gap = GlassSplitButtonDefaults.Gap
    const val TintAlpha = GlassSplitButtonDefaults.TintAlpha
    val Appearance: GlassAppearance = GlassSplitButtonDefaults.Appearance

    fun appearance(size: GlassButtonSize): GlassAppearance = GlassSplitButtonDefaults.appearance(size)

    fun contentPadding(size: GlassButtonSize) = PaddingValues(horizontal = size.leadingStartPadding)

    /** Dark-room glass group: smoked dark resting cells, vivid film-seeded primary when selected. */
    @Composable
    fun darkGlassColors() = with(MaterialTheme.colorScheme) {
        GlassButtonGroupColors(
            containerColor = surfaceContainerHigh,
            contentColor = onSurface,
            checkedContainerColor = primary,
            checkedContentColor = onPrimary,
        )
    }

    @Composable
    fun primaryColors() = with(MaterialTheme.colorScheme) {
        GlassButtonGroupColors(
            containerColor = primaryContainer,
            contentColor = onPrimaryContainer,
            checkedContainerColor = primary,
            checkedContentColor = onPrimary,
        )
    }
}

@Composable
fun GlassButtonGroup(
    checked: List<Boolean>,
    onCheckedChange: (index: Int, checked: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    size: GlassButtonSize = GlassButtonSize.Small,
    role: Role = Role.RadioButton,
    colors: GlassButtonGroupColors = GlassButtonGroupDefaults.darkGlassColors(),
    appearance: GlassAppearance = GlassButtonGroupDefaults.appearance(size),
    gap: Dp = GlassButtonGroupDefaults.Gap,
    tintAlpha: Float = GlassButtonGroupDefaults.TintAlpha,
    checkedStiffness: Float = Spring.StiffnessMediumLow,
    contentPadding: PaddingValues = GlassButtonGroupDefaults.contentPadding(size),
    minTouchTarget: Dp = 48.dp,
    itemEnabled: (index: Int) -> Boolean = { true },
    itemDescription: ((index: Int) -> String)? = null,
    item: @Composable RowScope.(index: Int) -> Unit,
) {
    val count = checked.size
    val reducedMotion = LocalGlassConfig.current.reducedMotion
    val spatialSpec: AnimationSpec<Float> =
        if (reducedMotion) snap() else MaterialTheme.motionScheme.slowSpatialSpec()
    val group = remember { GlassGroup(mergeRadius = 0.dp) }
    val presses = remember(count) { List(count) { Animatable(0f) } }

    Layout(
        modifier = modifier.selectableGroup(),
        content = {
            for (index in 0 until count) {
                GlassGroupButton(
                    index = index,
                    count = count,
                    checked = checked[index],
                    enabled = itemEnabled(index),
                    description = itemDescription?.invoke(index),
                    onCheckedChange = { onCheckedChange(index, it) },
                    size = size,
                    role = role,
                    colors = colors,
                    tintAlpha = tintAlpha,
                    checkedStiffness = checkedStiffness,
                    appearance = appearance,
                    group = group,
                    press = presses[index],
                    spatialSpec = spatialSpec,
                    contentPadding = contentPadding,
                    content = { item(index) },
                )
            }
        },
    ) { measurables, constraints ->
        val spacingPx = gap.roundToPx()
        val totalSpacing = spacingPx * (count - 1).coerceAtLeast(0)
        val visualHeight = size.height.roundToPx()
        val touchTargetPx = minTouchTarget.roundToPx()
        val layoutHeight = maxOf(visualHeight, touchTargetPx)
        val minWidthPx = if (count > 0 && touchTargetPx * count + totalSpacing <= constraints.maxWidth) {
            touchTargetPx
        } else {
            40.dp.roundToPx()
        }
        val intrinsic = IntArray(count) { maxOf(measurables[it].maxIntrinsicWidth(layoutHeight), minWidthPx) }

        val fillWidth = constraints.minWidth - totalSpacing
        val base = if (count > 0 && fillWidth > intrinsic.sum()) {
            IntArray(count) { maxOf(fillWidth / count, intrinsic[it]) }
        } else {
            intrinsic
        }

        val widths = base.copyOf()
        if (count > 1 && !reducedMotion) {
            for (i in 0 until count) {
                val t = presses[i].value.coerceAtLeast(0f)
                if (t == 0f) continue
                val prev = i - 1
                val next = i + 1
                when (i) {
                    0, count - 1 -> {
                        val neighbor = if (i == 0) next else prev
                        val growth = (t * PressShape.growth(base[i].toFloat())).roundToInt()
                        widths[neighbor] -= growth
                        widths[i] += growth
                    }
                    else -> {
                        val growth = (t * PressShape.growth(base[i].toFloat()) / 2f).roundToInt()
                        widths[prev] -= growth
                        widths[next] -= growth
                        widths[i] += growth * 2
                    }
                }
            }
        }

        val placeables = measurables.mapIndexed { i, measurable ->
            val w = widths[i].coerceAtLeast(0)
            measurable.measure(Constraints.fixed(w, layoutHeight))
        }
        val width = (placeables.sumOf { it.width } + totalSpacing)
            .coerceIn(constraints.minWidth, constraints.maxWidth)
        layout(width, layoutHeight) {
            var x = 0
            placeables.forEach { placeable ->
                placeable.placeRelative(x, 0)
                x += placeable.width + spacingPx
            }
        }
    }
}

@Composable
private fun GlassGroupButton(
    index: Int,
    count: Int,
    checked: Boolean,
    enabled: Boolean,
    description: String?,
    onCheckedChange: (Boolean) -> Unit,
    size: GlassButtonSize,
    role: Role,
    colors: GlassButtonGroupColors,
    tintAlpha: Float,
    checkedStiffness: Float,
    appearance: GlassAppearance,
    group: GlassGroup,
    press: Animatable<Float, *>,
    spatialSpec: AnimationSpec<Float>,
    contentPadding: PaddingValues,
    content: @Composable RowScope.() -> Unit,
) {
    val reducedMotion = LocalGlassConfig.current.reducedMotion
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    PressSpring(interactionSource, press, spatialSpec, reducedMotion = reducedMotion)
    val squish by animateFloatAsState(
        targetValue = if (pressed && enabled && !reducedMotion) 1f else 0f,
        animationSpec = if (reducedMotion) snap() else MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "glassGroupSquish",
    )

    val checkedProgress = remember { Animatable(if (checked) 1f else 0f) }
    LaunchedEffect(checked, reducedMotion) {
        val target = if (checked) 1f else 0f
        if (reducedMotion) {
            checkedProgress.snapTo(target)
        } else {
            checkedProgress.animateTo(target, GlassSplitButtonDefaults.checkedSpec(checkedStiffness))
        }
    }
    val c = checkedProgress.value
    val cc = c.coerceIn(0f, 1f)

    val full = size.height / 2
    val inner = lerp(size.innerCorner, full, c)
    val leading = index == 0
    val trailing = index == count - 1
    val restCorners = GlassCorners(
        topStart = if (leading) full else inner,
        topEnd = if (trailing) full else inner,
        bottomEnd = if (trailing) full else inner,
        bottomStart = if (leading) full else inner,
    )
    val corners = restCorners.lerpTo(GlassCorners(PressShape.corner(size.height)), squish)
    val rawContainer = lerp(colors.containerColor, colors.checkedContainerColor, cc)
    val tint = (if (enabled) rawContainer else rawContainer.copy(alpha = rawContainer.alpha * 0.65f)).withTint(tintAlpha)
    val rawContent = lerp(colors.contentColor, colors.checkedContentColor, cc)
    val contentColor = if (enabled) rawContent else rawContent.copy(alpha = 0.38f)
    val visualHeight = size.height * if (reducedMotion) 1f else PressShape.scale(press.value)

    // Outer 48 dp touch container keeps Apple HIG / Android WCAG hit target compliance while the
    // inner Box renders the crisp 40 dp visual glass SDF without inflating it.
    Box(
        modifier = Modifier
            .then(
                if (description != null) Modifier.semantics { contentDescription = description } else Modifier,
            )
            .toggleable(
                value = checked,
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                role = role,
                onValueChange = onCheckedChange,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(visualHeight)
                .adaptiveGlass(
                    corners = corners,
                    tint = tint,
                    group = group,
                    appearance = appearance,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                modifier = Modifier
                    .wrapContentWidth(unbounded = true)
                    .padding(contentPadding),
                horizontalArrangement = Arrangement.spacedBy(size.iconLabelSpacing, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CompositionLocalProvider(
                    LocalContentColor provides contentColor,
                    LocalTextStyle provides GlassSplitButtonDefaults.labelStyle(size),
                ) {
                    content()
                }
            }
        }
    }
}
