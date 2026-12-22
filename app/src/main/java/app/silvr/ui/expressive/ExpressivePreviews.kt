package app.silvr.ui.expressive

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.tooling.preview.Preview
import app.silvr.ui.FilmPalette
import app.silvr.ui.SilvrTheme
import app.silvr.ui.Space
import app.silvr.ui.Symbol

// Host-side previews of the Silvr Expressive kit (docs/plan-ui-rebuild-m3-expressive.md, phase 2).
// Each film card draws a film roll in its stock's canister colours over an up-to-two-line label.

private val previewFilms = listOf(
    FilmCardItem("kodak_portra_400", "Kodak Portra 400", "Portra 400", FilmPalette.forId("kodak_portra_400").canister()),
    FilmCardItem("cinestill_800t", "CineStill 800T", "CineStill\n800T", FilmPalette.forId("cinestill_800t").canister()),
    FilmCardItem("kodak_ektachrome_100", "Kodak Ektachrome 100", "Ektachrome 100", FilmPalette.forId("kodak_ektachrome_100").canister()),
    FilmCardItem("fujifilm_c200", "Fujifilm C200", "Fuji\nC200", FilmPalette.forId("fujifilm_c200").canister()),
    FilmCardItem("kodak_aerocolor_2460", "Kodak Aerocolor IV 2460", "Aerocolor IV", FilmPalette.forId("kodak_aerocolor_2460").canister()),
    FilmCardItem("lomography_lomochrome_metropolis", "LomoChrome Metropolis", "LomoChrome Metropolis", FilmPalette.forId("lomography_lomochrome_metropolis").canister()),
)

@Composable
private fun PreviewSurface(
    stockId: String = "kodak_portra_400",
    ground: Color = Color.Unspecified,
    content: @Composable () -> Unit,
) {
    SilvrTheme(filmTheme = FilmPalette.forId(stockId)) {
        val scheme = MaterialTheme.colorScheme
        Surface(
            color = if (ground != Color.Unspecified) ground else scheme.surface,
            contentColor = scheme.onSurface,
        ) {
            Box(Modifier.padding(Space.x4)) { content() }
        }
    }
}

@Preview(name = "Shutter states", widthDp = 412)
@Composable
fun ShutterStatesPreview() {
    PreviewSurface {
        Column(verticalArrangement = Arrangement.spacedBy(Space.x4)) {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.x4), verticalAlignment = Alignment.CenterVertically) {
                SilvrShutter(SilvrShutterState.Ready, onPress = {})
                SilvrShutter(SilvrShutterState.Exposing, onPress = {})
                SilvrShutter(SilvrShutterState.CountingDown, onPress = {})
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Space.x4), verticalAlignment = Alignment.CenterVertically) {
                SilvrShutter(SilvrShutterState.Ready, onPress = {}, kind = CaptureKind.Video)
                SilvrShutter(SilvrShutterState.Recording, onPress = {}, kind = CaptureKind.Video)
                SilvrShutter(SilvrShutterState.Unavailable, onPress = {})
            }
        }
    }
}

@Preview(name = "Camera deck (Portra 400)", widthDp = 412, heightDp = 300)
@Preview(name = "Camera deck 1.3x", widthDp = 412, heightDp = 340, fontScale = 1.3f)
@Composable
fun CameraDeckPreview() {
    SilvrTheme(filmTheme = FilmPalette.forId("kodak_portra_400")) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(
                Modifier.padding(vertical = Space.x3),
                verticalArrangement = Arrangement.spacedBy(Space.x3),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                FilmCarousel(
                    items = previewFilms,
                    loaded = "kodak_portra_400",
                    suggested = "cinestill_800t",
                    onLoad = {},
                    onAllFilms = {},
                )
                Box(Modifier.fillMaxWidth().padding(horizontal = Space.x8), contentAlignment = Alignment.Center) {
                    ShutterSeat()
                    SilvrShutter(SilvrShutterState.Ready, onPress = {})
                    RoundIconButton(Symbol.CameraSwitch, "Switch to the front camera", onClick = {}, modifier = Modifier.align(Alignment.CenterStart))
                    LastShotButton(bitmap = null, developing = 2, onClick = {}, modifier = Modifier.align(Alignment.CenterEnd))
                }
                CaptureSwitch(kind = CaptureKind.Photo, onKind = {}, videoEnabled = true)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Preview(name = "Seat candidates", widthDp = 412, heightDp = 360)
@Composable
fun SeatCandidatesPreview() {
    val candidates = listOf(
        "Puffy" to MaterialShapes.Puffy,
        "Bun" to MaterialShapes.Bun,
        "Cookie4Sided" to MaterialShapes.Cookie4Sided,
        "Clover4Leaf" to MaterialShapes.Clover4Leaf,
        "Cookie6Sided" to MaterialShapes.Cookie6Sided,
        "Oval" to MaterialShapes.Oval,
    )
    PreviewSurface {
        Column(verticalArrangement = Arrangement.spacedBy(Space.x2)) {
            candidates.chunked(2).forEach { pair ->
                Row(horizontalArrangement = Arrangement.spacedBy(Space.x4)) {
                    pair.forEach { (name, polygon) ->
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(contentAlignment = Alignment.Center) {
                                ShutterSeat(polygon = polygon)
                                SilvrShutter(SilvrShutterState.Ready, onPress = {})
                            }
                            Text(name, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }
    }
}

@Preview(name = "Viewfinder overlays", widthDp = 412, heightDp = 300)
@Composable
fun ViewfinderOverlaysPreview() {
    SilvrTheme(filmTheme = FilmPalette.forId("kodak_portra_400")) {
        Surface(color = MaterialTheme.colorScheme.onSurfaceVariant, contentColor = MaterialTheme.colorScheme.onSurface) {
            Box(Modifier.padding(Space.x4)) {
                Row(horizontalArrangement = Arrangement.spacedBy(Space.x3)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.x3)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            OverlayIconButton(Symbol.FlashAuto, "Flash: auto", onClick = {})
                            ModePill(label = "HDR", description = "Capture mode HDR. Open camera controls", onClick = {}, caution = "1/15")
                            OverlayIconButton(Symbol.Settings, "Settings", onClick = {})
                        }
                        ModePill(label = "Single frame", description = "HDR fell back to one frame", onClick = {}, warning = true)
                        StatusPill("Hold still · HDR", symbol = Symbol.HoldStill)
                        ZoomStops(labels = listOf(".6", "1×", "2"), active = 1, onStop = {})
                    }
                    ExposureScale(ev = 0.7f, min = -2f, max = 2f)
                }
            }
        }
    }
}

@Preview(name = "Controls (Vision3 500T tint)", widthDp = 412, heightDp = 640)
@Composable
fun ControlsPreview() {
    PreviewSurface(stockId = "kodak_vision3_500t") {
        Column(verticalArrangement = Arrangement.spacedBy(Space.x4)) {
            ChoiceRow("Capture mode", note = "4-frame RAW HDR") {
                ConnectedChoice(listOf("HDR", "Night", "RAW", "JPEG"), "HDR", { it }, {}, "Capture mode")
            }
            ChoiceRow("Film format") {
                ConnectedChoice(listOf("16 mm", "Half", "35 mm", "120", "4×5"), "35 mm", { it }, {}, "Film format")
            }
            ChoiceRow("White balance") {
                ChipChoice(listOf("Auto", "3200 K", "4300 K", "5500 K", "6500 K"), "Auto", { it }, {}, "White balance")
            }
            ExposureControl(ev = 0.3f, min = -2f, max = 2f, step = 1f / 3f, onEv = {}, onReset = {})
            ListGroup(count = 2) { index, shape ->
                if (index == 0) {
                    SwitchRow("Grid and level", checked = true, onCheckedChange = {}, shape = shape, description = "Thirds guide and horizon level")
                } else {
                    ListRow("RAW archive", shape = shape, value = "18.4 GB", leading = Symbol.Raw, onClick = {})
                }
            }
        }
    }
}

@Preview(name = "Floating toolbars", widthDp = 412, heightDp = 200)
@Composable
fun FloatingToolbarsPreview() {
    PreviewSurface {
        Column(verticalArrangement = Arrangement.spacedBy(Space.x4)) {
            SilvrFloatingToolbar(
                items = listOf(
                    ToolbarItem(Symbol.FilmRoll, "Film", onClick = {}, selected = true),
                    ToolbarItem(Symbol.Edit, "Adjust", onClick = {}),
                    ToolbarItem(Symbol.Effects, "Effects", onClick = {}),
                    ToolbarItem(Symbol.Crop, "Crop", onClick = {}),
                ),
                primary = ToolbarItem(Symbol.Check, "Save", onClick = {}),
            )
            SilvrFloatingToolbar(
                items = listOf(
                    ToolbarItem(Symbol.Share, "Share", onClick = {}),
                    ToolbarItem(Symbol.Favorite, "Favourite", onClick = {}),
                    ToolbarItem(Symbol.Info, "Details", onClick = {}),
                    ToolbarItem(Symbol.Delete, "Delete", onClick = {}, destructive = true),
                ),
                primary = ToolbarItem(Symbol.Edit, "Edit", onClick = {}),
            )
            Text("Developing", style = MaterialTheme.typography.labelMedium)
            DevelopIndicator()
        }
    }
}

@Preview(name = "Film grid cards (3 columns)", widthDp = 412, heightDp = 300)
@Composable
fun FilmCardsGridPreview() {
    PreviewSurface {
        Column(verticalArrangement = Arrangement.spacedBy(Space.x3)) {
            previewFilms.chunked(3).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.x3)) {
                    row.forEach { item ->
                        FilmCard(
                            item = item,
                            loaded = item.id == "kodak_ektachrome_100",
                            onClick = {},
                            modifier = Modifier.weight(1f).aspectRatio(1f),
                        )
                    }
                }
            }
        }
    }
}
