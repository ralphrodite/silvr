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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import app.silvr.glass.GlassButtonGroup
import app.silvr.glass.GlassButtonGroupDefaults
import app.silvr.glass.GlassButtonSize
import app.silvr.glass.GlassIconButton
import app.silvr.glass.adaptiveGlass
import app.silvr.ui.LocalHaptics
import app.silvr.ui.Silvr
import app.silvr.ui.SilvrColors
import app.silvr.ui.SilvrGlass
import app.silvr.ui.SilvrShape
import app.silvr.ui.SilvrSize
import app.silvr.ui.Space
import app.silvr.ui.Symbol
import app.silvr.ui.formatDevelopCount
import app.silvr.ui.formatEv
import app.silvr.ui.rememberReducedMotion
import kotlin.math.ceil
import kotlin.math.floor

/**
 * A button floating over the viewfinder (flash, settings): a 40 dp optical liquid-glass icon
 * button inside a 48 dp accessible touch target with MaterialGlass press squish physics. [active]
 * animates into the live amber container.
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
    val scheme = MaterialTheme.colorScheme
    val colorSpec = if (reducedMotion) snap<Color>() else MaterialTheme.motionScheme.fastEffectsSpec()
    val container by animateColorAsState(
        targetValue = if (active) SilvrColors.liveContainer else scheme.surfaceContainerHigh,
        animationSpec = colorSpec,
        label = "overlayBtnBg",
    )
    val content by animateColorAsState(
        targetValue = if (active) SilvrColors.onLiveContainer else scheme.onSurface,
        animationSpec = colorSpec,
        label = "overlayBtnFg",
    )
    GlassIconButton(
        onClick = {
            haptics?.tick()
            onClick()
        },
        modifier = modifier.semantics { contentDescription = description },
        enabled = enabled,
        size = GlassButtonSize.Small,
        containerColor = container,
        contentColor = content,
        tintAlpha = if (active) SilvrGlass.TintAlphaActive else SilvrGlass.TintAlphaViewfinder,
        appearance = SilvrGlass.LiveAppearance,
        minTouchTarget = SilvrSize.TouchTarget,
    ) {
        Icon(painterResource(symbol.res), contentDescription = null, modifier = Modifier.size(SilvrSize.IconSmall))
    }
}

/** A round optical-glass button on the deck (flip camera) in a 64 dp slot with squish press physics. */
@Composable
fun RoundIconButton(
    symbol: Symbol,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    GlassIconButton(
        onClick = {
            haptics?.tick()
            onClick()
        },
        modifier = modifier.semantics { contentDescription = description },
        enabled = enabled,
        size = GlassButtonSize.Medium,
        containerColor = scheme.surfaceContainerHigh,
        contentColor = scheme.onSurface,
        tintAlpha = SilvrGlass.TintAlphaPanel,
        appearance = SilvrGlass.LivePanelAppearance,
        minTouchTarget = SilvrSize.RoundButton,
    ) {
        Icon(painterResource(symbol.res), contentDescription = null, modifier = Modifier.size(SilvrSize.Icon))
    }
}

/**
 * The last shot, in an optical-glass circular bezel. While shots or clips develop, a wavy ring in
 * the live colour runs around it and a badge counts them.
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
    val scheme = MaterialTheme.colorScheme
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
        Box(
            Modifier
                .fillMaxSize()
                .adaptiveGlass(
                    cornerRadius = SilvrGlass.CornerFull,
                    tint = scheme.surfaceContainerHigh.copy(alpha = SilvrGlass.TintAlphaPanel),
                    appearance = SilvrGlass.LivePanelAppearance,
                ),
            contentAlignment = Alignment.Center,
        ) {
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
                    .background(scheme.surfaceContainerHighest)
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
                        .padding(Space.x1)
                        .defaultMinSize(minWidth = SilvrSize.Badge, minHeight = SilvrSize.Badge)
                        .background(SilvrColors.live, SilvrShape.Full)
                        .padding(horizontal = Space.x1),
                    color = SilvrColors.onLive,
                    style = Silvr.tabular.small,
                )
            }
        }
    }
}

/**
 * The capture-mode pill floating in optical glass over the viewfinder ("HDR", or
 * "24 fps · Standard" in video), with a chevron opening the controls sheet.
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
    val scheme = MaterialTheme.colorScheme
    val colorSpec = if (reducedMotion) snap<Color>() else MaterialTheme.motionScheme.fastEffectsSpec()
    val sizeSpec = if (reducedMotion) snap<IntSize>() else MaterialTheme.motionScheme.fastSpatialSpec()
    val container by animateColorAsState(
        targetValue = if (warning) SilvrColors.liveContainer else scheme.surfaceContainerHigh,
        animationSpec = colorSpec,
        label = "modePillBg",
    )
    val content by animateColorAsState(
        targetValue = if (warning) SilvrColors.onLiveContainer else scheme.onSurface,
        animationSpec = colorSpec,
        label = "modePillFg",
    )
    val tintAlpha = if (warning) SilvrGlass.TintAlphaActive else SilvrGlass.TintAlphaViewfinder
    Box(
        modifier = modifier
            .heightIn(min = SilvrSize.TouchTarget)
            .clickable(role = Role.Button, onClick = {
                haptics?.tick()
                onClick()
            })
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .heightIn(min = SilvrSize.ButtonHeightSmall)
                .animateContentSize(animationSpec = sizeSpec)
                .adaptiveGlass(
                    cornerRadius = SilvrGlass.CornerFull,
                    tint = container.copy(alpha = tintAlpha),
                    appearance = SilvrGlass.LiveAppearance,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                Modifier.padding(start = Space.x4, end = Space.x3, top = Space.x2, bottom = Space.x2),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.x1),
            ) {
                Text(
                    label,
                    modifier = Modifier.weight(1f, fill = false),
                    color = content,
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
                Icon(
                    painterResource(Symbol.ChevronUp.res),
                    contentDescription = null,
                    tint = content,
                    modifier = Modifier.size(SilvrSize.IconSmall),
                )
            }
        }
    }
}

/** Semantic tone for [StatusPill]: neutral optical glass, dynamic film accent, amber caution, or error. */
enum class StatusTone { Neutral, Accent, Caution, Error }

/**
 * Floating optical-glass status pill for transient states ("Hold still · HDR", "Auto editing",
 * "Camera original", "EV +0.7", "Saved"): full pill with tabular figures, coloured by [tone].
 */
@Composable
fun StatusPill(
    text: String,
    modifier: Modifier = Modifier,
    symbol: Symbol? = null,
    tone: StatusTone = StatusTone.Caution,
    announce: Boolean = false,
    neutralMatte: Boolean = false,
) {
    val reducedMotion = rememberReducedMotion()
    val scheme = MaterialTheme.colorScheme
    val colorSpec = if (reducedMotion) snap<Color>() else MaterialTheme.motionScheme.fastEffectsSpec()
    val sizeSpec = if (reducedMotion) snap<IntSize>() else MaterialTheme.motionScheme.fastSpatialSpec()
    val targetContainer = when (tone) {
        StatusTone.Neutral -> if (neutralMatte) SilvrColors.photoMatteGlass else scheme.surfaceContainerHigh
        StatusTone.Accent -> scheme.primaryContainer
        StatusTone.Caution -> SilvrColors.liveContainer
        StatusTone.Error -> SilvrColors.errorContainer
    }
    val targetContent = when (tone) {
        StatusTone.Neutral -> if (neutralMatte) SilvrColors.onPhotoMatte else scheme.onSurface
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
    val tintAlpha = if (tone == StatusTone.Neutral) SilvrGlass.TintAlphaPhoto else SilvrGlass.TintAlphaActive
    Box(
        modifier = modifier
            .heightIn(min = SilvrSize.ButtonHeightSmall)
            .animateContentSize(animationSpec = sizeSpec)
            .adaptiveGlass(
                cornerRadius = SilvrGlass.CornerFull,
                tint = container.copy(alpha = tintAlpha),
                appearance = SilvrGlass.LiveAppearance,
            )
            .semantics { if (announce) liveRegion = LiveRegionMode.Polite },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.padding(horizontal = Space.x4, vertical = Space.x2),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.x2),
        ) {
            if (symbol != null) {
                Icon(
                    painterResource(symbol.res),
                    contentDescription = null,
                    tint = content,
                    modifier = Modifier.size(SilvrSize.IconSmall),
                )
            }
            Text(
                text,
                color = content,
                style = Silvr.tabular.small,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Photo | Video under the shutter as a connected MaterialGlass [GlassButtonGroup]: the selected
 * half rounds into a film-tinted pill with its filled icon and neighbor-squish press physics.
 */
@Composable
fun CaptureSwitch(
    kind: CaptureKind,
    onKind: (CaptureKind) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    videoEnabled: Boolean = true,
) {
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val options = remember { listOf(CaptureKind.Photo to Symbol.PhotoCamera, CaptureKind.Video to Symbol.Videocam) }
    val checked = remember(kind) { listOf(kind == CaptureKind.Photo, kind == CaptureKind.Video) }
    GlassButtonGroup(
        checked = checked,
        onCheckedChange = { index, _ ->
            val next = options[index].first
            if (next != kind) {
                haptics?.selection()
                onKind(next)
            }
        },
        modifier = modifier,
        size = GlassButtonSize.Small,
        role = Role.RadioButton,
        colors = GlassButtonGroupDefaults.darkGlassColors().copy(
            containerColor = scheme.surfaceContainerHigh,
            contentColor = scheme.onSurfaceVariant,
            checkedContainerColor = scheme.primary,
            checkedContentColor = scheme.onPrimary,
        ),
        appearance = SilvrGlass.LiveAppearance,
        tintAlpha = SilvrGlass.TintAlphaPanel,
        itemEnabled = { index -> enabled && (index == 0 || videoEnabled) },
        itemDescription = { index ->
            when {
                index == 0 -> "Photo"
                videoEnabled -> "Video"
                else -> "Video, not available yet"
            }
        },
    ) { index ->
        val (k, symbol) = options[index]
        val on = k == kind
        Icon(
            painterResource(if (on) symbol.filled else symbol.res),
            contentDescription = null,
            modifier = Modifier.size(SilvrSize.IconSmall),
        )
    }
}

/**
 * Zoom stops floating at the bottom of the viewfinder (".6", "1×", "2") as a connected
 * MaterialGlass [GlassButtonGroup] with actor/reactor squish physics and film-tinted active pill.
 */
@Composable
fun ZoomStops(
    labels: List<String>,
    active: Int,
    onStop: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val checked = remember(labels.size, active) { List(labels.size) { it == active } }
    GlassButtonGroup(
        checked = checked,
        onCheckedChange = { index, _ ->
            haptics?.selection()
            onStop(index)
        },
        modifier = modifier,
        size = GlassButtonSize.Small,
        role = Role.RadioButton,
        colors = GlassButtonGroupDefaults.darkGlassColors().copy(
            containerColor = scheme.surfaceContainerHigh,
            contentColor = scheme.onSurface,
            checkedContainerColor = scheme.primary,
            checkedContentColor = scheme.onPrimary,
        ),
        appearance = SilvrGlass.LiveAppearance,
        tintAlpha = SilvrGlass.TintAlphaViewfinder,
        itemDescription = { index -> "Zoom ${labels.getOrElse(index) { "" }}" },
    ) { index ->
        Text(
            labels[index],
            style = Silvr.tabular.small,
            maxLines = 1,
        )
    }
}

/**
 * Optical-glass exposure scale floating at the viewfinder's edge while dragging for exposure:
 * whole stops with [max] at the top, 0 drawn longer, amber marker when shifted, tabular readout.
 */
@Composable
fun ExposureScale(ev: Float, min: Float, max: Float, modifier: Modifier = Modifier) {
    val shifted = kotlin.math.abs(ev) > 0.01f
    val scheme = MaterialTheme.colorScheme
    val onSurface = scheme.onSurface
    val marker = if (shifted) SilvrColors.live else onSurface
    val tick = scheme.onSurfaceVariant
    Box(
        modifier = modifier
            .adaptiveGlass(
                cornerRadius = SilvrGlass.CornerFull,
                tint = scheme.surfaceContainerHigh.copy(alpha = SilvrGlass.TintAlphaViewfinder),
                appearance = SilvrGlass.LiveAppearance,
            )
            .clearAndSetSemantics {},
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
