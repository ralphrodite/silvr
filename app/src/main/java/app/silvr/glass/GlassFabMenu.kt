/*
 * Adapted from MaterialGlass (https://github.com/Rahkeen/MaterialGlass)
 * Copyright (c) 2026 Rikin Marfatia — MIT License (see LICENSE-MaterialGlass-MIT.txt)
 * Modified for Silvr: Material Symbols vector drawable, GlassHaptics, reducedMotion, adaptiveGlass.
 */
package app.silvr.glass

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.util.lerp
import app.silvr.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.round
import kotlin.math.roundToInt

@Immutable
data class GlassFabMenuColors(
    val fabContainerColor: Color,
    val fabContentColor: Color,
    val closeContainerColor: Color,
    val closeContentColor: Color,
    val itemContainerColor: Color,
    val itemContentColor: Color,
)

object GlassFabMenuDefaults {
    val CloseButtonSize = 56.dp
    val CloseButtonCorner = CloseButtonSize / 2
    val CloseIconSize = 20.dp
    val ItemHeight = 56.dp
    val ItemCorner = ItemHeight / 2
    val ItemLeadingPadding = 24.dp
    val ItemTrailingPadding = 24.dp
    val ItemIconSize = 24.dp
    val ItemIconLabelSpacing = 8.dp
    val CloseButtonGap = 8.dp
    val ItemGap = 4.dp
    const val ShoveStiffness = 60f
    const val ShoveDamping = 0.45f
    val TravelMergeRadius = 60.dp
    const val ShrinkDelay = 0.35f
    const val WidenDelay = 0.6f
    const val ContentFadeEnd = 0.2f
    const val StaggerDelayMillis = 40L
    const val TintAlpha = 0.72f
    val Appearance = GlassAppearance().sizedFor(ItemHeight)

    fun expansionSpec(expanding: Boolean, stiffness: Float = Spring.StiffnessVeryLow): AnimationSpec<Float> = spring(
        dampingRatio = if (expanding) Spring.DampingRatioLowBouncy else Spring.DampingRatioNoBouncy,
        stiffness = stiffness,
        visibilityThreshold = 0.0001f,
    )

    val AddToCloseIcon: @Composable (progress: () -> Float) -> Unit = { progress ->
        Icon(
            painter = painterResource(R.drawable.ic_close),
            contentDescription = null,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { rotationZ = 45f * (1f - progress()) },
        )
    }

    @Composable
    fun darkGlassColors() = with(MaterialTheme.colorScheme) {
        GlassFabMenuColors(
            fabContainerColor = surfaceContainerHigh,
            fabContentColor = onSurface,
            closeContainerColor = primary,
            closeContentColor = onPrimary,
            itemContainerColor = surfaceContainerHigh,
            itemContentColor = onSurface,
        )
    }
}

private const val MaxFabMenuItems = 6

@Stable
class GlassFabMenuScope internal constructor(
    internal val group: GlassGroup,
    internal val state: GlassFabMenuState,
    internal val expanded: Boolean,
    internal val onExpandedChange: (Boolean) -> Unit,
    internal val colors: GlassFabMenuColors,
    internal val appearance: GlassAppearance,
    internal val tintAlpha: Float,
    internal val travelMergeRadius: Dp,
)

@Stable
internal class GlassFabMenuState {
    val checkedProgress = Animatable(0f)
    val expansions = List(MaxFabMenuItems) { Animatable(0f) }
    var itemCount by mutableIntStateOf(0)
    var fabSize = GlassFabSize.Baseline

    fun fabLength(): Dp = lerp(fabSize.containerSize, GlassFabMenuDefaults.CloseButtonSize, checkedProgress.value.coerceIn(0f, 1f))

    fun pressGrowth(piece: Int): Dp =
        PressShape.growth(if (piece == 0) fabLength() else GlassFabMenuDefaults.ItemHeight)

    val itemPresses = List(MaxFabMenuItems) { Animatable(0f) }
    val itemShoves = List(MaxFabMenuItems) { Animatable(0f) }
    val fabPress = Animatable(0f)
    val fabShove = Animatable(0f)

    fun expansionOf(index: Int): Float = expansions.getOrNull(index)?.value ?: 0f

    val slots = arrayOfNulls<GlassFabMenuItemSlot>(MaxFabMenuItems)
    val itemBounds = Array(MaxFabMenuItems) { Rect.Zero }

    fun itemAt(position: Offset, current: Int, gapPx: Float): Int {
        if (current in 0 until itemCount && slots[current]?.enabled == true) {
            val b = itemBounds[current]
            if (Rect(b.left, b.top - gapPx, b.right, b.bottom + gapPx).contains(position)) return current
        }
        for (i in 0 until itemCount) {
            if (slots[i]?.enabled == true && itemBounds[i].contains(position)) return i
        }
        return -1
    }

    fun Density.pressDeltas(count: Int, linked: Boolean): Pair<FloatArray, FloatArray> {
        val pieces = count + 1
        fun hasBelow(j: Int) = j > 1 || (j == 1 && linked)
        fun hasAbove(j: Int) = j + 1 < pieces && (j > 0 || linked)
        val growth = FloatArray(pieces) { j -> pressGrowth(j).toPx() }
        val press = FloatArray(pieces) { j ->
            (if (j == 0) fabPress.value else itemPresses[j - 1].value).coerceAtLeast(0f)
        }
        val shove = FloatArray(pieces) { j -> if (j == 0) fabShove.value else itemShoves[j - 1].value }
        val share = FloatArray(pieces) { j ->
            val neighbors = (if (hasBelow(j)) 1 else 0) + (if (hasAbove(j)) 1 else 0)
            if (neighbors == 0) 0f else growth[j] / neighbors
        }
        val heights = FloatArray(pieces) { j ->
            var h = press[j] * growth[j]
            if (hasBelow(j)) h -= shove[j - 1] * share[j - 1]
            if (hasAbove(j)) h -= shove[j + 1] * share[j + 1]
            h
        }
        val gaps = FloatArray(count) { j ->
            if (!hasAbove(j)) {
                0f
            } else {
                -(press[j] - shove[j]) * share[j] - (press[j + 1] - shove[j + 1]) * share[j + 1]
            }
        }
        return heights to gaps
    }
}

internal class GlassFabMenuItemSlot {
    var index by mutableIntStateOf(-1)
    val interactionSource = MutableInteractionSource()
    var onClick: () -> Unit = {}
    var enabled = false
}

@Composable
fun GlassFabMenu(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    colors: GlassFabMenuColors = GlassFabMenuDefaults.darkGlassColors(),
    fabSize: GlassFabSize = GlassFabSize.Baseline,
    appearance: GlassAppearance = GlassFabMenuDefaults.Appearance,
    travelMergeRadius: Dp = GlassFabMenuDefaults.TravelMergeRadius,
    tintAlpha: Float = GlassFabMenuDefaults.TintAlpha,
    staggerDelayMillis: Long = GlassFabMenuDefaults.StaggerDelayMillis,
    expansionStiffness: Float = Spring.StiffnessVeryLow,
    fabIcon: @Composable (progress: () -> Float) -> Unit = GlassFabMenuDefaults.AddToCloseIcon,
    content: @Composable GlassFabMenuScope.() -> Unit,
) {
    val reducedMotion = LocalGlassConfig.current.reducedMotion
    val group = remember { GlassGroup(mergeRadius = 0.dp) }
    val state = remember { GlassFabMenuState() }
    SideEffect { state.fabSize = fabSize }
    val currentOnExpandedChange by rememberUpdatedState(onExpandedChange)
    val stableOnExpandedChange = remember { { value: Boolean -> currentOnExpandedChange(value) } }

    BackHandler(enabled = expanded) { stableOnExpandedChange(false) }

    LaunchedEffect(expanded, reducedMotion) {
        val target = if (expanded) 1f else 0f
        if (reducedMotion) {
            state.checkedProgress.snapTo(target)
            state.expansions.forEach { it.snapTo(target) }
            return@LaunchedEffect
        }
        val spec = GlassFabMenuDefaults.expansionSpec(expanded, expansionStiffness)
        launch { state.checkedProgress.animateTo(target, spec) }
        val count = state.itemCount
        state.expansions.forEachIndexed { i, expansion ->
            val order = if (expanded) i else (count - 1 - i).coerceAtLeast(0)
            val waiting = abs(expansion.value - (1f - target)) < 0.05f
            launch {
                if (waiting) delay(order * staggerDelayMillis)
                expansion.animateTo(target, spec)
            }
        }
    }

    val effectiveMerge = if (reducedMotion) 0.dp else travelMergeRadius
    val scope = remember(group, state, expanded, colors, appearance, tintAlpha, effectiveMerge) {
        GlassFabMenuScope(
            group = group,
            state = state,
            expanded = expanded,
            onExpandedChange = stableOnExpandedChange,
            colors = colors,
            appearance = appearance,
            tintAlpha = tintAlpha,
            travelMergeRadius = effectiveMerge,
        )
    }

    Layout(
        modifier = modifier,
        content = {
            scope.content()
            GlassToggleFab(
                expanded = expanded,
                onClick = { stableOnExpandedChange(!expanded) },
                progress = state.checkedProgress,
                press = state.fabPress,
                shove = state.fabShove,
                heightDelta = { with(state) { pressDeltas(itemCount, expanded).first[0] } },
                fabSize = fabSize,
                colors = colors,
                tintAlpha = tintAlpha,
                group = group,
                appearance = appearance,
                icon = fabIcon,
            )
        },
    ) { measurables, _ ->
        val fab = measurables.last()
        val items = measurables.dropLast(1).take(MaxFabMenuItems)
        if (state.itemCount != items.size) state.itemCount = items.size

        val itemHeight = GlassFabMenuDefaults.ItemHeight.toPx()
        val itemGap = GlassFabMenuDefaults.ItemGap.toPx()
        val closeGap = GlassFabMenuDefaults.CloseButtonGap.toPx()
        val fabSlot = fabSize.containerSize.roundToPx()

        val fabPlaceable = fab.measure(Constraints.fixed(fabSlot, fabSlot))
        val fullWidths = items.map { it.maxIntrinsicWidth(itemHeight.roundToInt()).coerceAtLeast(itemHeight.roundToInt()) }
        val width = maxOf(fabSlot, fullWidths.maxOrNull() ?: 0)
        val stackHeight = if (items.isEmpty()) 0 else {
            (closeGap + itemHeight + (items.size - 1) * (itemHeight + itemGap)).roundToInt()
        }
        val fabTop = stackHeight

        val (heightDeltas, gapDeltas) = with(state) { pressDeltas(items.size, expanded) }
        val heights = FloatArray(items.size) { i -> (itemHeight + heightDeltas[i + 1]).coerceAtLeast(0f) }
        val tops = FloatArray(items.size)
        var floor = fabTop - heightDeltas[0] - (closeGap + gapDeltas.getOrElse(0) { 0f })
        for (i in items.indices) {
            val restTop = floor - heights[i]
            floor = restTop - (itemGap + gapDeltas.getOrElse(i + 1) { 0f })
            val e = state.expansions[i].value.coerceAtLeast(0f)
            tops[i] = fabTop + e * (restTop - fabTop)
        }

        val itemPlaceables = items.mapIndexed { i, measurable ->
            val slot = measurable.layoutId as? GlassFabMenuItemSlot
            if (slot != null && slot.index != i) slot.index = i
            state.slots[i] = slot
            val e = state.expansions[i].value
            val widen = ((e - GlassFabMenuDefaults.WidenDelay) / (1f - GlassFabMenuDefaults.WidenDelay))
                .coerceIn(0f, 1f)
            val press = state.itemPresses[i].value.coerceAtLeast(0f)
            val w = (lerp(itemHeight, fullWidths[i].toFloat(), widen) * PressShape.scale(press)).roundToInt()
            val h = (round(tops[i] + heights[i]) - round(tops[i])).toInt().coerceAtLeast(0)
            measurable.measure(Constraints.fixed(w.coerceAtLeast(0), h))
        }

        for (i in items.size until MaxFabMenuItems) state.slots[i] = null

        layout(width, fabTop + fabSlot) {
            itemPlaceables.forEachIndexed { i, placeable ->
                val y = round(tops[i]).toInt()
                placeable.placeRelative(width - placeable.width, y)
                val left = if (layoutDirection == LayoutDirection.Ltr) width - placeable.width else 0
                state.itemBounds[i] = Rect(
                    left.toFloat(),
                    y.toFloat(),
                    (left + placeable.width).toFloat(),
                    (y + placeable.height).toFloat(),
                )
            }
            fabPlaceable.placeRelative(width - fabSlot, fabTop)
        }
    }
}

@Composable
fun GlassFabMenuScope.GlassFabMenuItem(
    onClick: () -> Unit,
    text: @Composable () -> Unit,
    icon: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = LocalGlassConfig.current.reducedMotion
    val slot = remember { GlassFabMenuItemSlot() }
    val index = slot.index
    val e = state.expansionOf(index)
    val collapse = 1f - e
    val shrink = ((collapse - GlassFabMenuDefaults.ShrinkDelay) / (1f - GlassFabMenuDefaults.ShrinkDelay))
        .coerceIn(0f, 1f)
    val contentAlpha = (1f - collapse / GlassFabMenuDefaults.ContentFadeEnd).coerceIn(0f, 1f)
    val travel = (4f * e * collapse).coerceIn(0f, 1f)
    val out = expanded && contentAlpha > 0f

    val interactionSource = slot.interactionSource
    val pressed by interactionSource.collectIsPressedAsState()
    val currentOnClick by rememberUpdatedState(onClick)
    SideEffect {
        slot.onClick = { currentOnClick() }
        slot.enabled = out
    }
    val haptics = LocalGlassHaptics.current
    val unplaced = remember { Animatable(0f) }
    PressSpring(
        interactionSource = interactionSource,
        press = state.itemPresses.getOrNull(index) ?: unplaced,
        spatialSpec = MaterialTheme.motionScheme.slowSpatialSpec(),
        shove = state.itemShoves.getOrNull(index),
        shoveSpec = spring(GlassFabMenuDefaults.ShoveDamping, GlassFabMenuDefaults.ShoveStiffness),
        reducedMotion = reducedMotion,
    )
    val squish by animateFloatAsState(
        targetValue = if (pressed && !reducedMotion) 1f else 0f,
        animationSpec = if (reducedMotion) snap() else MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "fabMenuItemSquish",
    )
    val count = state.itemCount
    val isTop = index == count - 1
    val semantics = if (!out) {
        Modifier.clearAndSetSemantics {}
    } else {
        Modifier.semantics {
            role = Role.Button
            onClick {
                currentOnClick()
                true
            }
            if (isTop) {
                customActions = listOf(
                    CustomAccessibilityAction("Close menu") {
                        onExpandedChange(false)
                        true
                    },
                )
            }
        }
    }

    Box(
        modifier = modifier
            .layoutId(slot)
            .adaptiveGlass(
                corners = GlassCorners(lerp(GlassFabMenuDefaults.ItemCorner, PressShape.corner(GlassFabMenuDefaults.ItemHeight), squish)),
                tint = colors.itemContainerColor.copy(alpha = tintAlpha),
                group = group,
                scale = 1f - shrink,
                appearance = appearance,
                mergeRadius = travelMergeRadius * travel,
            )
            .graphicsLayer { alpha = contentAlpha }
            .then(semantics)
            .pointerInput(slot, state) { sweepPress(slot, state, haptics) },
        contentAlignment = Alignment.CenterEnd,
    ) {
        CompositionLocalProvider(
            LocalContentColor provides colors.itemContentColor,
            LocalTextStyle provides MaterialTheme.typography.titleMedium,
        ) {
            Row(
                modifier = Modifier
                    .wrapContentWidth(Alignment.End, unbounded = true)
                    .padding(
                        start = GlassFabMenuDefaults.ItemLeadingPadding,
                        end = GlassFabMenuDefaults.ItemTrailingPadding,
                    ),
                horizontalArrangement = Arrangement.spacedBy(GlassFabMenuDefaults.ItemIconLabelSpacing),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(GlassFabMenuDefaults.ItemIconSize), contentAlignment = Alignment.Center) {
                    icon()
                }
                text()
            }
        }
    }
}

private suspend fun PointerInputScope.sweepPress(
    start: GlassFabMenuItemSlot,
    state: GlassFabMenuState,
    haptics: GlassHaptics?,
) {
    val gapPx = GlassFabMenuDefaults.ItemGap.toPx()
    awaitEachGesture {
        val down = awaitFirstDown()
        val startIndex = start.index
        if (startIndex !in 0 until state.itemCount || !start.enabled) return@awaitEachGesture
        down.consume()

        var active = startIndex
        var press = PressInteraction.Press(down.position)
        start.interactionSource.tryEmit(press)

        fun release(click: Boolean) {
            val slot = state.slots.getOrNull(active) ?: return
            if (click) {
                slot.interactionSource.tryEmit(PressInteraction.Release(press))
                if (slot.enabled) slot.onClick()
            } else {
                slot.interactionSource.tryEmit(PressInteraction.Cancel(press))
            }
        }

        try {
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == down.id }
                if (change == null) {
                    release(click = false)
                    break
                }
                if (!change.pressed) {
                    if (active >= 0) release(click = true)
                    break
                }
                change.consume()

                val position = state.itemBounds[startIndex].topLeft + change.position
                val hit = state.itemAt(position, active, gapPx)
                if (hit != active) {
                    if (active >= 0) release(click = false)
                    active = hit
                    val slot = state.slots.getOrNull(hit)
                    if (slot != null) {
                        press = PressInteraction.Press(position - state.itemBounds[hit].topLeft)
                        slot.interactionSource.tryEmit(press)
                        haptics?.selection()
                    }
                }
            }
        } catch (e: Throwable) {
            if (active >= 0) release(click = false)
            throw e
        }
    }
}

@Composable
private fun GlassToggleFab(
    expanded: Boolean,
    onClick: () -> Unit,
    progress: Animatable<Float, *>,
    press: Animatable<Float, *>,
    shove: Animatable<Float, *>,
    heightDelta: Density.() -> Float,
    fabSize: GlassFabSize,
    colors: GlassFabMenuColors,
    tintAlpha: Float,
    group: GlassGroup,
    appearance: GlassAppearance,
    icon: @Composable (progress: () -> Float) -> Unit,
) {
    val reducedMotion = LocalGlassConfig.current.reducedMotion
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    PressSpring(
        interactionSource = interactionSource,
        press = press,
        spatialSpec = MaterialTheme.motionScheme.slowSpatialSpec(),
        shove = shove,
        shoveSpec = spring(GlassFabMenuDefaults.ShoveDamping, GlassFabMenuDefaults.ShoveStiffness),
        reducedMotion = reducedMotion,
    )
    val squish by animateFloatAsState(
        targetValue = if (pressed && !reducedMotion) 1f else 0f,
        animationSpec = if (reducedMotion) snap() else MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "fabToggleSquish",
    )

    val p = progress.value
    val pc = p.coerceIn(0f, 1f)
    val restCorner = lerp(fabSize.corner, GlassFabMenuDefaults.CloseButtonCorner, p)
    val pressedCorner = PressShape.corner(lerp(fabSize.containerSize, GlassFabMenuDefaults.CloseButtonSize, pc))
    val corner = lerp(restCorner, pressedCorner, squish)
    val tint = lerp(colors.fabContainerColor, colors.closeContainerColor, pc).copy(alpha = tintAlpha)
    val iconColor = lerp(colors.fabContentColor, colors.closeContentColor, pc)
    val iconSize = lerp(fabSize.iconSize, GlassFabMenuDefaults.CloseIconSize, pc)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .layout { measurable, constraints ->
                val side = lerp(fabSize.containerSize.toPx(), GlassFabMenuDefaults.CloseButtonSize.toPx(), pc)
                val pr = if (reducedMotion) 0f else press.value.coerceAtLeast(0f)
                val dh = heightDelta()
                val w = round(side * PressShape.scale(pr)).toInt().coerceAtLeast(0)
                val h = round(side + dh).toInt().coerceAtLeast(0)
                val placeable = measurable.measure(Constraints.fixed(w, h))
                layout(constraints.maxWidth, constraints.maxHeight) {
                    placeable.placeRelative(
                        x = constraints.maxWidth - placeable.width,
                        y = round(side - h).toInt(),
                    )
                }
            }
            .adaptiveGlass(
                corners = GlassCorners(corner),
                tint = tint,
                group = group,
                appearance = appearance,
            )
            .semantics {
                contentDescription = if (expanded) "Close menu" else "Open menu"
                stateDescription = if (expanded) "Expanded" else "Collapsed"
            }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides iconColor) {
            Box(Modifier.size(iconSize), contentAlignment = Alignment.Center) {
                icon { progress.value }
            }
        }
    }
}
