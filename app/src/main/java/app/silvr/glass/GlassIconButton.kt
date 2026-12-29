/*
 * Adapted from MaterialGlass (https://github.com/Rahkeen/MaterialGlass)
 * Copyright (c) 2026 Rikin Marfatia — MIT License (see LICENSE-MaterialGlass-MIT.txt)
 * Modified for Silvr: 48dp accessible hit targets wrapping 40dp/32dp visual glass shapes,
 * enabled state, reducedMotion, and adaptiveGlass fallback outside GlassScope.
 */
package app.silvr.glass

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp

enum class GlassIconButtonWidth { Narrow, Default, Wide }

fun GlassButtonSize.iconButtonWidth(width: GlassIconButtonWidth): Dp = when (width) {
    GlassIconButtonWidth.Default -> height
    GlassIconButtonWidth.Narrow -> when (this) {
        GlassButtonSize.ExtraSmall -> 28.dp
        GlassButtonSize.Small -> 32.dp
        GlassButtonSize.Medium -> 48.dp
        GlassButtonSize.Large -> 64.dp
        GlassButtonSize.ExtraLarge -> 104.dp
    }
    GlassIconButtonWidth.Wide -> when (this) {
        GlassButtonSize.ExtraSmall -> 40.dp
        GlassButtonSize.Small -> 52.dp
        GlassButtonSize.Medium -> 72.dp
        GlassButtonSize.Large -> 128.dp
        GlassButtonSize.ExtraLarge -> 184.dp
    }
}

val GlassButtonSize.iconButtonIconSize: Dp
    get() = when (this) {
        GlassButtonSize.ExtraSmall -> 20.dp
        GlassButtonSize.Small -> 22.dp
        GlassButtonSize.Medium -> 24.dp
        GlassButtonSize.Large -> 32.dp
        GlassButtonSize.ExtraLarge -> 40.dp
    }

/**
 * Optical liquid-glass icon button following M3 Expressive sizing and Apple HIG accessibility:
 * wraps visual glass shapes under 48 dp in a 48 dp interactive hit target without inflating the
 * glass SDF itself.
 */
@Composable
fun GlassIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    size: GlassButtonSize = GlassButtonSize.Small,
    width: GlassIconButtonWidth = GlassIconButtonWidth.Default,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    tintAlpha: Float = GlassSplitButtonDefaults.TintAlpha,
    appearance: GlassAppearance = GlassSplitButtonDefaults.appearance(size),
    group: GlassGroup? = null,
    minTouchTarget: Dp = 48.dp,
    content: @Composable () -> Unit,
) {
    val reducedMotion = LocalGlassConfig.current.reducedMotion
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val press = remember { Animatable(0f) }
    PressSpring(
        interactionSource = interactionSource,
        press = press,
        spatialSpec = GlassSplitButtonDefaults.MotionScheme.slowSpatialSpec(),
        reducedMotion = reducedMotion,
    )
    val squish by animateFloatAsState(
        targetValue = if (pressed && enabled && !reducedMotion) 1f else 0f,
        animationSpec = if (reducedMotion) snap() else GlassSplitButtonDefaults.MotionScheme.fastSpatialSpec(),
        label = "glassIconSquish",
    )

    val scale = if (reducedMotion) 1f else PressShape.scale(press.value)
    val corner = lerp(size.height / 2, PressShape.corner(size.height), squish) / scale
    val effectiveContent = if (enabled) contentColor else contentColor.copy(alpha = 0.38f)

    Box(
        modifier = modifier
            .defaultMinSize(minWidth = minTouchTarget, minHeight = minTouchTarget)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(DpSize(size.iconButtonWidth(width), size.height))
                .adaptiveGlass(
                    corners = GlassCorners(corner),
                    tint = containerColor.withTint(tintAlpha),
                    group = group,
                    scale = scale,
                    appearance = appearance,
                ),
            contentAlignment = Alignment.Center,
        ) {
            CompositionLocalProvider(LocalContentColor provides effectiveContent) {
                Box(
                    modifier = Modifier
                        .size(size.iconButtonIconSize)
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    content()
                }
            }
        }
    }
}
