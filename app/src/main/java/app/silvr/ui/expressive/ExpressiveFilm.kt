package app.silvr.ui.expressive

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.carousel.HorizontalUncontainedCarousel
import androidx.compose.material3.carousel.rememberCarouselState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import app.silvr.ui.FilmPalette
import app.silvr.ui.FilmTheme
import app.silvr.ui.SilvrCardLabel
import app.silvr.ui.SilvrShape
import app.silvr.ui.SilvrSize
import app.silvr.ui.Space
import app.silvr.ui.LocalHaptics
import app.silvr.ui.Symbol
import app.silvr.ui.rememberReducedMotion

/**
 * One stock in the film carousel or the Films grid, drawn as a film roll in its [canister] colours
 * over its [shortName] (up to two lines; the user, 2026-12-01).
 */
@Immutable
data class FilmCardItem(
    val id: String,
    val name: String,
    val shortName: String,
    val canister: FilmCanister,
)

/** A stock's canister colours from [FilmPalette]: the light label tone, the body and the deep shade. */
@Immutable
data class FilmCanister(val light: Color, val body: Color, val deep: Color)

/** The canister colours of this stock's theme, for its film card. */
fun FilmTheme.canister(): FilmCanister = FilmCanister(light = canisterLeft, body = canisterMid, deep = canisterRight)

/** Where the camera_roll glyph's canister ends and its film leader starts: x 560 of its 960 grid. */
private const val ROLL_CANISTER_EDGE = 560f / 960f

/** How much of the stock's deep shade tints the card behind its film roll. */
private const val CARD_GROUND_TINT = 0.35f

/** How wide the roll draws relative to the card, and how tall relative to the art box above the label. */
private const val ROLL_WIDTH_FRACTION = 0.52f
private const val ROLL_HEIGHT_FRACTION = 0.86f

/** Opacity of the film carousel while capture controls are locked during a burst. */
private const val DISABLED_CAROUSEL_ALPHA = 0.38f

/**
 * Side length of the film roll inside a [width] by [height] art box: scales proportionally across
 * 76 dp carousel cards and larger Films grid cards, and shrinks cleanly when a two-line label or
 * large font scale leaves less height above the text.
 */
internal fun filmRollArtSide(width: Float, height: Float): Float =
    minOf(width * ROLL_WIDTH_FRACTION, height * ROLL_HEIGHT_FRACTION).coerceAtLeast(0f)

/** Target opacity of the film carousel for [enabled]: full when live, dimmed while a burst runs. */
internal fun filmCarouselAlpha(enabled: Boolean): Float =
    if (enabled) 1f else DISABLED_CAROUSEL_ALPHA

/**
 * A film roll in a stock's own colours, drawn centred inside [modifier] from the Material Symbols
 * Rounded camera_roll glyph: the canister in the stock's body colour, the film leader in its light tone.
 */
@Composable
fun FilmRollArt(canister: FilmCanister, modifier: Modifier = Modifier, fullBleed: Boolean = false) {
    val roll = painterResource(Symbol.FilmRoll.filled)
    Canvas(modifier) {
        val side = if (fullBleed) minOf(size.width, size.height).coerceAtLeast(0f) else filmRollArtSide(size.width, size.height)
        if (side <= 0f) return@Canvas
        val left = (size.width - side) / 2f
        val top = (size.height - side) / 2f
        val artSize = Size(side, side)
        val edge = side * ROLL_CANISTER_EDGE
        translate(left, top) {
            clipRect(right = edge, bottom = side) {
                with(roll) { draw(artSize, colorFilter = ColorFilter.tint(canister.body)) }
            }
            clipRect(left = edge, right = side, bottom = side) {
                with(roll) { draw(artSize, colorFilter = ColorFilter.tint(canister.light)) }
            }
        }
    }
}

/**
 * The carousel's order: the loaded stock first, then the advisor's suggestion (so it's visible
 * without scrolling), then recent stocks, then the rest of [catalogue] in its own order, without
 * repeats, up to [limit]. Ids not in [catalogue] are dropped.
 */
internal fun carouselOrder(
    loaded: String,
    suggested: String?,
    recent: List<String>,
    catalogue: List<String>,
    limit: Int = 12,
): List<String> {
    val known = catalogue.toSet()
    val out = LinkedHashSet<String>()
    (listOf(loaded) + listOfNotNull(suggested) + recent + catalogue)
        .filter { it in known }
        .forEach { if (out.size < limit) out += it }
    return out.toList()
}

/**
 * The film carousel under the viewfinder (M3E uncontained carousel): cards of [items] in order,
 * the [loaded] one outlined in the film tint with a dot under its name, the [suggested] one tagged
 * "Try", and an "All films" card at the end. A tap loads a stock; while [enabled] is false (during
 * a burst), the strip dims and ignores touches.
 */
@Composable
fun FilmCarousel(
    items: List<FilmCardItem>,
    loaded: String,
    onLoad: (String) -> Unit,
    onAllFilms: () -> Unit,
    modifier: Modifier = Modifier,
    suggested: String? = null,
    enabled: Boolean = true,
) {
    val haptics = LocalHaptics.current
    val reducedMotion = rememberReducedMotion()
    val alpha by animateFloatAsState(
        targetValue = filmCarouselAlpha(enabled),
        animationSpec = if (reducedMotion) snap() else MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "filmCarouselAlpha",
    )
    val state = rememberCarouselState { items.size + 1 }
    HorizontalUncontainedCarousel(
        state = state,
        itemWidth = SilvrSize.FilmCard,
        modifier = modifier
            .fillMaxWidth()
            .height(SilvrSize.FilmCard)
            .graphicsLayer { this.alpha = alpha },
        itemSpacing = Space.x2,
        userScrollEnabled = enabled,
        contentPadding = PaddingValues(horizontal = Space.x4),
    ) { index ->
        val cardModifier = Modifier.maskClip(SilvrShape.Large)
        if (index < items.size) {
            val item = items[index]
            FilmCard(
                item = item,
                loaded = item.id == loaded,
                suggested = item.id == suggested && item.id != loaded,
                enabled = enabled,
                onClick = {
                    haptics?.selection()
                    onLoad(item.id)
                },
                modifier = cardModifier,
            )
        } else {
            AllFilmsCard(onClick = onAllFilms, enabled = enabled, modifier = cardModifier)
        }
    }
}

/**
 * One film card: a coloured film roll in the stock's canister colours over its name (up to two
 * lines). Scales cleanly from 76 dp carousel cards to larger three-column Films grid tiles, with
 * spring-animated selection border and dot on load.
 */
@Composable
fun FilmCard(
    item: FilmCardItem,
    loaded: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    suggested: Boolean = false,
    enabled: Boolean = true,
) {
    val reducedMotion = rememberReducedMotion()
    val colorSpec = if (reducedMotion) snap<Color>() else MaterialTheme.motionScheme.fastEffectsSpec()
    val borderSpec = if (reducedMotion) snap<Dp>() else MaterialTheme.motionScheme.fastSpatialSpec()
    val primary = MaterialTheme.colorScheme.primary
    val surfaceHigh = MaterialTheme.colorScheme.surfaceContainerHigh
    val borderWidth by animateDpAsState(
        targetValue = if (loaded) SilvrSize.SelectedOutline else Space.Zero,
        animationSpec = borderSpec,
        label = "filmCardBorderW",
    )
    val borderColor by animateColorAsState(
        targetValue = if (loaded) primary else primary.copy(alpha = 0f),
        animationSpec = colorSpec,
        label = "filmCardBorderColor",
    )
    Box(
        modifier
            .size(SilvrSize.FilmCard)
            .clip(SilvrShape.Large)
            .background(surfaceHigh)
            .then(if (borderWidth > Space.Zero) Modifier.border(borderWidth, borderColor, SilvrShape.Large) else Modifier)
            .semantics(mergeDescendants = true) {
                contentDescription = buildString {
                    append(item.name)
                    if (loaded) append(", loaded")
                    if (suggested) append(", suggested for this light")
                }
                selected = loaded
            }
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = "Load ${item.name}", onClick = onClick),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .background(lerp(surfaceHigh, item.canister.deep, CARD_GROUND_TINT)),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                FilmRollArt(item.canister, Modifier.fillMaxSize())
            }
            FilmCardName(item.shortName, loaded, reducedMotion)
        }
        if (suggested) {
            Text(
                "Try",
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(Space.x1)
                    .background(primary, SilvrShape.Small)
                    .padding(horizontal = Space.x2),
                color = MaterialTheme.colorScheme.onPrimary,
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

/** A film card's name (up to two lines), with an animated film-tint dot under it when loaded. */
@Composable
private fun FilmCardName(name: String, loaded: Boolean, reducedMotion: Boolean, modifier: Modifier = Modifier) {
    val sizeSpec = if (reducedMotion) snap<IntSize>() else MaterialTheme.motionScheme.fastSpatialSpec()
    val fadeSpec = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.fastEffectsSpec()
    Column(
        modifier
            .fillMaxWidth()
            .padding(start = Space.x1, end = Space.x1, bottom = Space.x1),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Space.Zero),
    ) {
        Text(
            name,
            color = MaterialTheme.colorScheme.onSurface,
            style = SilvrCardLabel,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        AnimatedVisibility(
            visible = loaded,
            enter = expandVertically(sizeSpec) + fadeIn(fadeSpec),
            exit = shrinkVertically(sizeSpec) + fadeOut(fadeSpec),
        ) {
            Box(
                Modifier
                    .size(SilvrSize.SelectedDot)
                    .background(MaterialTheme.colorScheme.primary, SilvrShape.Full),
            )
        }
    }
}

/** The carousel's last card, opening the all-films sheet. */
@Composable
fun AllFilmsCard(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier
            .size(SilvrSize.FilmCard)
            .background(MaterialTheme.colorScheme.surfaceContainer, SilvrShape.Large)
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = "Show all films", onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            painterResource(Symbol.AllFilms.res),
            contentDescription = null,
            tint = onSurfaceVariant,
            modifier = Modifier.size(SilvrSize.Icon),
        )
        Text("All films", color = onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
    }
}

/**
 * Compact loaded-film pill on the camera deck: keeps the film carousel tucked away by default so
 * the viewfinder breathes, while showing the loaded stock's canister colours and name with a clear
 * expand chevron (and a subtle film-tint dot when the scene advisor has a suggestion).
 */
@Composable
fun FilmTriggerPill(
    loaded: FilmCardItem,
    expanded: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    hasSuggestion: Boolean = false,
    enabled: Boolean = true,
) {
    val haptics = LocalHaptics.current
    val reducedMotion = rememberReducedMotion()
    val scheme = MaterialTheme.colorScheme
    val colorSpec = if (reducedMotion) snap<Color>() else MaterialTheme.motionScheme.fastEffectsSpec()
    val spatialSpec = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.fastSpatialSpec()
    val container by animateColorAsState(
        targetValue = if (expanded) scheme.secondaryContainer else scheme.surfaceContainerHigh,
        animationSpec = colorSpec,
        label = "filmPillBg",
    )
    val content by animateColorAsState(
        targetValue = if (expanded) scheme.onSecondaryContainer else scheme.onSurface,
        animationSpec = colorSpec,
        label = "filmPillFg",
    )
    val border by animateColorAsState(
        targetValue = if (expanded) scheme.primary else scheme.outlineVariant,
        animationSpec = colorSpec,
        label = "filmPillBorder",
    )
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = spatialSpec,
        label = "filmPillChevron",
    )
    val label = loaded.shortName.replace('\n', ' ')
    FilledTonalButton(
        onClick = {
            haptics?.tick()
            onClick()
        },
        enabled = enabled,
        modifier = modifier
            .defaultMinSize(minHeight = SilvrSize.ButtonHeightSmall)
            .semantics {
                contentDescription = "${loaded.name}. ${if (expanded) "Hide" else "Choose"} film"
            },
        shapes = ButtonDefaults.shapes(
            shape = SilvrShape.Full,
            pressedShape = if (reducedMotion) SilvrShape.Full else SilvrShape.Medium,
        ),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = container,
            contentColor = content,
            disabledContainerColor = scheme.surfaceContainer,
            disabledContentColor = scheme.onSurfaceVariant.copy(alpha = DISABLED_CAROUSEL_ALPHA),
        ),
        border = BorderStroke(Space.StateStroke, border),
        contentPadding = PaddingValues(horizontal = Space.x3, vertical = Space.x1),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.x2),
        ) {
            FilmRollArt(loaded.canister, Modifier.size(SilvrSize.IconSmall), fullBleed = true)
            Text(
                label,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (hasSuggestion && !expanded) {
                Box(
                    Modifier
                        .size(SilvrSize.SelectedDot)
                        .background(scheme.primary, SilvrShape.Full),
                )
            }
            Icon(
                painterResource(Symbol.ChevronUp.res),
                contentDescription = null,
                modifier = Modifier
                    .size(SilvrSize.IconSmall)
                    .graphicsLayer { rotationZ = chevronRotation },
            )
        }
    }
}
