/*
 * Adapted from MaterialGlass (https://github.com/Rahkeen/MaterialGlass)
 * Copyright (c) 2026 Rikin Marfatia — MIT License (see LICENSE-MaterialGlass-MIT.txt)
 */
package app.silvr.glass

import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.lerp

/**
 * Per-corner radii of a glass rounded rect, RTL-aware like `RoundedCornerShape`.
 * Values past half the shortest side clamp to a stadium capsule.
 */
@Immutable
data class GlassCorners(
    val topStart: Dp,
    val topEnd: Dp,
    val bottomEnd: Dp,
    val bottomStart: Dp,
) {
    constructor(all: Dp) : this(all, all, all, all)
}

internal data class GlassCornerRadii(
    val topLeft: Float,
    val topRight: Float,
    val bottomRight: Float,
    val bottomLeft: Float,
) {
    operator fun times(scale: Float) = GlassCornerRadii(
        topLeft * scale,
        topRight * scale,
        bottomRight * scale,
        bottomLeft * scale,
    )
}

internal fun GlassCorners.resolve(layoutDirection: LayoutDirection, toPx: (Dp) -> Float): GlassCornerRadii {
    val ltr = layoutDirection == LayoutDirection.Ltr
    return GlassCornerRadii(
        topLeft = toPx(if (ltr) topStart else topEnd),
        topRight = toPx(if (ltr) topEnd else topStart),
        bottomRight = toPx(if (ltr) bottomEnd else bottomStart),
        bottomLeft = toPx(if (ltr) bottomStart else bottomEnd),
    )
}

fun GlassCorners.lerpTo(other: GlassCorners, t: Float) = GlassCorners(
    topStart = lerp(topStart, other.topStart, t),
    topEnd = lerp(topEnd, other.topEnd, t),
    bottomEnd = lerp(bottomEnd, other.bottomEnd, t),
    bottomStart = lerp(bottomStart, other.bottomStart, t),
)
