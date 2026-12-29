/*
 * Adapted from MaterialGlass (https://github.com/Rahkeen/MaterialGlass)
 * Copyright (c) 2026 Rikin Marfatia — MIT License (see LICENSE-MaterialGlass-MIT.txt)
 */
package app.silvr.glass

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Receiver scope of [GlassScope]. Glass declared with [glass] lifts into an overlay drawn above
 * non-glass content in the scope, refracting everything behind it.
 */
@Stable
sealed interface GlassScope {
    fun Modifier.glass(
        corners: GlassCorners,
        tint: Color = Color.Transparent,
        group: GlassGroup? = null,
        scale: Float = 1f,
        appearance: GlassAppearance? = null,
        mergeRadius: Dp = 0.dp,
    ): Modifier

    fun Modifier.glass(
        cornerRadius: Dp,
        tint: Color = Color.Transparent,
        group: GlassGroup? = null,
        scale: Float = 1f,
        appearance: GlassAppearance? = null,
        mergeRadius: Dp = 0.dp,
    ): Modifier = glass(GlassCorners(cornerRadius), tint, group, scale, appearance, mergeRadius)
}

@Stable
class GlassGroup(mergeRadius: Dp = 24.dp) {
    var mergeRadius: Dp by mutableStateOf(mergeRadius)
}

/**
 * Hosts glass: draws [content] as the backdrop, then renders every [GlassScope.glass] element on
 * top using the active [GlassConfig] tier from [LocalGlassConfig]. Also provides [LocalGlassScope]
 * so nested Silvr components automatically render as optical glass.
 */
@Composable
fun GlassScope(
    modifier: Modifier = Modifier,
    appearance: GlassAppearance = GlassAppearance(),
    config: GlassConfig = LocalGlassConfig.current,
    content: @Composable GlassScope.() -> Unit,
) {
    val scope = remember { GlassScopeImpl() }
    Box(modifier = modifier.then(GlassScopeElement(scope, appearance, config))) {
        CompositionLocalProvider(LocalGlassScope provides scope) {
            scope.content()
        }
    }
}

/**
 * Applies [GlassScope.glass] when a [LocalGlassScope] is present; otherwise renders a matching
 * smoked translucent rounded rect with a specular hairline rim (e.g. in standalone previews or
 * modal sheets outside a [GlassScope]).
 */
@Composable
fun Modifier.adaptiveGlass(
    corners: GlassCorners,
    tint: Color,
    group: GlassGroup? = null,
    scale: Float = 1f,
    appearance: GlassAppearance? = null,
    mergeRadius: Dp = 0.dp,
): Modifier {
    val scope = LocalGlassScope.current
    if (scope != null) {
        return with(scope) {
            glass(
                corners = corners,
                tint = tint,
                group = group,
                scale = scale,
                appearance = appearance,
                mergeRadius = mergeRadius,
            )
        }
    }
    if (scale <= 0.001f) return this
    val shape = RoundedCornerShape(
        topStart = corners.topStart.coerceAtLeast(0.dp),
        topEnd = corners.topEnd.coerceAtLeast(0.dp),
        bottomEnd = corners.bottomEnd.coerceAtLeast(0.dp),
        bottomStart = corners.bottomStart.coerceAtLeast(0.dp),
    )
    val boosted = if (tint.alpha <= 0.01f) tint else tint.copy(alpha = (tint.alpha + 0.14f).coerceIn(0.82f, 0.94f))
    return this
        .clip(shape)
        .background(boosted, shape)
        .border(0.5.dp, Color.White.copy(alpha = 0.16f), shape)
}

@Composable
fun Modifier.adaptiveGlass(
    cornerRadius: Dp,
    tint: Color,
    group: GlassGroup? = null,
    scale: Float = 1f,
    appearance: GlassAppearance? = null,
    mergeRadius: Dp = 0.dp,
): Modifier = adaptiveGlass(GlassCorners(cornerRadius), tint, group, scale, appearance, mergeRadius)

internal class GlassScopeImpl : GlassScope {
    internal val elements = mutableListOf<GlassElementNode>()
    internal var root: GlassScopeNode? = null

    internal fun register(element: GlassElementNode) {
        if (element !in elements) elements += element
        invalidate()
    }

    internal fun unregister(element: GlassElementNode) {
        if (elements.remove(element)) invalidate()
    }

    internal fun invalidate() {
        root?.takeIf { it.isAttached }?.invalidateDraw()
    }

    override fun Modifier.glass(
        corners: GlassCorners,
        tint: Color,
        group: GlassGroup?,
        scale: Float,
        appearance: GlassAppearance?,
        mergeRadius: Dp,
    ): Modifier =
        this then GlassElement(this@GlassScopeImpl, corners, tint, group, scale, appearance, mergeRadius)
}
