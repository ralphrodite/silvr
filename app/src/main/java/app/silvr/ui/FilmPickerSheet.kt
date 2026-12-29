package app.silvr.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import app.silvr.film.FilmFormat
import app.silvr.film.FilmStock
import app.silvr.film.StockAdvice
import app.silvr.film.VideoGate
import app.silvr.film.VideoStocks
import app.silvr.glass.GlassButtonGroup
import app.silvr.glass.GlassButtonGroupDefaults
import app.silvr.glass.GlassButtonSize
import app.silvr.glass.GlassScope
import app.silvr.glass.adaptiveGlass
import app.silvr.settings.SilvrSettings
import app.silvr.ui.expressive.FilmCard
import app.silvr.ui.expressive.FilmCardItem
import app.silvr.ui.expressive.GlassTopIconButton
import app.silvr.ui.expressive.PredictiveBackScreen
import app.silvr.ui.expressive.canister

// The all-films screen in MaterialGlass + Apple HIG: floating optical-glass top bar and FilmType
// GlassButtonGroup, chosen stock leaflet, scrolling 3-column film grid passing beneath a pinned
// floating glass Load pill CTA.

/** Stocks in name order, numbers in numeric order ("Portra 160" before "Portra 400"). */
private val styleOrder = compareBy<FilmStock>(
    { it.label.replace(Regex("\\d.*"), "").trim().lowercase() },
    { Regex("\\d+").find(it.label)?.value?.toIntOrNull() ?: Int.MAX_VALUE },
    { it.label },
)

/** How the film becomes a picture: slides are scanned, negatives are printed on paper. */
internal fun leafletLine(stock: FilmStock, videoMode: Boolean = false): String = when {
    stock.reversal -> "Scanned as a transparency. Developed ${stock.process()}."
    videoMode && stock.id in VideoStocks.CINESTILL_IDS ->
        "Printed on Kodak Vision 2383. Developed ${stock.process()}."
    stock.printName.isBlank() -> "Scanned as a transparency. Developed ${stock.process()}."
    else -> "Printed on ${stock.printName}. Developed ${stock.process()}."
}

/**
 * Stocks shown on [tab] of the All Films grid. In [videoMode], the Cinema tab includes all motion
 * picture stocks plus CineStill 400D/800T and Double-X in cinema-first order; every other tab keeps
 * all remaining stocks a tap away.
 */
internal fun stocksForPickerTab(
    stocks: List<FilmStock>,
    tab: FilmType,
    videoMode: Boolean,
): List<FilmStock> = when {
    videoMode && tab == FilmType.Cinema ->
        VideoStocks.orderedCinemaFirst(stocks.filter(VideoStocks::isCinemaStock))
    else -> stocks.filter { it.type == tab }.sortedWith(styleOrder)
}

/** Which picker tab holds [stock] (Cinema for cinema/CineStill stocks in video mode). */
internal fun pickerTabForStock(stock: FilmStock, videoMode: Boolean): FilmType =
    if (videoMode && VideoStocks.isCinemaStock(stock)) FilmType.Cinema else stock.type

/** The chemistry a stock is developed in. */
internal fun FilmStock.process(): String = when {
    bw -> "B&W"
    reversal -> "E-6"
    cine -> "ECN-2"
    else -> "C-41"
}

private fun FilmStock.card(): FilmCardItem = FilmCardItem(
    id = id,
    name = listOf(brand, label).filter { it.isNotEmpty() }.joinToString(" "),
    shortName = filmCardLabel(this),
    canister = FilmPalette.forStock(this).canister(),
)

@Composable
fun StyleSheet(
    stocks: List<FilmStock>,
    current: FilmStock,
    settings: SilvrSettings,
    @Suppress("UNUSED_PARAMETER") haptics: Haptics,
    onPick: (FilmStock) -> Unit,
    @Suppress("UNUSED_PARAMETER") onChange: ((SilvrSettings) -> SilvrSettings) -> Unit,
    onDismiss: () -> Unit,
    advice: StockAdvice? = null,
    videoMode: Boolean = false,
) {
    val localHaptics = LocalHaptics.current
    var chosen by remember { mutableStateOf(current) }
    var tab by remember { mutableStateOf(pickerTabForStock(current, videoMode)) }

    val suggestion = advice?.takeIf { settings.stockAdvisor && it.picks.isNotEmpty() }
    val adviceLine = suggestion?.let { a -> pickerAdviceLine(a.condition.label, a.picks.map { it.stock.label }) }
    val chosenTheme = FilmPalette.forStock(chosen)
    val alreadyLoaded = chosen.id == current.id

    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val slideDistance = with(LocalDensity.current) { Space.x6.roundToPx() }
    val spatialOffset = if (reducedMotion) snap<IntOffset>() else MaterialTheme.motionScheme.defaultSpatialSpec()
    val sizeSpec = if (reducedMotion) snap<IntSize>() else MaterialTheme.motionScheme.fastSpatialSpec()
    val fadeSpec = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.fastEffectsSpec()
    val filmTypes = FilmType.entries
    val tabChecked = remember(tab) { filmTypes.map { it == tab } }

    PredictiveBackScreen(onBack = onDismiss) {
        GlassScope(
            modifier = Modifier
                .fillMaxSize()
                .background(scheme.surface)
                .pointerInput(Unit) { detectTapGestures {} },
            appearance = SilvrGlass.StillAppearance,
        ) {
            Box(Modifier.fillMaxSize()) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(
                            WindowInsets.statusBars
                                .union(WindowInsets.displayCutout)
                                .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                        )
                        .padding(top = SilvrSize.GlassTopClearance, start = Space.x4, end = Space.x4),
                    verticalArrangement = Arrangement.spacedBy(Space.x3),
                ) {
                    // The chosen stock's leaflet.
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateContentSize(animationSpec = sizeSpec),
                        shape = SilvrShape.ExtraLarge,
                        color = scheme.surfaceContainer,
                    ) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .padding(Space.x4),
                            verticalArrangement = Arrangement.spacedBy(Space.x1),
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Space.x2),
                            ) {
                                Text(
                                    chosen.name,
                                    Modifier
                                        .weight(1f)
                                        .semantics { heading() },
                                    color = scheme.onSurface,
                                    style = MaterialTheme.typography.titleLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text("ISO ${chosen.iso}", color = scheme.primary, style = Silvr.tabular.medium)
                            }
                            val gateLabel = if (videoMode) settings.videoGate.label else settings.filmFormat.label
                            val gateNonDefault = if (videoMode) settings.videoGate != VideoGate.Super35 else settings.filmFormat != FilmFormat.Small
                            Text(
                                "${chosen.process()} · $gateLabel",
                                color = if (gateNonDefault) SilvrColors.live else scheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelMedium,
                            )
                            Text(chosenTheme.summary, color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                            Text(leafletLine(chosen, videoMode = videoMode), color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                        }
                    }

                    if (suggestion != null && adviceLine != null) {
                        val top = suggestion.picks.first().stock
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = SilvrSize.TouchTarget)
                                .clickable(role = Role.Button, onClickLabel = "Choose ${top.label}") {
                                    localHaptics?.selection()
                                    chosen = top
                                    tab = pickerTabForStock(top, videoMode)
                                },
                            shape = SilvrShape.LargeIncreased,
                            color = scheme.primaryContainer,
                            contentColor = scheme.onPrimaryContainer,
                        ) {
                            Row(
                                Modifier.padding(horizontal = Space.x4, vertical = Space.x3),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Space.x3),
                            ) {
                                Icon(painterResource(Symbol.Advice.res), contentDescription = null, modifier = Modifier.size(SilvrSize.IconSmall))
                                Text(
                                    adviceLine,
                                    Modifier.weight(1f),
                                    style = MaterialTheme.typography.labelLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text("Choose", style = MaterialTheme.typography.labelLarge, color = scheme.primary)
                            }
                        }
                    }

                    GlassButtonGroup(
                        checked = tabChecked,
                        onCheckedChange = { index, _ ->
                            localHaptics?.selection()
                            tab = filmTypes[index]
                        },
                        modifier = Modifier.fillMaxWidth(),
                        size = GlassButtonSize.Small,
                        role = Role.RadioButton,
                        colors = GlassButtonGroupDefaults.darkGlassColors(),
                        appearance = SilvrGlass.StillAppearance,
                        tintAlpha = SilvrGlass.TintAlphaPhoto,
                        itemDescription = { index -> "Kind of film: ${filmTypes[index].label}" },
                    ) { index ->
                        Text(
                            filmTypes[index].label,
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    AnimatedContent(
                        targetState = tab,
                        modifier = Modifier.weight(1f),
                        transitionSpec = {
                            if (reducedMotion) {
                                fadeIn(fadeSpec) togetherWith fadeOut(fadeSpec)
                            } else {
                                val forward = targetState.ordinal > initialState.ordinal
                                val enter = slideInHorizontally(spatialOffset) { if (forward) slideDistance else -slideDistance } + fadeIn(fadeSpec)
                                val exit = slideOutHorizontally(spatialOffset) { if (forward) -slideDistance else slideDistance } + fadeOut(fadeSpec)
                                enter togetherWith exit
                            }
                        },
                        label = "filmTypeGrid",
                    ) { activeTab ->
                        val tabFiltered = remember(stocks, activeTab, videoMode) { stocksForPickerTab(stocks, activeTab, videoMode) }
                        val tabGridState = rememberLazyGridState()
                        LaunchedEffect(activeTab, tabFiltered) {
                            val at = tabFiltered.indexOfFirst { it.id == chosen.id }
                            if (at >= 0) tabGridState.scrollToItem((at - 3).coerceAtLeast(0))
                        }
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(3),
                            modifier = Modifier.fillMaxSize(),
                            state = tabGridState,
                            contentPadding = PaddingValues(bottom = SilvrSize.GlassBottomClearance + Space.x6),
                            horizontalArrangement = Arrangement.spacedBy(Space.x3),
                            verticalArrangement = Arrangement.spacedBy(Space.x3),
                        ) {
                            items(tabFiltered, key = { it.id }) { stock ->
                                val itemCard = remember(stock.id) { stock.card() }
                                Column(verticalArrangement = Arrangement.spacedBy(Space.x1)) {
                                    FilmCard(
                                        item = itemCard,
                                        loaded = stock.id == chosen.id,
                                        onClick = {
                                            localHaptics?.selection()
                                            chosen = stock
                                        },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .aspectRatio(1f),
                                    )
                                    Text(
                                        if (stock.id == current.id) {
                                            "Loaded · ${stock.iso}"
                                        } else {
                                            listOf(stock.brand, "${stock.iso}").filter { it.isNotEmpty() }.joinToString(" · ")
                                        },
                                        color = scheme.onSurfaceVariant,
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }

                // Floating optical-glass top bar.
                Row(
                    Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .windowInsetsPadding(
                            WindowInsets.statusBars
                                .union(WindowInsets.displayCutout)
                                .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                        )
                        .padding(horizontal = Space.x4, vertical = Space.x2),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    GlassTopIconButton(
                        symbol = Symbol.ArrowBack,
                        description = "Back",
                        onClick = onDismiss,
                    )
                    Box(
                        Modifier
                            .heightIn(min = SilvrSize.ButtonHeightSmall)
                            .adaptiveGlass(
                                cornerRadius = SilvrGlass.CornerFull,
                                tint = scheme.surfaceContainerHigh.copy(alpha = SilvrGlass.TintAlphaPhoto),
                                appearance = SilvrGlass.StillAppearance,
                            )
                            .padding(horizontal = Space.x4, vertical = Space.x2),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "Films",
                            color = scheme.onSurface,
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.semantics { heading() },
                        )
                    }
                    Spacer(Modifier.size(SilvrSize.TouchTarget))
                }

                // Floating optical-glass Load pill CTA over the scrolling 3-column grid.
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                        .padding(horizontal = Space.x4, vertical = Space.x3),
                    contentAlignment = Alignment.Center,
                ) {
                    val ctaContainer = if (alreadyLoaded) scheme.surfaceContainerHigh else scheme.primary
                    val ctaContent = if (alreadyLoaded) scheme.onSurfaceVariant else scheme.onPrimary
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = SilvrSize.ButtonHeight)
                            .adaptiveGlass(
                                cornerRadius = SilvrGlass.CornerFull,
                                tint = ctaContainer.copy(alpha = if (alreadyLoaded) SilvrGlass.TintAlphaPanel else SilvrGlass.TintAlphaActive),
                                appearance = SilvrGlass.ToolbarAppearance,
                            )
                            .clickable(
                                enabled = !alreadyLoaded,
                                role = Role.Button,
                                onClick = {
                                    localHaptics?.confirm()
                                    onPick(chosen)
                                    onDismiss()
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            if (alreadyLoaded) "${chosen.label} loaded" else "Load ${chosen.label}",
                            color = ctaContent,
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = Space.x4),
                        )
                    }
                }
            }
        }
    }
}
