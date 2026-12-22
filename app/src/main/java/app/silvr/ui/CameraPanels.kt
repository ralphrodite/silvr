package app.silvr.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.IntOffset
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

// Overlays drawn over the live viewfinder: the thirds grid and the level line.

internal fun Modifier.placeAt(x: Float, y: Float): Modifier =
    offset { IntOffset(x.roundToInt(), y.roundToInt()) }

/** Rule-of-thirds lines over the viewfinder. */
@Composable
internal fun ThirdsGrid() {
    val lineColor = Color.White.copy(alpha = 0.22f)
    Canvas(Modifier.fillMaxSize()) {
        val stroke = Space.StateStroke.toPx()
        for (i in 1..2) {
            val x = size.width * i / 3f
            val y = size.height * i / 3f
            drawLine(lineColor, Offset(x, 0f), Offset(x, size.height), stroke)
            drawLine(lineColor, Offset(0f, y), Offset(size.width, y), stroke)
        }
    }
}

/** Outer horizon ticks that tilt with the phone and turn orange when level, keeping faces clear. */
@Composable
internal fun LevelLine(tiltFlow: StateFlow<Float?>) {
    val angle by tiltFlow.collectAsState()
    val target = angle ?: return
    val reducedMotion = rememberReducedMotion()
    val spec = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.fastSpatialSpec()
    val animatedState = animateFloatAsState(target, spec, label = "tilt")
    val levelColor = SilvrColors.live
    val tiltedColor = Color.White.copy(alpha = 0.78f)
    val haloColor = SilvrColors.scrim
    Canvas(Modifier.fillMaxSize()) {
        val animated = animatedState.value
        val level = abs(animated) <= 1f
        val color = if (level) levelColor else tiltedColor
        val cx = size.width / 2f
        val cy = size.height / 2f
        val inner = Space.x12.toPx()
        val outer = Space.x16.toPx()
        val rad = Math.toRadians(animated.toDouble())
        val ux = cos(rad).toFloat()
        val uy = sin(rad).toFloat()
        val stroke = Space.StateStroke.toPx() * 2
        val haloStroke = stroke + Space.StateStroke.toPx() * 2
        for (dir in listOf(-1f, 1f)) {
            val start = Offset(cx + dir * ux * inner, cy + dir * uy * inner)
            val end = Offset(cx + dir * ux * outer, cy + dir * uy * outer)
            drawLine(haloColor, start, end, strokeWidth = haloStroke, cap = StrokeCap.Round)
            drawLine(color, start, end, strokeWidth = stroke, cap = StrokeCap.Round)
        }
    }
}
