package app.silvr.ui.expressive

import android.graphics.Bitmap
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import app.silvr.ui.Silvr
import app.silvr.ui.SilvrColors
import app.silvr.ui.SilvrShape
import app.silvr.ui.SilvrSize
import app.silvr.ui.Space
import app.silvr.ui.LocalHaptics
import app.silvr.ui.Symbol
import app.silvr.ui.formatDevelopCount
import app.silvr.ui.formatEv
import app.silvr.ui.rememberReducedMotion
import kotlin.math.ceil
import kotlin.math.floor

/**
 * A button floating over the viewfinder (flash, settings): a 44 dp squircle (inside a 48 dp
 * minimum touch target) in the dynamic overlay colour with M3E press shape morph. [active]
 * animates into the live container.
 */
@Composable
fun OverlayIconButton(
    symbol: Symbol,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    active: Boolean = false,
) {
    val haptics = LocalHaptics.current
    val reducedMotion = rememberReducedMotion()
    val colorSpec = if (reducedMotion) snap<Color>() else MaterialTheme.motionScheme.fastEffectsSpec()
    val container by animateColorAsState(
        targetValue = if (active) SilvrColors.liveContainer else Silvr.overlay,
        animationSpec = colorSpec,
        label = "overlayBtnBg",
    )
    val content by animateColorAsState(
        targetValue = if (active) SilvrColors.onLiveContainer else MaterialTheme.colorScheme.onSurface,
        animationSpec = colorSpec,
        label = "overlayBtnFg",
    )
    FilledTonalIconButton(
        onClick = {
            haptics?.tick()
            onClick()
        },
        modifier = modifier
            .size(SilvrSize.OverlayButton)
            .semantics { contentDescription = description },
        enabled = enabled,
        shapes = IconButtonDefaults.shapes(
            shape = SilvrShape.LargeIncreased,
            pressedShape = if (reducedMotion) SilvrShape.LargeIncreased else SilvrShape.Medium,
        ),
        colors = IconButtonDefaults.filledTonalIconButtonColors(
            containerColor = container,
            contentColor = content,
            disabledContainerColor = Silvr.overlay,
            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
        ),
    ) {
        Icon(painterResource(symbol.res), contentDescription = null, modifier = Modifier.size(SilvrSize.Icon))
    }
}

/** A round 64 dp button on the deck (flip camera) with M3E round-to-squircle press morph. */
@Composable
fun RoundIconButton(
    symbol: Symbol,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val haptics = LocalHaptics.current
    val reducedMotion = rememberReducedMotion()
    FilledTonalIconButton(
        onClick = {
            haptics?.tick()
            onClick()
        },
        modifier = modifier
            .size(SilvrSize.RoundButton)
            .semantics { contentDescription = description },
        enabled = enabled,
        shapes = IconButtonDefaults.shapes(
            shape = SilvrShape.Full,
            pressedShape = if (reducedMotion) SilvrShape.Full else SilvrShape.Large,
        ),
        colors = IconButtonDefaults.filledTonalIconButtonColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Icon(painterResource(symbol.res), contentDescription = null, modifier = Modifier.size(SilvrSize.Icon))
    }
}

/**
 * The last shot, in a round button. While shots or clips develop, a wavy ring in the live colour
 * runs around it and a badge counts them (Honest state: how many are still developing is visible).
 * [progress] is the current develop's fraction, or null when it isn't known.
 */
@Composable
fun LastShotButton(
    bitmap: Bitmap?,
    developing: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    progress: Float? = null,
    onPositioned: (Rect) -> Unit = {},
) {
    val image = remember(bitmap) { bitmap?.asImageBitmap() }
    val strokePx = with(LocalDensity.current) { SilvrSize.ProgressStroke.toPx() }
    val stroke = remember(strokePx) { Stroke(width = strokePx) }
    Box(
        modifier
            .size(SilvrSize.RoundButton)
            .semantics(mergeDescendants = true) {
                contentDescription = "Last shot. Open the roll"
                if (developing > 0) stateDescription = if (developing == 1) "1 developing" else "$developing developing"
            }
            .clickable(role = Role.Button, onClickLabel = "Open the roll", onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerHigh, SilvrShape.Full))
        if (developing > 0) {
            if (progress != null) {
                CircularWavyProgressIndicator(
                    progress = { progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxSize(),
                    color = SilvrColors.live,
                    trackColor = SilvrColors.liveContainer,
                    stroke = stroke,
                    trackStroke = stroke,
                )
            } else {
                CircularWavyProgressIndicator(
                    modifier = Modifier.fillMaxSize(),
                    color = SilvrColors.live,
                    trackColor = SilvrColors.liveContainer,
                    stroke = stroke,
                    trackStroke = stroke,
                )
            }
        }
        Box(
            Modifier
                .size(SilvrSize.LastShotPhoto)
                .clip(SilvrShape.Medium)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .onGloballyPositioned { onPositioned(it.boundsInRoot()) },
        ) {
            if (image != null) {
                Image(image, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            }
        }
        if (developing > 0) {
            Text(
                formatDevelopCount(developing),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = Space.x1, y = -Space.x1)
                    .defaultMinSize(minWidth = SilvrSize.Badge, minHeight = SilvrSize.Badge)
                    .background(SilvrColors.live, SilvrShape.Full)
                    .padding(horizontal = Space.x1),
                color = SilvrColors.onLive,
                style = Silvr.tabular.small,
            )
        }
    }
}

/**
 * The capture-mode pill over the viewfinder ("HDR", or "24 fps · Standard" in video), with a
 * chevron; it opens the controls sheet. Smoothly animates width and container colour on fallback
 * ([warning]) and slow-shutter [caution].
 */
@Composable
fun ModePill(
    label: String,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    warning: Boolean = false,
    caution: String? = null,
) {
    val haptics = LocalHaptics.current
    val reducedMotion = rememberReducedMotion()
    val colorSpec = if (reducedMotion) snap<Color>() else MaterialTheme.motionScheme.fastEffectsSpec()
    val sizeSpec = if (reducedMotion) snap<IntSize>() else MaterialTheme.motionScheme.fastSpatialSpec()
    val container by animateColorAsState(
        targetValue = if (warning) SilvrColors.liveContainer else Silvr.overlay,
        animationSpec = colorSpec,
        label = "modePillBg",
    )
    val content by animateColorAsState(
        targetValue = if (warning) SilvrColors.onLiveContainer else MaterialTheme.colorScheme.onSurface,
        animationSpec = colorSpec,
        label = "modePillFg",
    )
    Surface(
        onClick = {
            haptics?.tick()
            onClick()
        },
        modifier = modifier
            .heightIn(min = SilvrSize.TouchTarget)
            .animateContentSize(animationSpec = sizeSpec)
            .semantics { contentDescription = description },
        shape = SilvrShape.Full,
        color = container,
        contentColor = content,
    ) {
        Row(
            Modifier.padding(start = Space.x4, end = Space.x3),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.x1),
        ) {
            Text(
                label,
                modifier = Modifier.weight(1f, fill = false),
                style = Silvr.tabular.small,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (caution != null) {
                Text(
                    "· $caution",
                    style = Silvr.tabular.small,
                    color = if (warning) SilvrColors.onLiveContainer else SilvrColors.live,
                    maxLines = 1,
                )
            }
            Icon(painterResource(Symbol.ChevronUp.res), contentDescription = null, modifier = Modifier.size(SilvrSize.IconSmall))
        }
    }
}

/**
 * A short status pill over the viewfinder ("Hold still · HDR", the recording timecode). [announce]
 * makes TalkBack read it when it appears or changes.
 */
/** Semantic tone for [StatusPill]: neutral overlay, dynamic film accent, amber caution, or error. */
enum class StatusTone { Neutral, Accent, Caution, Error }

/**
 * Floating status pill for transient states ("Hold still · HDR", "Auto editing", "Camera original",
 * "EV +0.7", "Saved"): full pill with tabular figures, coloured by [tone].
 */
@Composable
fun StatusPill(
    text: String,
    modifier: Modifier = Modifier,
    symbol: Symbol? = null,
    tone: StatusTone = StatusTone.Caution,
    announce: Boolean = false,
) {
    val reducedMotion = rememberReducedMotion()
    val scheme = MaterialTheme.colorScheme
    val colorSpec = if (reducedMotion) snap<Color>() else MaterialTheme.motionScheme.fastEffectsSpec()
    val sizeSpec = if (reducedMotion) snap<IntSize>() else MaterialTheme.motionScheme.fastSpatialSpec()
    val targetContainer = when (tone) {
        StatusTone.Neutral -> Silvr.overlay
        StatusTone.Accent -> scheme.primaryContainer
        StatusTone.Caution -> SilvrColors.liveContainer
        StatusTone.Error -> SilvrColors.errorContainer
    }
    val targetContent = when (tone) {
        StatusTone.Neutral -> scheme.onSurface
        StatusTone.Accent -> scheme.onPrimaryContainer
        StatusTone.Caution -> SilvrColors.onLiveContainer
        StatusTone.Error -> SilvrColors.onErrorContainer
    }
    val container by animateColorAsState(
        targetValue = targetContainer,
        animationSpec = colorSpec,
        label = "statusPillBg",
    )
    val content by animateColorAsState(
        targetValue = targetContent,
        animationSpec = colorSpec,
        label = "statusPillFg",
    )
    Surface(
        modifier = modifier
            .heightIn(min = SilvrSize.ButtonHeightSmall)
            .animateContentSize(animationSpec = sizeSpec)
            .semantics { if (announce) liveRegion = LiveRegionMode.Polite },
        shape = SilvrShape.Full,
        color = container,
        contentColor = content,
    ) {
        Row(
            Modifier.padding(horizontal = Space.x4),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.x2),
        ) {
            if (symbol != null) {
                Icon(painterResource(symbol.res), contentDescription = null, modifier = Modifier.size(SilvrSize.IconSmall))
            }
            Text(text, style = Silvr.tabular.small, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * Photo | Video, under the shutter (the user's reference, confirmed 2026-12-01): two toggle buttons
 * in one track, the selected one filled in the film tint with a filled icon. [videoEnabled] false
 * shows the Video half greyed out (until video capture exists). Disabled (during a burst), the
 * selected half keeps its fill, dimmed, so the switch still says which mode is running.
 */
private const val DIMMED_FILL = 0.5f
private const val DISABLED_CONTENT = 0.38f

@Composable
fun CaptureSwitch(
    kind: CaptureKind,
    onKind: (CaptureKind) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    videoEnabled: Boolean = true,
) {
    val haptics = LocalHaptics.current
    val surfaceContainer = MaterialTheme.colorScheme.surfaceContainer
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        modifier = modifier.selectableGroup(),
        shape = SilvrShape.Full,
        color = surfaceContainer,
    ) {
        Row(
            Modifier.padding(Space.x1),
            horizontalArrangement = Arrangement.spacedBy(Space.Hairline),
        ) {
            listOf(CaptureKind.Photo to Symbol.PhotoCamera, CaptureKind.Video to Symbol.Videocam).forEach { (k, symbol) ->
                val on = k == kind
                ToggleButton(
                    checked = on,
                    onCheckedChange = {
                        if (!on) {
                            haptics?.selection()
                            onKind(k)
                        }
                    },
                    modifier = Modifier
                        .height(SilvrSize.ButtonHeightSmall)
                        .semantics {
                            contentDescription = when {
                                k == CaptureKind.Photo -> "Photo"
                                videoEnabled -> "Video"
                                else -> "Video, not available yet"
                            }
                        },
                    enabled = enabled && (k == CaptureKind.Photo || videoEnabled),
                    colors = ToggleButtonDefaults.colors(
                        containerColor = surfaceContainer,
                        contentColor = onSurfaceVariant,
                        disabledContainerColor = if (on) {
                            MaterialTheme.colorScheme.primary.copy(alpha = DIMMED_FILL).compositeOver(surfaceContainer)
                        } else {
                            surfaceContainer
                        },
                        disabledContentColor = if (on) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            onSurfaceVariant.copy(alpha = DISABLED_CONTENT)
                        },
                        checkedContainerColor = MaterialTheme.colorScheme.primary,
                        checkedContentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                ) {
                    Icon(
                        painterResource(if (on) symbol.filled else symbol.res),
                        contentDescription = null,
                        modifier = Modifier.size(SilvrSize.IconSmall),
                    )
                }
            }
        }
    }
}

/** Zoom stops at the bottom of the viewfinder (".6", "1×", "2"); the active stop smoothly fills. */
@Composable
fun ZoomStops(
    labels: List<String>,
    active: Int,
    onStop: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHaptics.current
    val reducedMotion = rememberReducedMotion()
    val colorSpec = if (reducedMotion) snap<Color>() else MaterialTheme.motionScheme.fastEffectsSpec()
    val sizeSpec = if (reducedMotion) snap<IntSize>() else MaterialTheme.motionScheme.fastSpatialSpec()
    val overlay = Silvr.overlay
    val primary = MaterialTheme.colorScheme.primary
    val onPrimary = MaterialTheme.colorScheme.onPrimary
    val onSurface = MaterialTheme.colorScheme.onSurface
    Surface(
        modifier = modifier
            .selectableGroup()
            .animateContentSize(animationSpec = sizeSpec),
        shape = SilvrShape.Full,
        color = overlay,
    ) {
        Row(Modifier.padding(Space.x1), horizontalArrangement = Arrangement.spacedBy(Space.x1)) {
            labels.forEachIndexed { index, label ->
                val on = index == active
                val fill by animateColorAsState(
                    targetValue = if (on) primary else primary.copy(alpha = 0f),
                    animationSpec = colorSpec,
                    label = "zoomStopFill$index",
                )
                val ink by animateColorAsState(
                    targetValue = if (on) onPrimary else onSurface,
                    animationSpec = colorSpec,
                    label = "zoomStopInk$index",
                )
                Box(
                    Modifier
                        .size(SilvrSize.ZoomStop)
                        .clip(SilvrShape.Full)
                        .background(fill)
                        .selectable(selected = on, role = Role.RadioButton, onClick = {
                            haptics?.selection()
                            onStop(index)
                        })
                        .semantics { contentDescription = "Zoom $label" },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label, color = ink, style = Silvr.tabular.small)
                }
            }
        }
    }
}

/**
 * The exposure scale at the viewfinder's edge while dragging for exposure: the whole stops of
 * [min]..[max] with [max] at the top (dragging up brightens) and 0 drawn longer, a bar at [ev] in
 * amber once it's shifted, and the value above in tabular figures. Visual only: the viewfinder's
 * accessibility actions step exposure for TalkBack.
 */
@Composable
fun ExposureScale(ev: Float, min: Float, max: Float, modifier: Modifier = Modifier) {
    val shifted = kotlin.math.abs(ev) > 0.01f
    val onSurface = MaterialTheme.colorScheme.onSurface
    val marker = if (shifted) SilvrColors.live else onSurface
    val tick = MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        modifier = modifier.clearAndSetSemantics {},
        shape = SilvrShape.Full,
        color = Silvr.overlay,
        contentColor = onSurface,
    ) {
        Column(
            Modifier.padding(horizontal = Space.x2, vertical = Space.x3),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Space.x3),
        ) {
            Text(formatEv(ev), style = Silvr.tabular.small, color = marker, maxLines = 1)
            Canvas(Modifier.size(SilvrSize.ExposureScaleWidth, SilvrSize.ExposureScaleHeight)) {
                if (max <= min) return@Canvas
                val stroke = SilvrSize.ScaleStroke.toPx()
                fun yOf(v: Float): Float = (max - v) / (max - min) * size.height
                for (stop in ceil(min).toInt()..floor(max).toInt()) {
                    val length = if (stop == 0) size.width else size.width / 2f
                    val y = yOf(stop.toFloat())
                    drawLine(
                        color = tick,
                        start = Offset((size.width - length) / 2f, y),
                        end = Offset((size.width + length) / 2f, y),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                    )
                }
                val y = yOf(ev.coerceIn(min, max))
                drawRoundRect(
                    color = marker,
                    topLeft = Offset(0f, y - stroke),
                    size = Size(size.width, stroke * 2f),
                    cornerRadius = CornerRadius(stroke),
                )
            }
        }
    }
}
