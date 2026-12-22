package app.silvr.ui.expressive

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import app.silvr.ui.Silvr
import app.silvr.ui.SilvrColors
import app.silvr.ui.LocalHaptics
import app.silvr.ui.Space
import app.silvr.ui.formatEv
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Whether the slider tick at [fraction] of the track shows: every tick of [steps] when [tickEvery]
 * is 0, else only those within half a step of a multiple of [tickEvery].
 */
internal fun showsTick(fraction: Float, range: ClosedFloatingPointRange<Float>, steps: Int, tickEvery: Float): Boolean {
    if (tickEvery <= 0f || steps <= 0) return true
    val span = range.endInclusive - range.start
    val value = range.start + fraction * span
    val nearest = (value / tickEvery).roundToInt() * tickEvery
    return abs(value - nearest) <= span / (steps + 1) / 2f
}

/** Whether moving from [from] to [to] crosses (or lands on) [detent]: a haptic tick there. */
internal fun crossesDetent(from: Float, to: Float, detent: Float): Boolean =
    from != to && (from - detent) * (to - detent) <= 0f

/** Snaps [value] to the nearest step of [step] from [range]'s start, clamped to [range]. */
internal fun snapToStep(value: Float, step: Float, range: ClosedFloatingPointRange<Float>): Float {
    if (step <= 0f) return value.coerceIn(range)
    val steps = ((value - range.start) / step).roundToInt()
    return (range.start + steps * step).coerceIn(range)
}

/**
 * Whether [default] lies strictly inside [range] and off its geometric midpoint, so a raw linear
 * `CenteredTrack` (anchored at 0.5) would draw a misleading active fill bar when the slider sits at
 * [default] (e.g. Temperature 2000..12000 K default 5500 K, Tint 0.5..2.0 default 1.0, Halation
 * 0..3 default 1.0).
 */
internal fun isAsymmetricCentered(range: ClosedFloatingPointRange<Float>, default: Float): Boolean {
    if (default <= range.start || default >= range.endInclusive) return false
    val span = range.endInclusive - range.start
    if (span <= 0f) return false
    val fraction = (default - range.start) / span
    return abs(fraction - 0.5f) > 0.005f
}

/**
 * Maps a domain [value] in [range] to slider track space `0f..1f` so [default] lands at exact
 * `0.5f` when [default] sits strictly inside [range] (piecewise-linear two-segment mapping).
 */
internal fun valueToCenteredFraction(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    default: Float,
): Float {
    val clamped = value.coerceIn(range)
    if (default <= range.start || default >= range.endInclusive) {
        val span = range.endInclusive - range.start
        return if (span > 0f) ((clamped - range.start) / span).coerceIn(0f, 1f) else 0f
    }
    return if (clamped <= default) {
        0.5f * ((clamped - range.start) / (default - range.start)).coerceIn(0f, 1f)
    } else {
        0.5f + 0.5f * ((clamped - default) / (range.endInclusive - default)).coerceIn(0f, 1f)
    }
}

/** Inverse of [valueToCenteredFraction]: maps `0f..1f` track [fraction] back to [range]. */
internal fun centeredFractionToValue(
    fraction: Float,
    range: ClosedFloatingPointRange<Float>,
    default: Float,
): Float {
    val f = fraction.coerceIn(0f, 1f)
    if (default <= range.start || default >= range.endInclusive) {
        return range.start + f * (range.endInclusive - range.start)
    }
    return if (f <= 0.5f) {
        range.start + (f / 0.5f) * (default - range.start)
    } else {
        default + ((f - 0.5f) / 0.5f) * (range.endInclusive - default)
    }
}

/**
 * Silvr's slider (replaces `PrecisionRulerSlider`): an M3 Expressive slider with a tall track and a
 * handle bar, centred on [default] when the range spans it (Exposure, Temperature, Tint, Halation),
 * mapping asymmetric ranges piecewise-linearly so [default] sits dead-centre with zero active fill,
 * with stop ticks for [steps] (only those on multiples of [tickEvery] when set), a haptic detent at
 * [default], and the value read out to TalkBack as [valueText].
 */
@Composable
fun SilvrSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    range: ClosedFloatingPointRange<Float>,
    description: String,
    valueText: String,
    modifier: Modifier = Modifier,
    default: Float = range.start,
    steps: Int = 0,
    enabled: Boolean = true,
    onValueChangeFinished: (() -> Unit)? = null,
    tickEvery: Float = 0f,
) {
    val haptics = LocalHaptics.current
    val centred = range.start < default && default < range.endInclusive
    val asymmetric = isAsymmetricCentered(range, default)
    val trackRange = if (asymmetric) 0f..1f else range
    val trackSteps = if (asymmetric) 0 else steps
    fun toTrack(domain: Float): Float =
        if (asymmetric) valueToCenteredFraction(domain, range, default) else domain.coerceIn(range)
    fun toDomain(track: Float): Float =
        if (asymmetric) centeredFractionToValue(track, range, default) else track.coerceIn(range)

    key(asymmetric, range, default, trackSteps) {
        val state = rememberSliderState(
            value = toTrack(value),
            steps = trackSteps,
            trackRange = trackRange,
        )
        var last by remember { mutableFloatStateOf(value) }
        val change by rememberUpdatedState(onValueChange)
        val targetTrack = toTrack(value)
        LaunchedEffect(targetTrack) {
            if (abs(state.value - targetTrack) > 1e-3f) state.value = targetTrack
            last = value
        }
        val colors = SliderDefaults.colors(
            thumbColor = MaterialTheme.colorScheme.primary,
            activeTrackColor = MaterialTheme.colorScheme.primary,
            activeTickColor = MaterialTheme.colorScheme.onPrimary,
            inactiveTrackColor = MaterialTheme.colorScheme.secondaryContainer,
            inactiveTickColor = MaterialTheme.colorScheme.onSecondaryContainer,
        )
        Slider(
            state = state,
            onValueChange = { nextTrack ->
                state.value = nextTrack
                val nextDomain = toDomain(nextTrack)
                if (crossesDetent(last, nextDomain, default)) haptics?.tick()
                last = nextDomain
                change(nextDomain)
            },
            modifier = modifier
                .fillMaxWidth()
                .semantics {
                    contentDescription = description
                    stateDescription = valueText
                },
            enabled = enabled,
            onValueChangeFinished = onValueChangeFinished,
            colors = colors,
            track = { sliderState ->
                val drawTick: DrawScope.(Offset, Color) -> Unit = { offset, color ->
                    if (!asymmetric && size.width > 0f && showsTick(offset.x / size.width, range, steps, tickEvery)) {
                        drawCircle(color = color, center = offset, radius = SliderDefaults.TickSize.toPx() / 2f)
                    }
                }
                if (centred) {
                    SliderDefaults.CenteredTrack(sliderState = sliderState, colors = colors, enabled = enabled, drawTick = drawTick)
                } else {
                    SliderDefaults.Track(sliderState = sliderState, colors = colors, enabled = enabled, drawTick = drawTick)
                }
            },
        )
    }
}

/**
 * Exposure in the camera controls sheet, first and frameless on the sheet's margin: the title, the
 * value in tabular figures (amber once shifted), Reset, and a centred slider that snaps to the
 * camera's third stops with ticks at whole stops only. The viewfinder's drag sets it too.
 */
@Composable
fun ExposureControl(
    ev: Float,
    min: Float,
    max: Float,
    step: Float,
    onEv: (Float) -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val range = min..max
    val stepCount = if (step > 0f) (((max - min) / step).roundToInt() - 1).coerceAtLeast(0) else 0
    val shifted = abs(ev) > 0.01f
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.Zero)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Exposure",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Text(
                "${formatEv(ev)} EV",
                style = Silvr.tabular.medium,
                color = if (shifted) SilvrColors.live else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(
                onClick = onReset,
                enabled = shifted,
                contentPadding = PaddingValues(start = Space.x3, end = Space.Zero),
            ) {
                Text("Reset", style = MaterialTheme.typography.labelLarge)
            }
        }
        SilvrSlider(
            value = ev,
            onValueChange = { onEv(snapToStep(it, step, range)) },
            range = range,
            description = "Exposure",
            valueText = "${formatEv(ev)} EV",
            default = 0f,
            steps = stepCount,
            tickEvery = 1f,
        )
    }
}
