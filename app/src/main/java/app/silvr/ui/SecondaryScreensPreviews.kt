package app.silvr.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.tooling.preview.Preview
import androidx.core.graphics.createBitmap
import app.silvr.capture.Roll
import app.silvr.capture.Shot
import app.silvr.film.FilmStock
import app.silvr.film.Grain
import app.silvr.film.Halation
import app.silvr.gl.LumaMeterMode
import app.silvr.settings.SilvrSettings
import java.io.File

private fun previewFilmStock(
    id: String,
    name: String,
    printName: String = "Kodak Endura",
    cine: Boolean = false,
    reversal: Boolean = false,
    bw: Boolean = false,
): FilmStock = FilmStock(
    id = id,
    name = name,
    printName = printName,
    lutFile = "",
    lutSize = 33,
    lutColumns = 33,
    stopsAboveMidgray = 4f,
    cine = cine,
    reversal = reversal,
    filmFormatMm = 35f,
    halation = Halation(
        strength = floatArrayOf(0f, 0f, 0f),
        firstSigmaUm = floatArrayOf(0f, 0f, 0f),
        bounces = 0,
        bounceDecay = 0f,
        renormalize = false,
        scatterCoreUm = floatArrayOf(0f, 0f, 0f),
        scatterTailUm = floatArrayOf(0f, 0f, 0f),
        scatterTailWeight = floatArrayOf(0f, 0f, 0f),
    ),
    grain = Grain(
        particleAreaUm2 = 0f,
        particleScale = floatArrayOf(1f, 1f, 1f),
        uniformity = floatArrayOf(1f, 1f, 1f),
        blurPx = 0f,
    ),
    bw = bw,
)

private fun previewThumbBitmap(r: Int, g: Int, b: Int): ImageBitmap {
    val bmp = createBitmap(180, 240)
    val canvas = Canvas(bmp)
    val paint = Paint()
    paint.color = android.graphics.Color.rgb(r, g, b)
    canvas.drawRect(0f, 0f, 180f, 168f, paint)
    paint.color = android.graphics.Color.rgb((r * 2) / 3, (g * 2) / 3, (b * 2) / 3)
    canvas.drawRect(0f, 168f, 180f, 240f, paint)
    return bmp.asImageBitmap()
}

private fun sampleRawEntries(now: Long): List<Roll.RawEntry> {
    val dayMs = 86_400_000L
    return listOf(
        Roll.RawEntry(Shot(File("shot_1")), now - 3_600_000L, 48_000_000L, hdr = true, developed = Uri.EMPTY),
        Roll.RawEntry(Shot(File("shot_2")), now - 7_200_000L, 26_000_000L, hdr = false, developed = null),
        Roll.RawEntry(Shot(File("shot_3")), now - dayMs - 3_600_000L, 46_000_000L, hdr = true, developed = Uri.EMPTY),
        Roll.RawEntry(Shot(File("shot_4")), now - 35L * dayMs, 34_000_000L, hdr = false, developed = Uri.EMPTY),
        Roll.RawEntry(Shot(File("shot_5")), now - 36L * dayMs, 52_000_000L, hdr = true, developed = Uri.EMPTY),
    )
}

@Composable
private fun SettingsPreviewFrame(
    settings: SilvrSettings = SilvrSettings(),
    usage: Roll.Usage = remember {
        Roll.Usage(
            shots = 24,
            bytes = 1_420_000_000L,
            oldRawShots = 6,
            oldRawBytes = 380_000_000L,
            rawShots = 18,
            rawBytes = 940_000_000L,
        )
    },
) {
    val stock = remember { previewFilmStock("kodak_portra_400", "Kodak Portra 400", printName = "Kodak Portra Endura") }
    SilvrTheme(filmTheme = FilmPalette.forStock(stock)) {
        SettingsContent(
            settings = settings,
            activeStyle = stock,
            stocksAvailable = true,
            usage = usage,
            freed = null,
            onChange = {},
            onPickStyle = {},
            onRawFiles = {},
            onPurgeOld = {},
            onBack = {},
        )
    }
}

@Preview(name = "Settings - Portra 400", widthDp = 412, heightDp = 915)
@Preview(name = "Settings 1.3x - Portra 400", widthDp = 412, heightDp = 915, fontScale = 1.3f)
@Composable
fun SettingsPreview() {
    SettingsPreviewFrame()
}

@Preview(name = "Settings JPEG-only roll - Portra 400", widthDp = 412, heightDp = 915)
@Composable
fun SettingsJpegOnlyPreview() {
    SettingsPreviewFrame(
        usage = remember { Roll.Usage(shots = 3, bytes = 13_000_000L, oldRawShots = 0, oldRawBytes = 0L, rawShots = 0, rawBytes = 0L) },
    )
}

@Preview(name = "Settings choices - Portra 400", widthDp = 412, heightDp = 1900, fontScale = 1.0f)
@Preview(name = "Settings choices 1.3x - Portra 400", widthDp = 412, heightDp = 1900, fontScale = 1.3f)
@Composable
fun SettingsConnectedRowsPreview() {
    SettingsPreviewFrame(settings = SilvrSettings(lumaMeter = LumaMeterMode.GraphAndZebra))
}

@Preview(name = "RAW Archive - Ektachrome 100", widthDp = 412, heightDp = 915)
@Composable
fun RawArchivePreview() {
    val now = 1_780_000_000_000L
    val entries = remember { sampleRawEntries(now) }
    val warmThumb = remember { previewThumbBitmap(192, 152, 114) }
    val coolThumb = remember { previewThumbBitmap(126, 154, 186) }
    SilvrTheme(
        filmTheme = FilmPalette.forId("kodak_ektachrome_100", name = "Kodak Ektachrome E100", reversal = true),
    ) {
        RawFilesContent(
            entries = entries,
            filter = RawFilter.All,
            selecting = false,
            selected = emptySet(),
            now = now,
            message = null,
            thumbnailFor = { entry -> if (entry.hdr) warmThumb else coolThumb },
            onFilter = {},
            onToggleSelecting = {},
            onToggle = { _, _ -> },
            onPurgeClick = {},
            onBack = {},
        )
    }
}

@Preview(name = "RAW Archive Empty - Portra 400", widthDp = 412, heightDp = 915)
@Composable
fun RawArchiveEmptyPreview() {
    val now = 1_780_000_000_000L
    SilvrTheme(filmTheme = FilmPalette.forId("kodak_portra_400", name = "Kodak Portra 400")) {
        RawFilesContent(
            entries = emptyList(),
            filter = RawFilter.All,
            selecting = false,
            selected = emptySet(),
            now = now,
            message = null,
            thumbnailFor = { null },
            onFilter = {},
            onToggleSelecting = {},
            onToggle = { _, _ -> },
            onPurgeClick = {},
            onBack = {},
        )
    }
}

@Preview(name = "RAW Archive Selecting - HP5 Plus", widthDp = 412, heightDp = 915)
@Composable
fun RawArchiveSelectionPreview() {
    val now = 1_780_000_000_000L
    val entries = remember { sampleRawEntries(now) }
    val monoThumb = remember { previewThumbBitmap(168, 168, 168) }
    SilvrTheme(
        filmTheme = FilmPalette.forId("ilford_hp5_plus", name = "Ilford HP5 Plus 400", bw = true),
    ) {
        RawFilesContent(
            entries = entries,
            filter = RawFilter.All,
            selecting = true,
            selected = setOf("shot_1", "shot_2"),
            now = now,
            message = null,
            thumbnailFor = { monoThumb },
            onFilter = {},
            onToggleSelecting = {},
            onToggle = { _, _ -> },
            onPurgeClick = {},
            onBack = {},
        )
    }
}

@Preview(name = "Permission Gate - Portra 400", widthDp = 412, heightDp = 915)
@Composable
fun PermissionGatePreview() {
    SilvrTheme(
        filmTheme = FilmPalette.forId("kodak_portra_400", name = "Kodak Portra 400"),
    ) {
        PermissionPrompt(
            access = CameraAccess.NotAsked,
            onRequest = {},
            onOpenSettings = {},
        )
    }
}

@Preview(name = "Permission Blocked - Fuji C200", widthDp = 412, heightDp = 915)
@Composable
fun PermissionGateBlockedPreview() {
    SilvrTheme(
        filmTheme = FilmPalette.forId("fujifilm_c200", name = "Fujifilm C200"),
    ) {
        PermissionPrompt(
            access = CameraAccess.Blocked,
            onRequest = {},
            onOpenSettings = {},
        )
    }
}
