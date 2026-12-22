package app.silvr.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import androidx.core.graphics.createBitmap
import androidx.exifinterface.media.ExifInterface
import app.silvr.engine.NegsCatalog
import app.silvr.ui.FilmPalette
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class ContactSheetPaper(val label: String) {
    Darkroom("Darkroom"),
    Archival("Archival"),
}

data class ContactSheetOptions(
    val title: String = "SILVR CONTACT SHEET",
    val paper: ContactSheetPaper = ContactSheetPaper.Darkroom,
    val columns: Int = 3,
    val showNotes: Boolean = true,
)

data class ContactSheetCell(
    val index: Int,
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
    val imageTop: Float,
    val imageHeight: Float,
    val frameLabel: String,
)

data class ContactSheetLayout(
    val width: Int,
    val height: Int,
    val margin: Float,
    val headerHeight: Float,
    val topLabelSize: Float,
    val bottomLabelSize: Float,
    val cells: List<ContactSheetCell>,
)

/** Renders a darkroom proof contact sheet from selected [RollEntry] frames. */
object ContactSheet {
    const val DEFAULT_CANVAS_WIDTH = 2000
    const val MAX_CANVAS_HEIGHT = 16_000
    const val MAX_CANVAS_PIXELS = 25_000_000L

    fun computeLayout(
        itemCount: Int,
        columns: Int,
        showNotes: Boolean,
        canvasWidth: Int = DEFAULT_CANVAS_WIDTH,
    ): ContactSheetLayout {
        val safeWidth = canvasWidth.coerceAtLeast(600)
        val safeCols = columns.coerceIn(2, 5)
        val safeCount = itemCount.coerceAtLeast(0)
        val rows = if (safeCount == 0) 0 else (safeCount + safeCols - 1) / safeCols
        val margin = safeWidth * 0.045f
        val headerHeight = safeWidth * 0.082f
        val gapX = safeWidth * 0.024f
        val gapY = safeWidth * 0.028f
        val cellWidth = (safeWidth - 2f * margin - gapX * (safeCols - 1)) / safeCols
        val topLabelSize = (cellWidth * 0.056f).coerceIn(14f, 26f)
        val bottomLabelSize = (cellWidth * 0.052f).coerceIn(13f, 24f)
        val topNotesSpace = if (showNotes) topLabelSize * 1.45f else 0f
        val bottomNotesSpace = if (showNotes) bottomLabelSize * 1.6f else 0f
        val imageHeight = cellWidth * 1.12f
        val cellHeight = topNotesSpace + imageHeight + bottomNotesSpace

        val cells = ArrayList<ContactSheetCell>(safeCount)
        for (i in 0 until safeCount) {
            val row = i / safeCols
            val col = i % safeCols
            val x = margin + col * (cellWidth + gapX)
            val y = margin + headerHeight + row * (cellHeight + gapY)
            cells += ContactSheetCell(
                index = i,
                left = x,
                top = y,
                width = cellWidth,
                height = cellHeight,
                imageTop = y + topNotesSpace,
                imageHeight = imageHeight,
                frameLabel = "%02dA".format(i + 1),
            )
        }
        val gridHeight = if (rows > 0) rows * cellHeight + (rows - 1) * gapY else 0f
        val totalHeight = (margin * 2f + headerHeight + gridHeight).roundToInt().coerceAtLeast(safeWidth / 2)
        if (totalHeight <= MAX_CANVAS_HEIGHT && safeWidth.toLong() * totalHeight <= MAX_CANVAS_PIXELS) {
            return ContactSheetLayout(
                width = safeWidth,
                height = totalHeight,
                margin = margin,
                headerHeight = headerHeight,
                topLabelSize = topLabelSize,
                bottomLabelSize = bottomLabelSize,
                cells = cells,
            )
        }
        val s = min(
            MAX_CANVAS_HEIGHT.toDouble() / totalHeight,
            sqrt(MAX_CANVAS_PIXELS.toDouble() / (safeWidth.toDouble() * totalHeight)),
        ).coerceAtMost(1.0)
        val sf = s.toFloat()
        return ContactSheetLayout(
            width = (safeWidth * s).toInt().coerceAtLeast(1),
            height = (totalHeight * s).toInt().coerceAtLeast(1),
            margin = margin * sf,
            headerHeight = headerHeight * sf,
            topLabelSize = topLabelSize * sf,
            bottomLabelSize = bottomLabelSize * sf,
            cells = cells.map { c ->
                c.copy(
                    left = c.left * sf,
                    top = c.top * sf,
                    width = c.width * sf,
                    height = c.height * sf,
                    imageTop = c.imageTop * sf,
                    imageHeight = c.imageHeight * sf,
                )
            },
        )
    }

    /** The entries a contact sheet prints: photos only, since a sheet proofs stills, not clips. */
    fun printable(entries: List<RollEntry>): List<RollEntry> = entries.filterNot { it.isClip }

    /**
     * Generates a JPEG contact sheet of [entries]' photos to [outFile] (clips are skipped);
     * false when there is no photo to print. Safe to call on a background dispatcher.
     */
    fun renderToFile(
        context: Context,
        entries: List<RollEntry>,
        catalog: NegsCatalog?,
        options: ContactSheetOptions,
        outFile: File,
    ): Boolean {
        @Suppress("NAME_SHADOWING")
        val entries = printable(entries)
        if (entries.isEmpty()) return false
        val layout = computeLayout(entries.size, options.columns, options.showNotes)
        val dark = options.paper == ContactSheetPaper.Darkroom
        val bgColor = if (dark) Color.rgb(14, 15, 18) else Color.rgb(244, 241, 234)
        val fgColor = if (dark) Color.rgb(242, 240, 234) else Color.rgb(20, 21, 24)
        val mutedColor = if (dark) Color.rgb(142, 144, 152) else Color.rgb(99, 102, 111)
        val wellColor = if (dark) Color.rgb(23, 24, 30) else Color.rgb(232, 228, 219)
        val borderColor = if (dark) Color.rgb(40, 42, 52) else Color.rgb(207, 202, 192)
        val edgeOrange = Color.rgb(242, 164, 60)

        val outBitmap = try {
            createBitmap(layout.width, layout.height)
        } catch (_: OutOfMemoryError) {
            return false
        }
        try {
            val canvas = Canvas(outBitmap)
            canvas.drawColor(bgColor)

            val mono = Typeface.MONOSPACE
            val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = fgColor
                typeface = Typeface.create(mono, Typeface.BOLD)
                textSize = (layout.width * 0.022f).coerceIn(10f, 48f)
            }
            val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = mutedColor
                typeface = mono
                textSize = (layout.width * 0.013f).coerceIn(8f, 28f)
            }
            val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = borderColor
                strokeWidth = 2f
            }
            val frameNumPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (dark) edgeOrange else mutedColor
                typeface = Typeface.create(mono, Typeface.BOLD)
                textSize = layout.topLabelSize
            }
            val captionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = mutedColor
                typeface = mono
                textSize = layout.bottomLabelSize
            }
            val wellPaint = Paint().apply { color = wellColor }
            val wellBorderPaint = Paint().apply {
                color = borderColor
                style = Paint.Style.STROKE
                strokeWidth = 1.5f
            }
            val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

            // Header strip
            val m = layout.margin
            val cleanTitle = options.title.trim().ifEmpty { "SILVR CONTACT SHEET" }.uppercase(Locale.US)
            canvas.drawText(cleanTitle, m, m + titlePaint.textSize, titlePaint)
            val stampDate = SimpleDateFormat("MMM d, yyyy", Locale.US).format(Date(entries.first().info.takenAt)).uppercase(Locale.US)
            val subtitle = "SILVR PROOF · $stampDate · ${entries.size} EXP"
            canvas.drawText(subtitle, m, m + titlePaint.textSize + subPaint.textSize * 1.35f, subPaint)
            val ruleY = m + layout.headerHeight * 0.78f
            canvas.drawLine(m, ruleY, layout.width - m, ruleY, dividerPaint)

            val targetLong = (layout.cells.firstOrNull()?.imageHeight ?: 600f).roundToInt().coerceAtLeast(360)
            for ((idx, cell) in layout.cells.withIndex()) {
                val entry = entries[idx]
                if (options.showNotes) {
                    canvas.drawText(cell.frameLabel, cell.left, cell.top + layout.topLabelSize, frameNumPaint)
                }
                val wellRect = RectF(cell.left, cell.imageTop, cell.left + cell.width, cell.imageTop + cell.imageHeight)
                canvas.drawRect(wellRect, wellPaint)

                val thumb = loadSampledEntryBitmap(context, entry, targetLong)
                if (thumb != null) {
                    try {
                        val scale = min(wellRect.width() / thumb.width, wellRect.height() / thumb.height)
                        val dw = thumb.width * scale
                        val dh = thumb.height * scale
                        val dl = wellRect.left + (wellRect.width() - dw) / 2f
                        val dt = wellRect.top + (wellRect.height() - dh) / 2f
                        canvas.drawBitmap(
                            thumb,
                            Rect(0, 0, thumb.width, thumb.height),
                            RectF(dl, dt, dl + dw, dt + dh),
                            bitmapPaint,
                        )
                    } finally {
                        thumb.recycle()
                    }
                }
                canvas.drawRect(wellRect, wellBorderPaint)

                if (options.showNotes) {
                    val caption = buildCaption(context, entry, catalog)
                    val bottomY = cell.imageTop + cell.imageHeight + layout.bottomLabelSize * 1.15f
                    val trimmed = trimTextToWidth(caption, captionPaint, cell.width)
                    canvas.drawText(trimmed, cell.left, bottomY, captionPaint)
                }
            }

            outFile.parentFile?.mkdirs()
            return outFile.outputStream().use { out ->
                outBitmap.compress(Bitmap.CompressFormat.JPEG, 94, out)
            }
        } finally {
            outBitmap.recycle()
        }
    }

    private fun trimTextToWidth(text: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        val ellipsis = "…"
        var end = text.length
        while (end > 1 && paint.measureText(text.substring(0, end) + ellipsis) > maxWidth) end--
        return text.substring(0, end) + ellipsis
    }

    private fun buildCaption(context: Context, entry: RollEntry, catalog: NegsCatalog?): String {
        val code = FilmPalette.forId(
            id = entry.filmId,
            name = catalog?.profiles?.get(entry.filmId)?.name ?: entry.filmId,
            bw = catalog?.profiles?.get(entry.filmId)?.bw == true,
            reversal = catalog?.profiles?.get(entry.filmId)?.positive == true,
            cine = catalog?.profiles?.get(entry.filmId)?.cine == true,
        ).code
        val uri = entry.info.developed
        val exif = uri?.let { runCatching { context.contentResolver.openInputStream(it)?.use(::ExifInterface) }.getOrNull() }
        val exposure = readShotExposure(entry.shot, exif)
        val shutter = exposure.exposureSec?.let { if (it >= 0.5) "%.1fs".format(it) else "1/${(1 / it).roundToInt()}s" }
        val iso = exposure.iso?.let { "ISO$it" }
        return listOfNotNull(code, shutter, iso).joinToString(" · ")
    }

    private fun loadSampledEntryBitmap(context: Context, entry: RollEntry, targetLong: Int): Bitmap? {
        fun sample(open: () -> java.io.InputStream?): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            open()?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var inSample = 1
            while (max(bounds.outWidth, bounds.outHeight) / (inSample * 2) >= targetLong) inSample *= 2
            return open()?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = inSample }) }
        }
        return runCatching {
            entry.info.developed?.let { uri -> sample { context.contentResolver.openInputStream(uri) } }
                ?: entry.shot.viewfinder.takeIf { it.length() > 0 }?.let { f -> sample { f.inputStream() } }
                ?: entry.shot.cameraJpeg.takeIf { it.length() > 0 }?.let { f ->
                    sample { f.inputStream() }?.let { decoded ->
                        decoded.orientFromExif(f).also { oriented ->
                            if (oriented !== decoded) decoded.recycle()
                        }
                    }
                }
        }.getOrNull()
    }
}
