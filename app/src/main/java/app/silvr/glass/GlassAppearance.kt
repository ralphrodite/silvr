/*
 * Adapted from MaterialGlass (https://github.com/Rahkeen/MaterialGlass)
 * Copyright (c) 2026 Rikin Marfatia — MIT License (see LICENSE-MaterialGlass-MIT.txt)
 */
package app.silvr.glass

import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp

/**
 * Optical appearance parameters for glass surfaces: beveled edge width, height extrusion,
 * refraction bending strength, RGB chromatic aberration (in px at full refraction), and backdrop
 * blur radius (`0.dp` = sharp, `1.dp` over live camera/video, `2.dp` over still photos/grids).
 */
@Immutable
data class GlassAppearance(
    val bevelWidth: Dp = 20.dp,
    val extrusion: Dp = 6.dp,
    val strength: Float = 100f,
    val aberration: Float = 32f,
    val blurRadius: Dp = 2.dp,
)

/**
 * Glass heights and their eye-tuned bevel and extrusion anchors (about a fifth of the height in
 * bevel): ExtraSmall (32 dp), Small (40 dp), Medium (56 dp), and Large (96 dp).
 */
private val SizedAnchors = listOf(
    Triple(32.dp, 6.dp, 2.5.dp),
    Triple(40.dp, 8.dp, 3.dp),
    Triple(56.dp, 12.dp, 4.dp),
    Triple(96.dp, 20.dp, 6.dp),
)

/**
 * Returns this appearance with bevel and extrusion proportioned for a glass piece [height] tall.
 * Interpolates between [SizedAnchors] and extends the 56-96 dp slope above 96 dp (clamped below 32 dp).
 */
fun GlassAppearance.sizedFor(height: Dp): GlassAppearance {
    val anchors = SizedAnchors
    val (lo, hi) = when {
        height <= anchors.first().first -> return copy(
            bevelWidth = anchors.first().second,
            extrusion = anchors.first().third,
        )
        height >= anchors.last().first -> anchors[anchors.size - 2] to anchors.last()
        else -> anchors.zipWithNext().first { (_, b) -> height <= b.first }
    }
    val t = (height - lo.first) / (hi.first - lo.first)
    return copy(
        bevelWidth = lerp(lo.second, hi.second, t),
        extrusion = lerp(lo.third, hi.third, t),
    )
}
