/*
 * Adapted from MaterialGlass (https://github.com/Rahkeen/MaterialGlass)
 * Copyright (c) 2026 Rikin Marfatia — MIT License (see LICENSE-MaterialGlass-MIT.txt)
 * Modified for Silvr: honors reducedMotion to avoid press scale bounce under Remove Animations.
 */
package app.silvr.glass

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.launch

internal const val PressReleaseThreshold = 0.75f

@Composable
internal fun PressSpring(
    interactionSource: MutableInteractionSource,
    press: Animatable<Float, *>,
    spatialSpec: AnimationSpec<Float>,
    shove: Animatable<Float, *>? = null,
    shoveSpec: AnimationSpec<Float> = spatialSpec,
    reducedMotion: Boolean = LocalGlassConfig.current.reducedMotion,
) {
    LaunchedEffect(interactionSource, press, reducedMotion) {
        if (reducedMotion) {
            press.snapTo(0f)
            shove?.snapTo(0f)
            return@LaunchedEffect
        }
        interactionSource.interactions
            .scan(emptySet<PressInteraction.Press>()) { presses, interaction ->
                when (interaction) {
                    is PressInteraction.Press -> presses + interaction
                    is PressInteraction.Release -> presses - interaction.press
                    is PressInteraction.Cancel -> presses - interaction.press
                    else -> presses
                }
            }
            .map { it.isNotEmpty() }
            .distinctUntilChanged()
            .collectLatest { isPressed ->
                if (isPressed) {
                    launch { press.animateTo(1f, spatialSpec) }
                    if (shove != null) launch { shove.animateTo(1f, shoveSpec) }
                } else {
                    snapshotFlow { press.value }.first { it > PressReleaseThreshold }
                    if (shove != null) launch { shove.animateTo(0f, shoveSpec) }
                    press.animateTo(0f, spatialSpec)
                }
            }
    }
}
