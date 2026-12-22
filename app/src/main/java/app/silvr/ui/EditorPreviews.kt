package app.silvr.ui

import android.graphics.Canvas
import android.graphics.Paint
import androidx.core.graphics.createBitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.tooling.preview.Preview
import app.silvr.engine.NegsCatalog
import app.silvr.film.Border
import app.silvr.settings.Aspect
import app.silvr.ui.expressive.SilvrFloatingToolbar
import app.silvr.ui.expressive.SilvrTopBar
import app.silvr.ui.expressive.StatusPill
import app.silvr.ui.expressive.ToolbarItem

private fun sampleEditorBitmap(): ImageBitmap {
    val bmp = createBitmap(240, 160)
    val canvas = Canvas(bmp)
    val paint = Paint()
    paint.color = android.graphics.Color.rgb(184, 152, 118)
    canvas.drawRect(0f, 0f, 240f, 92f, paint)
    paint.color = android.graphics.Color.rgb(218, 174, 116)
    canvas.drawRect(0f, 76f, 240f, 112f, paint)
    paint.color = android.graphics.Color.rgb(66, 78, 56)
    canvas.drawRect(0f, 112f, 240f, 160f, paint)
    return bmp.asImageBitmap()
}

private val previewProfileCatalog = listOf(
    NegsCatalog.Profile(
        id = "kodak_portra_400",
        name = "Kodak Portra 400",
        paper = false,
        positive = false,
        bw = false,
        targetPrint = "kodak_portra_endura",
        granularity = null,
    ),
    NegsCatalog.Profile(
        id = "fujifilm_c200",
        name = "Fujifilm C200",
        paper = false,
        positive = false,
        bw = false,
        targetPrint = "fujifilm_crystal_archive",
        granularity = null,
    ),
    NegsCatalog.Profile(
        id = "kodak_ektachrome_100",
        name = "Kodak Ektachrome E100",
        paper = false,
        positive = true,
        bw = false,
        targetPrint = null,
        granularity = null,
    ),
    NegsCatalog.Profile(
        id = "ilford_hp5_plus",
        name = "Ilford HP5 Plus 400",
        paper = false,
        positive = false,
        bw = true,
        targetPrint = "ilford_multigrade",
        granularity = null,
    ),
)

@Composable
private fun EditorLayoutCPreviewScaffold(
    filmTitle: String,
    subtitle: String?,
    filmId: String,
    activeTab: EditTab,
    panelOpen: Boolean,
    statusText: String?,
    statusTone: app.silvr.ui.expressive.StatusTone = app.silvr.ui.expressive.StatusTone.Neutral,
    unsaved: Boolean,
    canReset: Boolean,
    toolActionLabel: String?,
    workspace: @Composable () -> Unit,
) {
    val photo = remember { sampleEditorBitmap() }
    Column(
        Modifier
            .fillMaxSize()
            .background(SilvrColors.photoMatte),
    ) {
        SilvrTopBar(
            title = filmTitle,
            subtitle = subtitle,
            onBack = {},
            containerColor = Color.Transparent,
            contentColor = SilvrColors.onPhotoMatte,
            subtitleColor = SilvrColors.onPhotoMatteVariant,
            titleStyle = MaterialTheme.typography.titleMedium,
        ) {
            OutlinedButton(
                onClick = {},
                shapes = ButtonDefaults.shapes(
                    shape = SilvrShape.Full,
                    pressedShape = SilvrShape.Medium,
                ),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = SilvrColors.onPhotoMatte),
                border = BorderStroke(Space.StateStroke, SilvrColors.onPhotoMatteVariant.copy(alpha = 0.45f)),
                contentPadding = PaddingValues(horizontal = Space.x3, vertical = Space.Zero),
                modifier = Modifier.defaultMinSize(minHeight = SilvrSize.ButtonHeightSmall),
            ) {
                Text("Looks", style = MaterialTheme.typography.labelLarge)
            }
            IconButton(
                onClick = {},
                enabled = unsaved,
                shapes = IconButtonDefaults.shapes(
                    shape = SilvrShape.Full,
                    pressedShape = SilvrShape.Medium,
                ),
            ) {
                Icon(
                    painterResource(Symbol.Undo.res),
                    contentDescription = "Undo",
                    tint = if (unsaved) SilvrColors.onPhotoMatte else SilvrColors.onPhotoMatteVariant.copy(alpha = 0.38f),
                )
            }
            IconButton(
                onClick = {},
                enabled = false,
                shapes = IconButtonDefaults.shapes(
                    shape = SilvrShape.Full,
                    pressedShape = SilvrShape.Medium,
                ),
            ) {
                Icon(
                    painterResource(Symbol.Redo.res),
                    contentDescription = "Redo",
                    tint = SilvrColors.onPhotoMatteVariant.copy(alpha = 0.38f),
                )
            }
        }

        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(SilvrColors.photoMatte)
                .padding(horizontal = Space.x2, vertical = Space.x2),
            contentAlignment = Alignment.Center,
        ) {
            FramedPhoto(
                image = photo,
                aspect = Aspect.ThreeTwo,
                border = Border.None,
                filmId = filmId,
            )
            if (statusText != null) {
                StatusPill(
                    text = statusText,
                    tone = statusTone,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = Space.x2),
                )
            }
        }

        Column(
            Modifier
                .fillMaxWidth()
                .padding(top = Space.x2, bottom = Space.x3),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Space.x3),
        ) {
            if (panelOpen) {
                EditorFloatingPanel(
                    rendering = false,
                    canReset = canReset,
                    resetDescription = "Reset",
                    onReset = {},
                    universalAutoEnabled = true,
                    universalAutoActive = false,
                    universalAutoRunning = false,
                    onToggleUniversalAuto = {},
                    toolActionLabel = toolActionLabel,
                    toolActionEnabled = toolActionLabel != null,
                    toolActionActive = false,
                    toolActionWarning = false,
                    toolActionDescription = toolActionLabel,
                    onToolAction = {},
                    workspace = workspace,
                )
            }
            SilvrFloatingToolbar(
                items = EditTab.entries.map { entry ->
                    val symbol = when (entry) {
                        EditTab.Style -> Symbol.FilmRoll
                        EditTab.Adjust -> Symbol.Edit
                        EditTab.Effects -> Symbol.Grain
                        EditTab.Crop -> Symbol.Crop
                    }
                    ToolbarItem(
                        symbol = symbol,
                        label = entry.label,
                        selected = entry == activeTab,
                        onClick = {},
                    )
                },
                primary = ToolbarItem(
                    symbol = Symbol.Check,
                    label = if (unsaved) "Save the photo" else "Save the photo again",
                    onClick = {},
                    emphasized = unsaved,
                ),
            )
        }
    }
}

@Preview(name = "Editor Adjust - Portra 400", widthDp = 412, heightDp = 915)
@Composable
fun EditorAdjustPreview() {
    val tools = listOf(
        Tool.Slide(
            key = "exposure",
            label = "Exposure",
            icon = Symbol.Exposure.res,
            value = 0.35f,
            text = "+0.35 EV",
            range = -2f..2f,
            default = 0f,
            step = 0.05f,
            actionLabel = "Meter",
            onAction = {},
            onChange = {},
            onDone = {},
        ),
        Tool.Choice(
            key = "wb",
            label = "White balance",
            icon = Symbol.Sun.res,
            options = listOf("As shot", "Auto", "Daylight", "Tungsten"),
            selected = 0,
            onPick = {},
        ),
        Tool.Slide(
            key = "temperature",
            label = "Temperature",
            icon = Symbol.Thermometer.res,
            value = 0f,
            text = "0 K",
            range = -100f..100f,
            default = 0f,
            step = 5f,
            onChange = {},
            onDone = {},
        ),
        Tool.Slide(
            key = "tint",
            label = "Tint",
            icon = Symbol.Tint.res,
            value = 0f,
            text = "0",
            range = -100f..100f,
            default = 0f,
            step = 5f,
            onChange = {},
            onDone = {},
        ),
    )
    SilvrTheme(
        filmTheme = FilmPalette.forId(
            id = "kodak_portra_400",
            name = "Kodak Portra 400",
            printName = "Kodak Portra Endura",
        ),
    ) {
        EditorLayoutCPreviewScaffold(
            filmTitle = "Portra 400",
            subtitle = "Kodak Portra Endura",
            filmId = "kodak_portra_400",
            activeTab = EditTab.Adjust,
            panelOpen = true,
            statusText = "Portra 400 · Edited",
            unsaved = true,
            canReset = true,
            toolActionLabel = "Meter",
        ) {
            ToolChipRow(tools = tools, selected = tools.first(), onPick = {})
            ToolControlArea(tool = tools.first())
        }
    }
}

@Preview(name = "Editor Film - Ektachrome 100", widthDp = 412, heightDp = 915)
@Preview(name = "Editor Film 1.3x - Ektachrome 100", widthDp = 412, heightDp = 915, fontScale = 1.3f)
@Composable
fun EditorFilmPreview() {
    val thumb = remember { sampleEditorBitmap() }
    SilvrTheme(
        filmTheme = FilmPalette.forId(
            id = "kodak_ektachrome_100",
            name = "Kodak Ektachrome E100",
            reversal = true,
        ),
    ) {
        EditorLayoutCPreviewScaffold(
            filmTitle = "Ektachrome E100",
            subtitle = "Slide scan",
            filmId = "kodak_ektachrome_100",
            activeTab = EditTab.Style,
            panelOpen = true,
            statusText = "Hold photo to compare",
            unsaved = false,
            canReset = false,
            toolActionLabel = "Advice",
        ) {
            FilmWorkspaceHeader(
                group = FilmType.Slide,
                onGroup = {},
                film = previewProfileCatalog[2],
                filmId = "kodak_ektachrome_100",
                paperName = null,
                paperChosen = false,
                onPaper = null,
                keepBalance = true,
                onToggleKeep = {},
            )
            FilmStrip(
                stocks = previewProfileCatalog,
                current = "kodak_ektachrome_100",
                thumbnail = { thumb },
                generation = 0,
                onVisible = {},
                onPick = {},
                recommendedIds = setOf("kodak_ektachrome_100"),
            )
        }
    }
}

@Preview(name = "Editor Temperature Centered & Auto Editing - Ektachrome 100", widthDp = 412, heightDp = 915)
@Composable
fun EditorEktachromeTempAutoPreview() {
    val tempTool = Tool.Slide(
        key = "temperature",
        label = "Temperature",
        icon = Symbol.Thermometer.res,
        value = 5500f,
        text = "5500 K",
        range = 2000f..12000f,
        default = 5500f,
        step = 50f,
        actionLabel = "Grey",
        onChange = {},
        onDone = {},
    )
    SilvrTheme(
        filmTheme = FilmPalette.forId(
            id = "kodak_ektachrome_100",
            name = "Kodak Ektachrome 100",
            reversal = true,
        ),
    ) {
        EditorLayoutCPreviewScaffold(
            filmTitle = "Ektachrome 100",
            subtitle = "Slide scan",
            filmId = "kodak_ektachrome_100",
            activeTab = EditTab.Adjust,
            panelOpen = true,
            statusText = "Auto editing",
            statusTone = app.silvr.ui.expressive.StatusTone.Accent,
            unsaved = false,
            canReset = false,
            toolActionLabel = "Grey",
        ) {
            ToolChipRow(
                tools = listOf(tempTool),
                selected = tempTool,
                onPick = {},
            )
            ToolControlArea(tool = tempTool)
        }
    }
}

@Preview(name = "Editor Collapsed - Fuji C200", widthDp = 412, heightDp = 915)
@Composable
fun EditorCollapsedPreview() {
    SilvrTheme(
        filmTheme = FilmPalette.forId(
            id = "fujifilm_c200",
            name = "Fujifilm C200",
            printName = "Fujifilm Crystal Archive",
        ),
    ) {
        EditorLayoutCPreviewScaffold(
            filmTitle = "Fujifilm C200",
            subtitle = "Crystal Archive",
            filmId = "fujifilm_c200",
            activeTab = EditTab.Adjust,
            panelOpen = false,
            statusText = null,
            unsaved = false,
            canReset = false,
            toolActionLabel = null,
        ) {}
    }
}
