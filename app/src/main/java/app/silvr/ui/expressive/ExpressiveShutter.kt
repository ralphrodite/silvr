package app.silvr.ui.expressive

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.toPath
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.graphics.shapes.Morph
import androidx.graphics.shapes.RoundedPolygon
import app.silvr.glass.adaptiveGlass
import app.silvr.ui.LocalHaptics
import app.silvr.ui.Motion
import app.silvr.ui.Silvr
import app.silvr.ui.SilvrColors
import app.silvr.ui.SilvrGlass
import app.silvr.ui.SilvrShape
import app.silvr.ui.SilvrSize
import app.silvr.ui.Space
import app.silvr.ui.Symbol
import app.silvr.ui.rememberReducedMotion

/** What the shutter captures: a still, or a RAW clip. */
enum class CaptureKind { Photo, Video }

/** What the shutter is doing (DESIGN: the shutter tells the truth about capture). */
enum class SilvrShutterState { Ready, Exposing, CountingDown, Recording, Unavailable }

/** The disc's three forms. */
internal enum class DiscForm { Circle, Cookie, Stop }

/** Which colour a part of the shutter takes. */
internal enum class ShutterInk { Cream, Live, Muted }

/** How the shutter looks and reads for one state; pure, so it can be tested. */
internal data class ShutterLook(
    val disc: DiscForm,
    val discScale: Float,
    val ring: ShutterInk,
    val discInk: ShutterInk,
    val recordDot: Boolean,
    val interactive: Boolean,
    val breathes: Boolean,
    val description: String,
    val stateDescription: String?,
    val clickLabel: String,
)

internal fun shutterLook(state: SilvrShutterState, kind: CaptureKind): ShutterLook {
    val idleLabel = if (kind == CaptureKind.Video) "Start recording" else "Take photo"
    return when (state) {
        SilvrShutterState.Ready -> ShutterLook(
            disc = DiscForm.Circle, discScale = 1f, ring = ShutterInk.Cream, discInk = ShutterInk.Cream,
            recordDot = kind == CaptureKind.Video, interactive = true, breathes = false,
            description = idleLabel, stateDescription = null, clickLabel = idleLabel,
        )
        SilvrShutterState.Exposing -> ShutterLook(
            disc = DiscForm.Cookie, discScale = 0.92f, ring = ShutterInk.Live, discInk = ShutterInk.Cream,
            recordDot = false, interactive = false, breathes = true,
            description = "Take photo", stateDescription = "Capturing, hold still", clickLabel = "Take photo",
        )
        SilvrShutterState.CountingDown -> ShutterLook(
            disc = DiscForm.Stop, discScale = 0.5f, ring = ShutterInk.Live, discInk = ShutterInk.Live,
            recordDot = false, interactive = true, breathes = false,
            description = "Cancel self-timer", stateDescription = "Timer running", clickLabel = "Stop timer",
        )
        SilvrShutterState.Recording -> ShutterLook(
            disc = DiscForm.Stop, discScale = 0.5f, ring = ShutterInk.Live, discInk = ShutterInk.Live,
            recordDot = false, interactive = true, breathes = true,
            description = "Stop recording", stateDescription = "Recording", clickLabel = "Stop recording",
        )
        SilvrShutterState.Unavailable -> ShutterLook(
            disc = DiscForm.Circle, discScale = 1f, ring = ShutterInk.Muted, discInk = ShutterInk.Muted,
            recordDot = kind == CaptureKind.Video, interactive = false, breathes = false,
            description = idleLabel, stateDescription = "Unavailable", clickLabel = idleLabel,
        )
    }
}

@Composable
private fun ShutterInk.color(): Color = when (this) {
    ShutterInk.Cream -> Silvr.shutter
    ShutterInk.Live -> SilvrColors.live
    ShutterInk.Muted -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun DiscForm.polygon(): RoundedPolygon = when (this) {
    DiscForm.Circle -> MaterialShapes.Circle
    DiscForm.Cookie -> MaterialShapes.Cookie9Sided
    DiscForm.Stop -> MaterialShapes.Square
}

/**
 * A [Morph] drawn at [progress], stretched to whatever size it's given (MaterialShapes are
 * normalised to a unit square), so one class draws both the morphing disc and the wide seat.
 */
internal class MorphShape(private val morph: Morph, private val progress: Float) : Shape {
    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val path = morph.toPath(progress, Path())
        path.transform(Matrix().apply { scale(size.width, size.height) })
        return Outline.Generic(path)
    }
}

/**
 * The self-timer's countdown numeral over the viewfinder: rounded tabular figures in amber inside
 * an optical-glass circular badge refracting the live viewfinder behind it.
 */
@Composable
fun CountdownBadge(seconds: Int, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier
            .size(SilvrSize.CountdownBadge)
            .adaptiveGlass(
                cornerRadius = SilvrGlass.CornerFull,
                tint = scheme.surfaceContainerHigh.copy(alpha = SilvrGlass.TintAlphaViewfinder),
                appearance = SilvrGlass.LivePanelAppearance,
            )
            .clearAndSetSemantics { contentDescription = "Self-timer, $seconds" },
        contentAlignment = Alignment.Center,
    ) {
        Text(seconds.toString(), color = SilvrColors.live, style = Silvr.tabular.hero)
    }
}

/** 12-sided Material cookie hero emblem for permission and empty-state prompts. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HeroBadge(
    symbol: Symbol,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.primaryContainer,
    contentColor: Color = MaterialTheme.colorScheme.onPrimaryContainer,
) {
    val shape = remember { MorphShape(Morph(MaterialShapes.Cookie12Sided, MaterialShapes.Cookie12Sided), 0f) }
    Box(
        modifier
            .size(SilvrSize.HeroBadge)
            .background(containerColor, shape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(symbol.res),
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(SilvrSize.HeroBadgeIcon),
        )
    }
}

/**
 * The seat's MaterialShape, stretched to the seat's size: Cookie4Sided, chosen on the "Seat
 * candidates" preview (2026-12-01) as the closest to the reference's soft blob.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal val SeatPolygon: RoundedPolygon get() = MaterialShapes.Cookie4Sided

/** The seat under the shutter: a MaterialShape stretched wide with a subtle specular hairline rim. */
@Composable
fun ShutterSeat(modifier: Modifier = Modifier, polygon: RoundedPolygon = SeatPolygon) {
    val shape = remember(polygon) { MorphShape(Morph(polygon, polygon), 0f) }
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier
            .size(SilvrSize.SeatWidth, SilvrSize.SeatHeight)
            .background(scheme.surfaceContainer, shape)
            .border(Space.Hairline, scheme.onSurface.copy(alpha = SilvrGlass.SpecularRimAlpha), shape),
    )
}

/**
 * Silvr's shutter: an optical-glass backed cream ring and morphing disc. The disc presses in on
 * touch, blooms into a 9-sided cookie while an HDR or Night burst exposes ("hold still"), and
 * becomes an amber stop square while a clip records or the self-timer counts down. Drawn via
 * `drawWithCache` with a pre-allocated [Path] and [Matrix] for zero per-frame morph allocations.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SilvrShutter(
    state: SilvrShutterState,
    onPress: () -> Unit,
    modifier: Modifier = Modifier,
    kind: CaptureKind = CaptureKind.Photo,
) {
    val look = shutterLook(state, kind)
    val reducedMotion = rememberReducedMotion()
    val haptics = LocalHaptics.current
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val motion = MaterialTheme.motionScheme

    var away by remember { mutableStateOf(DiscForm.Cookie) }
    val activeAway = if (look.disc != DiscForm.Circle) look.disc else away
    LaunchedEffect(look.disc) { if (look.disc != DiscForm.Circle) away = look.disc }
    val morph = remember(activeAway) { Morph(DiscForm.Circle.polygon(), activeAway.polygon()) }
    val morphPath = remember { Path() }
    val morphMatrix = remember { Matrix() }
    val progress by animateFloatAsState(
        targetValue = if (look.disc == DiscForm.Circle) 0f else 1f,
        animationSpec = if (reducedMotion) snap() else motion.defaultSpatialSpec(),
        label = "shutterMorph",
    )
    val colorSpec = if (reducedMotion) snap<Color>() else motion.fastEffectsSpec()
    val ringColor by animateColorAsState(
        targetValue = look.ring.color(),
        animationSpec = colorSpec,
        label = "shutterRingColor",
    )
    val discColor by animateColorAsState(
        targetValue = look.discInk.color(),
        animationSpec = colorSpec,
        label = "shutterDiscColor",
    )
    val scale by animateFloatAsState(
        targetValue = look.discScale * if (pressed && look.interactive) 0.86f else 1f,
        animationSpec = if (reducedMotion) snap() else motion.fastSpatialSpec(),
        label = "shutterScale",
    )
    val breath = if (look.breathes && !reducedMotion) {
        val transition = rememberInfiniteTransition(label = "shutterBreath")
        val alpha by transition.animateFloat(
            initialValue = 1f,
            targetValue = 0.4f,
            animationSpec = infiniteRepeatable(tween(Motion.PulseMs * 2), RepeatMode.Reverse),
            label = "shutterBreathAlpha",
        )
        alpha
    } else {
        1f
    }

    Box(
        modifier
            .size(SilvrSize.Shutter)
            .clip(SilvrShape.Full)
            .border(SilvrSize.ShutterRing, ringColor.copy(alpha = breath), SilvrShape.Full)
            .semantics(mergeDescendants = true) {
                contentDescription = look.description
                look.stateDescription?.let { stateDescription = it }
            }
            .clickable(
                interactionSource = source,
                indication = null,
                enabled = look.interactive,
                role = Role.Button,
                onClickLabel = look.clickLabel,
            ) {
                haptics?.click()
                onPress()
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(SilvrSize.ShutterDisc)
                .graphicsLayer { scaleX = scale; scaleY = scale }
                .drawWithCache {
                    onDrawBehind {
                        morphPath.rewind()
                        morph.toPath(progress, morphPath)
                        morphMatrix.reset()
                        morphMatrix.scale(size.width, size.height)
                        morphPath.transform(morphMatrix)
                        drawPath(morphPath, color = discColor)
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            if (look.recordDot) {
                Box(
                    Modifier
                        .size(SilvrSize.Icon)
                        .background(SilvrColors.live, SilvrShape.Full),
                )
            }
        }
    }
}
