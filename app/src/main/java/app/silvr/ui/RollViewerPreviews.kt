package app.silvr.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import app.silvr.capture.RollFilter
import app.silvr.ui.expressive.ChipChoice
import app.silvr.ui.expressive.DevelopIndicator
import app.silvr.ui.expressive.SilvrFloatingToolbar
import app.silvr.ui.expressive.SilvrHistogramSpark
import app.silvr.ui.expressive.SilvrScreen
import app.silvr.ui.expressive.SilvrTopBar
import app.silvr.ui.expressive.StatusPill
import app.silvr.ui.expressive.StatusTone
import app.silvr.ui.expressive.TileDevelopRing
import app.silvr.ui.expressive.ToolbarItem

// Host-side previews of the rebuilt Roll grid and Photo viewer (docs/plan-ui-rebuild-m3-expressive.md,
// phase 4). Flat stand-in rectangles stand in for photos so each chrome layer can be verified on host.

private val previewHistogram = floatArrayOf(
    0.08f, 0.14f, 0.22f, 0.35f, 0.48f, 0.62f, 0.74f, 0.88f,
    0.95f, 1.00f, 0.91f, 0.80f, 0.72f, 0.65f, 0.58f, 0.52f,
    0.44f, 0.36f, 0.29f, 0.24f, 0.19f, 0.13f, 0.09f, 0.05f,
)

@Composable
private fun ViewerPreviewFrame(
    stockId: String,
    dateTime: String,
    subtitle: String,
    developing: Boolean = false,
    favorite: Boolean = false,
) {
    val matteScrim = SilvrColors.photoMatte.copy(alpha = 0.78f)
    SilvrTheme(filmTheme = FilmPalette.forId(stockId)) {
        val scheme = MaterialTheme.colorScheme
        Box(Modifier.fillMaxSize().background(SilvrColors.photoMatte)) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(2f / 3f)
                    .align(Alignment.Center)
                    .background(scheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center,
            ) {
                if (developing) {
                    DevelopIndicator()
                } else {
                    Text("Photo (3:2)", color = SilvrColors.onPhotoMatteVariant, style = MaterialTheme.typography.titleMedium)
                }
            }
            SilvrTopBar(
                title = dateTime,
                subtitle = subtitle,
                onBack = {},
                backDescription = "Back to the camera",
                containerColor = matteScrim,
                contentColor = SilvrColors.onPhotoMatte,
                subtitleColor = if (developing) SilvrColors.live else SilvrColors.onPhotoMatteVariant,
                modifier = Modifier.align(Alignment.TopCenter),
            ) {
                IconButton(onClick = {}) {
                    Icon(painterResource(Symbol.GridView.res), contentDescription = "Film roll grid", tint = SilvrColors.onPhotoMatte)
                }
            }
            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = Space.x4, vertical = Space.x3),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Space.x3),
            ) {
                Surface(shape = SilvrShape.Full, color = matteScrim) {
                    Row(
                        Modifier.padding(horizontal = Space.x4, vertical = Space.x2),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.x3),
                    ) {
                        Text(
                            "1/125 · ISO 100 · Main 1×",
                            color = SilvrColors.onPhotoMatteVariant,
                            style = Silvr.tabular.small,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        SilvrHistogramSpark(
                            bins = previewHistogram,
                            modifier = Modifier.size(SilvrSize.HistogramWidth, SilvrSize.HistogramHeight),
                        )
                    }
                }
                SilvrFloatingToolbar(
                    items = listOf(
                        ToolbarItem(Symbol.Share, "Share photo", onClick = {}, enabled = !developing),
                        ToolbarItem(Symbol.Favorite, "Favourite", onClick = {}, active = favorite),
                        ToolbarItem(Symbol.Info, "Photo details", onClick = {}),
                        ToolbarItem(Symbol.Delete, "Delete photo", onClick = {}, destructive = true),
                    ),
                    primary = ToolbarItem(Symbol.Edit, "Edit photo", onClick = {}),
                )
            }
        }
    }
}

@Preview(name = "Viewer, photo (Portra 400)", widthDp = 412, heightDp = 904)
@Composable
fun ViewerPhotoPreview() {
    ViewerPreviewFrame(
        stockId = "kodak_portra_400",
        dateTime = "Today · 18:42",
        subtitle = "Portra 400 · Endura Premier · RAW HDR",
        favorite = true,
    )
}

@Preview(name = "Viewer, developing (Ektachrome 100)", widthDp = 412, heightDp = 904)
@Composable
fun ViewerDevelopingPreview() {
    ViewerPreviewFrame(
        stockId = "kodak_ektachrome_100",
        dateTime = "Today · 18:45",
        subtitle = "Developing film",
        developing = true,
    )
}

private data class PreviewRollTile(
    val code: String,
    val hdr: Boolean = false,
    val favorite: Boolean = false,
    val developing: Boolean = false,
    val picked: Boolean = false,
    val stockId: String = "kodak_portra_400",
    val clipStatus: ClipStatus? = null,
    val clipDuration: String? = null,
    val clipProgress: Float? = null,
)

@Composable
private fun PreviewTileBox(
    tile: PreviewRollTile,
    selectMode: Boolean,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val tone = FilmPalette.forId(tile.stockId).canisterRight
    val clipStatus = tile.clipStatus
    val isClip = clipStatus != null
    val clipDeveloping = clipStatus == ClipStatus.Developing
    val clipFailed = clipStatus == ClipStatus.Failed
    Box(
        modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(SilvrShape.ExtraSmall)
            .background(tone)
            .then(
                if (tile.picked) {
                    Modifier.border(SilvrSize.SelectedOutline, scheme.primary, SilvrShape.ExtraSmall)
                } else {
                    Modifier
                },
            ),
    ) {
        if (clipStatus != null) {
            when (clipStatus) {
                ClipStatus.Developing -> TileDevelopRing(
                    modifier = Modifier.align(Alignment.TopEnd).padding(Space.x1),
                    progress = tile.clipProgress,
                )
                ClipStatus.Failed -> Box(Modifier.fillMaxSize().background(SilvrColors.scrim))
                ClipStatus.Developed -> Unit
            }
        } else if (tile.developing) {
            TileDevelopRing(Modifier.align(Alignment.Center))
        }
        if (selectMode) {
            Box(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(Space.x2)
                    .size(SilvrSize.Icon)
                    .clip(SilvrShape.Full)
                    .background(if (tile.picked) scheme.primary else Silvr.overlay)
                    .border(
                        Space.StateStroke,
                        if (tile.picked) scheme.primary else SilvrColors.onPhotoMatte.copy(alpha = 0.7f),
                        SilvrShape.Full,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (tile.picked) {
                    Icon(
                        painterResource(Symbol.Check.res),
                        contentDescription = null,
                        modifier = Modifier.size(SilvrSize.TileBadgeIcon),
                        tint = scheme.onPrimary,
                    )
                }
            }
        }
        if (tile.favorite && (!clipDeveloping || !selectMode)) {
            Box(
                Modifier
                    .align(if (clipDeveloping) Alignment.TopStart else Alignment.TopEnd)
                    .padding(Space.x1)
                    .size(SilvrSize.Icon)
                    .clip(SilvrShape.Full)
                    .background(Silvr.overlay),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(Symbol.Favorite.filled),
                    contentDescription = null,
                    modifier = Modifier.size(SilvrSize.TileBadgeIcon),
                    tint = SilvrColors.onPhotoMatte,
                )
            }
        }
        if (!clipFailed) {
            Surface(
                Modifier.align(Alignment.BottomStart).padding(Space.x1),
                shape = SilvrShape.ExtraSmall,
                color = Silvr.overlay,
            ) {
                Text(
                    if (tile.hdr) "${tile.code} · HDR" else tile.code,
                    Modifier.padding(horizontal = Space.x1),
                    color = scheme.onSurface,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                )
            }
        }
        if (isClip) {
            ClipDurationPill(
                durationText = tile.clipDuration,
                modifier = Modifier.align(Alignment.BottomEnd).padding(Space.x1),
            )
        }
        if (clipFailed) {
            ClipFailedTileOverlay(
                showRetry = !selectMode,
                onRetry = {},
                modifier = Modifier.align(Alignment.Center),
            )
        }
    }
}

@Composable
private fun RollGridPreviewFrame(
    selectMode: Boolean,
    mixedSelection: Boolean = false,
) {
    val todayTiles = if (mixedSelection) {
        listOf(
            PreviewRollTile(
                "50T",
                picked = true,
                stockId = "kodak_vision3_500t",
                clipStatus = ClipStatus.Developing,
                clipDuration = "0:12",
                clipProgress = 0.37f,
            ),
            PreviewRollTile("E10", hdr = true, favorite = true, picked = true, stockId = "kodak_ektachrome_100"),
            PreviewRollTile("80T", picked = true, stockId = "cinestill_800t"),
            PreviewRollTile(
                "50T",
                favorite = true,
                stockId = "kodak_vision3_500t",
                clipStatus = ClipStatus.Developed,
                clipDuration = "0:28",
            ),
            PreviewRollTile(
                "80T",
                stockId = "cinestill_800t",
                clipStatus = ClipStatus.Failed,
                clipDuration = "0:09",
            ),
            PreviewRollTile("HP5", stockId = "ilford_hp5_plus"),
        )
    } else {
        listOf(
            PreviewRollTile("P40", hdr = true, developing = true, stockId = "kodak_portra_400"),
            PreviewRollTile("E10", hdr = true, favorite = true, picked = selectMode, stockId = "kodak_ektachrome_100"),
            PreviewRollTile("80T", picked = selectMode, stockId = "cinestill_800t"),
            PreviewRollTile("G20", favorite = true, stockId = "kodak_gold_200"),
            PreviewRollTile("C20", stockId = "fujifilm_c200"),
            PreviewRollTile("HP5", stockId = "ilford_hp5_plus"),
        )
    }
    val yesterdayTiles = listOf(
        PreviewRollTile("P40", hdr = true, stockId = "kodak_portra_400"),
        PreviewRollTile("V50", favorite = true, stockId = "fujifilm_velvia_50"),
        PreviewRollTile("TX4", stockId = "kodak_trix400_d76_8min"),
    )
    SilvrTheme(filmTheme = FilmPalette.forId("kodak_portra_400")) {
        val scheme = MaterialTheme.colorScheme
        SilvrScreen(
            containerColor = scheme.surface,
            topBar = {
                SilvrTopBar(
                    title = when {
                        mixedSelection -> "3 selected"
                        selectMode -> "2 selected"
                        else -> "Roll"
                    },
                    subtitle = when {
                        mixedSelection -> "3 of 9"
                        selectMode -> "2 of 9"
                        else -> "9 shots · 1 developing"
                    },
                    onBack = {},
                    backSymbol = if (selectMode) Symbol.Close else Symbol.ArrowBack,
                    containerColor = if (selectMode) scheme.surfaceContainer else scheme.surface,
                    subtitleColor = if (selectMode) scheme.onSurfaceVariant else SilvrColors.live,
                ) {
                    TextButton(onClick = {}, modifier = Modifier.defaultMinSize(minHeight = SilvrSize.TouchTarget)) {
                        Text(
                            if (selectMode) "Done" else "Select",
                            color = scheme.primary,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            },
        ) { innerPadding ->
            Column(Modifier.fillMaxSize().padding(top = innerPadding.calculateTopPadding())) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(scheme.surface)
                        .padding(start = Space.x4, end = Space.x4, top = Space.x1, bottom = Space.x3),
                ) {
                    ChipChoice(
                        options = RollFilter.entries,
                        selected = RollFilter.All,
                        label = ::rollFilterLabel,
                        onSelect = {},
                        description = "Filter roll",
                    )
                }
                Box(Modifier.weight(1f).fillMaxWidth().background(SilvrColors.photoMatte)) {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = Space.x1,
                            end = Space.x1,
                            top = Space.x2,
                            bottom = if (selectMode) SilvrSize.FloatingToolbarClearance + Space.x12 else Space.x6,
                        ),
                        horizontalArrangement = Arrangement.spacedBy(Space.x1),
                        verticalArrangement = Arrangement.spacedBy(Space.x1),
                    ) {
                        listOf("Today" to todayTiles, "Yesterday" to yesterdayTiles).forEach { (day, tiles) ->
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = Space.x3, vertical = Space.x2),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(day, color = SilvrColors.onPhotoMatte, style = MaterialTheme.typography.titleSmall)
                                        Text("${tiles.size} shots", color = SilvrColors.onPhotoMatteVariant, style = MaterialTheme.typography.bodySmall)
                                    }
                                    TextButton(
                                        onClick = {},
                                        colors = ButtonDefaults.textButtonColors(
                                            contentColor = if (selectMode) MaterialTheme.colorScheme.primary else SilvrColors.onPhotoMatte,
                                        ),
                                    ) {
                                        Text(if (selectMode) "All" else "Contact sheet", style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            }
                            itemsIndexed(tiles) { _, tile ->
                                PreviewTileBox(tile = tile, selectMode = selectMode)
                            }
                        }
                    }
                    if (selectMode) {
                        Column(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .navigationBarsPadding()
                                .padding(bottom = Space.x4),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(Space.x2),
                        ) {
                            if (mixedSelection) {
                                StatusPill(text = "Photos only · 1 clip skipped", tone = StatusTone.Neutral)
                            }
                            SilvrFloatingToolbar(
                                items = listOf(
                                    ToolbarItem(Symbol.Style, "Apply look", onClick = {}),
                                    ToolbarItem(Symbol.Frame, "Contact sheet", onClick = {}),
                                    ToolbarItem(Symbol.Favorite, "Favourite", onClick = {}),
                                    ToolbarItem(Symbol.Delete, "Delete", onClick = {}, destructive = true),
                                ),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Preview(name = "Roll grid (normal)", widthDp = 412, heightDp = 904)
@Composable
fun RollGridPreview() {
    RollGridPreviewFrame(selectMode = false)
}

@Preview(name = "Roll grid (selection mode)", widthDp = 412, heightDp = 904)
@Composable
fun RollGridSelectionPreview() {
    RollGridPreviewFrame(selectMode = true)
}

@Preview(name = "Roll grid (mixed selection)", widthDp = 412, heightDp = 904)
@Composable
fun RollGridMixedSelectionPreview() {
    RollGridPreviewFrame(selectMode = true, mixedSelection = true)
}

@Preview(name = "Roll clip tiles (3 states)", widthDp = 412, heightDp = 160)
@Composable
fun RollClipTilesPreview() {
    val tiles = listOf(
        PreviewRollTile(
            code = "50T",
            stockId = "kodak_vision3_500t",
            clipStatus = ClipStatus.Developing,
            clipDuration = "0:12",
            clipProgress = 0.37f,
        ),
        PreviewRollTile(
            code = "80T",
            favorite = true,
            stockId = "cinestill_800t",
            clipStatus = ClipStatus.Developed,
            clipDuration = "0:28",
        ),
        PreviewRollTile(
            code = "25D",
            stockId = "kodak_vision3_250d",
            clipStatus = ClipStatus.Failed,
            clipDuration = "0:09",
        ),
    )
    SilvrTheme(filmTheme = FilmPalette.forId("kodak_vision3_500t")) {
        Row(
            Modifier
                .fillMaxSize()
                .background(SilvrColors.photoMatte)
                .padding(Space.x2),
            horizontalArrangement = Arrangement.spacedBy(Space.x1),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tiles.forEach { tile ->
                PreviewTileBox(tile = tile, selectMode = false, modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun ViewerClipPreviewFrame(
    stockId: String,
    dateTime: String,
    subtitle: String,
    status: ClipStatus,
) {
    val matteScrim = SilvrColors.photoMatte.copy(alpha = 0.78f)
    SilvrTheme(filmTheme = FilmPalette.forId(stockId)) {
        val scheme = MaterialTheme.colorScheme
        Box(Modifier.fillMaxSize().background(SilvrColors.photoMatte)) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .align(Alignment.Center)
                    .background(scheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center,
            ) {
                when (status) {
                    ClipStatus.Developing -> DevelopIndicator(label = "Developing clip · 37%")
                    ClipStatus.Failed -> StatusPill(text = "Develop failed", tone = StatusTone.Error)
                    ClipStatus.Developed -> Text(
                        "Video player (16:9 · 24 fps)",
                        color = SilvrColors.onPhotoMatteVariant,
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            }
            SilvrTopBar(
                title = dateTime,
                subtitle = subtitle,
                onBack = {},
                backDescription = "Back to the camera",
                containerColor = matteScrim,
                contentColor = SilvrColors.onPhotoMatte,
                subtitleColor = when (status) {
                    ClipStatus.Developing -> SilvrColors.live
                    ClipStatus.Failed -> SilvrColors.error
                    ClipStatus.Developed -> SilvrColors.onPhotoMatteVariant
                },
                modifier = Modifier.align(Alignment.TopCenter),
            ) {
                IconButton(onClick = {}) {
                    Icon(painterResource(Symbol.GridView.res), contentDescription = "Film roll grid", tint = SilvrColors.onPhotoMatte)
                }
            }
            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = Space.x4, vertical = Space.x3),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Space.x3),
            ) {
                if (status == ClipStatus.Developed) {
                    ClipTransportBar(
                        isPlaying = false,
                        positionMs = 4_000L,
                        durationMs = 12_000L,
                        muted = false,
                        scrubbing = false,
                        scrubPositionMs = 4_000L,
                        onTogglePlay = {},
                        onScrubChange = {},
                        onScrubFinished = {},
                        onToggleMute = {},
                    )
                }
                when (status) {
                    ClipStatus.Developing -> SilvrFloatingToolbar(
                        items = listOf(
                            ToolbarItem(Symbol.Info, "Clip details", onClick = {}),
                            ToolbarItem(Symbol.Close, "Cancel develop", onClick = {}, destructive = true),
                        ),
                    )
                    ClipStatus.Failed -> SilvrFloatingToolbar(
                        items = listOf(
                            ToolbarItem(Symbol.Info, "Clip details", onClick = {}),
                            ToolbarItem(Symbol.Delete, "Delete clip", onClick = {}, destructive = true),
                        ),
                        primary = ToolbarItem(Symbol.Reset, "Retry develop", onClick = {}),
                    )
                    ClipStatus.Developed -> SilvrFloatingToolbar(
                        items = listOf(
                            ToolbarItem(Symbol.Share, "Share clip", onClick = {}),
                            ToolbarItem(Symbol.Favorite, "Favourite", onClick = {}, active = true),
                            ToolbarItem(Symbol.Info, "Clip details", onClick = {}),
                            ToolbarItem(Symbol.Delete, "Delete clip", onClick = {}, destructive = true),
                        ),
                    )
                }
            }
        }
    }
}

@Preview(name = "Viewer, clip developing (Vision3 500T)", widthDp = 412, heightDp = 904)
@Composable
fun ViewerClipDevelopingPreview() {
    ViewerClipPreviewFrame(
        stockId = "kodak_vision3_500t",
        dateTime = "Today · 19:14",
        subtitle = "Developing clip · 37%",
        status = ClipStatus.Developing,
    )
}

@Preview(name = "Viewer, clip failed (CineStill 800T)", widthDp = 412, heightDp = 904)
@Composable
fun ViewerClipFailedPreview() {
    ViewerClipPreviewFrame(
        stockId = "cinestill_800t",
        dateTime = "Today · 19:10",
        subtitle = "Develop failed",
        status = ClipStatus.Failed,
    )
}

@Preview(name = "Viewer, clip developed (Vision3 500T)", widthDp = 412, heightDp = 904)
@Composable
fun ViewerClipDevelopedPreview() {
    ViewerClipPreviewFrame(
        stockId = "kodak_vision3_500t",
        dateTime = "Today · 19:02",
        subtitle = "Vision3 500T · 2383 · 24 fps · 16:9",
        status = ClipStatus.Developed,
    )
}
