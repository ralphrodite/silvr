/*
 * Adapted from MaterialGlass (https://github.com/Rahkeen/MaterialGlass)
 * Copyright (c) 2026 Rikin Marfatia — MIT License (see LICENSE-MaterialGlass-MIT.txt)
 * Modified for Silvr: Material Symbols drawables, configurable compact height for Viewer clips,
 * reducedMotion support, and adaptiveGlass compatibility.
 */
package app.silvr.glass

import androidx.annotation.DrawableRes
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.silvr.R
import kotlin.math.roundToInt

object GlassMediaControlsDefaults {
    val Height = 56.dp
    val SideWidth = 48.dp
    val PlayWidth = 76.dp
    val Spacing = 8.dp
    val PlayingCorner = 16.dp
    val SideIconSize = 22.dp
    val PlayIconSize = 26.dp

    const val ShoveStiffness = 60f
    const val ShoveDamping = 0.45f
    val TravelMergeRadius = 40.dp
    const val ShrinkDelay = 0.35f
    const val IconFadeEnd = 0.2f
    const val TintAlpha = 0.72f

    val Appearance = GlassAppearance(blurRadius = 1.dp).sizedFor(Height)

    @Composable
    fun colors(
        sideContainerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
        sideContentColor: Color = MaterialTheme.colorScheme.onSurface,
        pausedContainerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
        pausedContentColor: Color = MaterialTheme.colorScheme.onSurface,
        playingContainerColor: Color = MaterialTheme.colorScheme.primary,
        playingContentColor: Color = MaterialTheme.colorScheme.onPrimary,
    ) = GlassMediaControlsColors(
        sideContainerColor,
        sideContentColor,
        pausedContainerColor,
        pausedContentColor,
        playingContainerColor,
        playingContentColor,
    )
}

@Immutable
data class GlassMediaControlsColors(
    val sideContainerColor: Color,
    val sideContentColor: Color,
    val pausedContainerColor: Color,
    val pausedContentColor: Color,
    val playingContainerColor: Color,
    val playingContentColor: Color,
)

/**
 * Optical liquid-glass media controls: a morphing Play/Pause pill that beads out side buttons
 * (e.g. jump back / mute or jump forward) on playback via a shared [GlassGroup] travel-merge bell.
 */
@Composable
fun GlassMediaControls(
    playing: Boolean,
    onPlayingChange: (Boolean) -> Unit,
    onLeadingAction: () -> Unit,
    onTrailingAction: () -> Unit,
    modifier: Modifier = Modifier,
    showSides: Boolean = true,
    @DrawableRes leadingIcon: Int = R.drawable.ic_chevron_back,
    leadingDescription: String = "Back 5 seconds",
    @DrawableRes trailingIcon: Int = R.drawable.ic_volume_up,
    trailingDescription: String = "Mute",
    height: Dp = GlassMediaControlsDefaults.Height,
    sideWidth: Dp = GlassMediaControlsDefaults.SideWidth,
    playWidth: Dp = GlassMediaControlsDefaults.PlayWidth,
    colors: GlassMediaControlsColors = GlassMediaControlsDefaults.colors(),
    appearance: GlassAppearance = GlassMediaControlsDefaults.Appearance.sizedFor(height),
    travelMergeRadius: Dp = GlassMediaControlsDefaults.TravelMergeRadius,
    tintAlpha: Float = GlassMediaControlsDefaults.TintAlpha,
    expansionStiffness: Float = Spring.StiffnessVeryLow,
) {
    val reducedMotion = LocalGlassConfig.current.reducedMotion
    val spatialSpec: AnimationSpec<Float> =
        if (reducedMotion) snap() else MaterialTheme.motionScheme.slowSpatialSpec()
    val sidePressGrowth = PressShape.growth(sideWidth)
    val playPressGrowth = PressShape.growth(playWidth)
    val pressedCorner = PressShape.corner(height)
    val group = remember { GlassGroup(mergeRadius = 0.dp) }
    val replayPress = remember { Animatable(0f) }
    val playPress = remember { Animatable(0f) }
    val forwardPress = remember { Animatable(0f) }
    val replayShove = remember { Animatable(0f) }
    val playShove = remember { Animatable(0f) }
    val forwardShove = remember { Animatable(0f) }
    val shoveSpec: AnimationSpec<Float> = if (reducedMotion) {
        snap()
    } else {
        spring(
            dampingRatio = GlassMediaControlsDefaults.ShoveDamping,
            stiffness = GlassMediaControlsDefaults.ShoveStiffness,
        )
    }

    val expansion by animateFloatAsState(
        targetValue = if (showSides) 1f else 0f,
        animationSpec = if (reducedMotion) {
            snap()
        } else {
            spring(
                dampingRatio = if (showSides) Spring.DampingRatioLowBouncy else Spring.DampingRatioNoBouncy,
                stiffness = expansionStiffness,
                visibilityThreshold = 0.0001f,
            )
        },
        label = "mediaExpansion",
    )
    val collapse = 1f - expansion
    val shrink = ((collapse - GlassMediaControlsDefaults.ShrinkDelay) /
        (1f - GlassMediaControlsDefaults.ShrinkDelay)).coerceIn(0f, 1f)
    val sideIconAlpha = (1f - collapse / GlassMediaControlsDefaults.IconFadeEnd).coerceIn(0f, 1f)
    val travel = (4f * expansion * collapse).coerceIn(0f, 1f)
    SideEffect { group.mergeRadius = if (reducedMotion) 0.dp else travelMergeRadius * travel }

    val sideTint = colors.sideContainerColor.copy(alpha = tintAlpha)
    val effectsSpec: AnimationSpec<Color> =
        if (reducedMotion) snap() else MaterialTheme.motionScheme.defaultEffectsSpec()
    val playTint by animateColorAsState(
        targetValue = if (playing) {
            colors.playingContainerColor.copy(alpha = tintAlpha)
        } else {
            colors.pausedContainerColor.copy(alpha = tintAlpha)
        },
        animationSpec = effectsSpec,
        label = "mediaPlayTint",
    )
    val playIconColor by animateColorAsState(
        targetValue = if (playing) colors.playingContentColor else colors.pausedContentColor,
        animationSpec = effectsSpec,
        label = "mediaPlayIcon",
    )

    Layout(
        modifier = modifier,
        content = {
            MediaButton(
                press = replayPress,
                shove = replayShove,
                spatialSpec = spatialSpec,
                shoveSpec = shoveSpec,
                restCorner = height / 2,
                pressedCorner = pressedCorner,
                enabled = showSides,
                scale = 1f - shrink,
                contentAlpha = sideIconAlpha,
                tint = sideTint,
                group = group,
                appearance = appearance,
                onClick = onLeadingAction,
            ) {
                MediaSymbolIcon(leadingIcon, leadingDescription, GlassMediaControlsDefaults.SideIconSize, colors.sideContentColor)
            }
            MediaButton(
                press = playPress,
                shove = playShove,
                spatialSpec = spatialSpec,
                shoveSpec = shoveSpec,
                restCorner = if (playing) GlassMediaControlsDefaults.PlayingCorner else height / 2,
                pressedCorner = pressedCorner,
                tint = playTint,
                group = group,
                appearance = appearance,
                onClick = { onPlayingChange(!playing) },
            ) {
                Crossfade(
                    targetState = playing,
                    animationSpec = if (reducedMotion) snap() else MaterialTheme.motionScheme.fastEffectsSpec(),
                    label = "mediaPlayCrossfade",
                ) { isPlaying ->
                    MediaSymbolIcon(
                        iconRes = if (isPlaying) R.drawable.ic_pause_fill else R.drawable.ic_play_arrow_fill,
                        contentDescription = if (isPlaying) "Pause" else "Play",
                        size = GlassMediaControlsDefaults.PlayIconSize,
                        tint = playIconColor,
                    )
                }
            }
            MediaButton(
                press = forwardPress,
                shove = forwardShove,
                spatialSpec = spatialSpec,
                shoveSpec = shoveSpec,
                restCorner = height / 2,
                pressedCorner = pressedCorner,
                enabled = showSides,
                scale = 1f - shrink,
                contentAlpha = sideIconAlpha,
                tint = sideTint,
                group = group,
                appearance = appearance,
                onClick = onTrailingAction,
            ) {
                MediaSymbolIcon(trailingIcon, trailingDescription, GlassMediaControlsDefaults.SideIconSize, colors.sideContentColor)
            }
        },
    ) { measurables, constraints ->
        val heightPx = height.roundToPx()
        val spacing = GlassMediaControlsDefaults.Spacing.roundToPx()
        val side = sideWidth.toPx()
        val growth = sidePressGrowth.toPx()
        val playGrowth = playPressGrowth.toPx()

        val r = if (reducedMotion) 0f else replayPress.value.coerceAtLeast(0f)
        val p = if (reducedMotion) 0f else playPress.value.coerceAtLeast(0f)
        val f = if (reducedMotion) 0f else forwardPress.value.coerceAtLeast(0f)
        val rs = if (reducedMotion) 0f else replayShove.value
        val ps = if (reducedMotion) 0f else playShove.value
        val fs = if (reducedMotion) 0f else forwardShove.value
        val playBase = playWidth.toPx()
        val replayWidth = (side + r * growth - ps * playGrowth / 2f).roundToInt().coerceAtLeast(0)
        val forwardWidth = (side + f * growth - ps * playGrowth / 2f).roundToInt().coerceAtLeast(0)
        val measuredPlayWidth = (playBase + p * playGrowth - (rs + fs) * growth).roundToInt().coerceAtLeast(0)
        val leftGap = spacing - ((r - rs) * growth + (p - ps) * playGrowth / 2f).roundToInt()
        val rightGap = spacing - ((f - fs) * growth + (p - ps) * playGrowth / 2f).roundToInt()

        val widths = intArrayOf(replayWidth, measuredPlayWidth, forwardWidth)
        val ownScale = floatArrayOf(PressShape.scale(r), PressShape.scale(p), PressShape.scale(f))
        val tops = IntArray(3)
        val (replay, play, forward) = measurables.mapIndexed { i, measurable ->
            val h = heightPx * ownScale[i]
            tops[i] = ((heightPx - h) / 2f).roundToInt()
            val bottom = ((heightPx + h) / 2f).roundToInt()
            measurable.measure(
                constraints.copy(
                    minWidth = widths[i],
                    maxWidth = widths[i],
                    minHeight = (bottom - tops[i]).coerceAtLeast(0),
                    maxHeight = (bottom - tops[i]).coerceAtLeast(0),
                ),
            )
        }

        val e = expansion.coerceAtLeast(0f)
        val playX = (e * (replay.width + leftGap)).roundToInt()
        val forwardX = playX + play.width - forward.width + (e * (forward.width + rightGap)).roundToInt()
        val totalWidth = maxOf(playX + play.width, forwardX + forward.width).coerceAtLeast(0)
        layout(totalWidth, heightPx) {
            replay.placeRelative(0, tops[0])
            forward.placeRelative(forwardX, tops[2])
            play.placeRelative(playX, tops[1])
        }
    }
}

@Composable
private fun MediaButton(
    press: Animatable<Float, *>,
    shove: Animatable<Float, *>,
    spatialSpec: AnimationSpec<Float>,
    shoveSpec: AnimationSpec<Float>,
    restCorner: Dp,
    pressedCorner: Dp,
    tint: Color,
    group: GlassGroup,
    appearance: GlassAppearance,
    onClick: () -> Unit,
    enabled: Boolean = true,
    scale: Float = 1f,
    contentAlpha: Float = 1f,
    content: @Composable () -> Unit,
) {
    val reducedMotion = LocalGlassConfig.current.reducedMotion
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    PressSpring(interactionSource, press, spatialSpec, shove, shoveSpec, reducedMotion = reducedMotion)

    val corner by animateDpAsState(
        targetValue = if (pressed && !reducedMotion) pressedCorner else restCorner,
        animationSpec = if (reducedMotion) snap() else MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "mediaButtonCorner",
    )

    Box(
        modifier = Modifier
            .adaptiveGlass(
                corners = GlassCorners(corner),
                tint = tint,
                group = group,
                scale = scale,
                appearance = appearance,
            )
            .graphicsLayer { alpha = contentAlpha }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

@Composable
private fun MediaSymbolIcon(
    @DrawableRes iconRes: Int,
    contentDescription: String,
    size: Dp,
    tint: Color,
) {
    Icon(
        painter = painterResource(iconRes),
        contentDescription = contentDescription,
        modifier = Modifier.size(size),
        tint = tint,
    )
}
