package app.silvr.ui

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.exifinterface.media.ExifInterface
import app.silvr.capture.ClipMeta
import app.silvr.capture.Shot
import app.silvr.capture.ShotInfo
import app.silvr.capture.readShotExposure
import app.silvr.film.FILM_MAKERS
import app.silvr.film.Recipe
import app.silvr.film.VideoStocks
import app.silvr.ui.expressive.ListGroup
import app.silvr.ui.expressive.ListRow
import app.silvr.ui.expressive.SilvrHistogramSpark
import app.silvr.ui.expressive.SilvrSheet
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

// The viewer's details sheet and metadata formatting (docs/plan-ui-rebuild-m3-expressive.md,
// docs/plan-video-mode.md Step 3): film recipe, exposure, clip specs, file facts, and histogram.

internal const val DEFAULT_CLIP_CODEC = "HEVC (H.265)"

internal class FileFacts(
    val width: Int,
    val height: Int,
    val bytes: Long,
    val exposure: String?,
    val iso: Int?,
    val histogram: FloatArray?,
    val exposureNs: Long? = null,
    /** The developed photo was deleted from the gallery and waits in its trash. */
    val inGalleryTrash: Boolean = false,
    /** The gallery row no longer exists and cannot be opened (deleted outside Silvr). */
    val galleryMissing: Boolean = false,
)

internal data class ClipFacts(
    val width: Int = 0,
    val height: Int = 0,
    val bytes: Long = 0L,
    val durationMs: Long = 0L,
    val fps: Int = 0,
    val bitrateBps: Int = 0,
    val codec: String = DEFAULT_CLIP_CODEC,
    val hasAudio: Boolean = false,
    val inGalleryTrash: Boolean = false,
    val galleryMissing: Boolean = false,
)

internal data class DetailsRow(
    val title: String,
    val value: String,
    val symbol: Symbol,
)

internal data class FileRowDisplay(
    val title: String,
    val description: String?,
    val showOpenInPhotos: Boolean,
)

internal data class ClipDetailsModel(
    val headerSummary: String,
    val filmRows: List<DetailsRow>,
    val videoRows: List<DetailsRow>,
    val fileRow: FileRowDisplay?,
)

/** Date and time for the viewer top bar: "Today · 18:42", "Yesterday · 09:05", "14 May · 20:15". */
internal fun viewerDateTime(
    millis: Long,
    nowMillis: Long = System.currentTimeMillis(),
    locale: Locale = Locale.getDefault(),
    timeZone: TimeZone = TimeZone.getDefault(),
): String {
    val day = formatDay(millis, nowMillis, locale, timeZone)
    val time = SimpleDateFormat("HH:mm", locale).apply { this.timeZone = timeZone }.format(Date(millis))
    return "$day · $time"
}

/** Strips maker prefix and "Professional " for compact display in the viewer subtitle. */
internal fun shortFilmOrPaperName(name: String): String {
    val trimmed = name.trim()
    val first = trimmed.substringBefore(' ')
    val withoutMaker = if (' ' in trimmed && first.lowercase() in FILM_MAKERS) trimmed.substringAfter(' ') else trimmed
    return withoutMaker
        .replace("Professional ", "")
        .replace("(", "")
        .replace(")", "")
        .trim()
}

/**
 * Compact viewer subtitle under date and time: film, paper (for prints, omitted for slide scans),
 * and capture mode ("Portra 400 · Endura Premier · RAW HDR", "Ektachrome 100 · RAW").
 */
internal fun viewerSubtitle(
    filmName: String,
    paperName: String?,
    captureLabel: String,
    isPositive: Boolean,
): String = listOfNotNull(
    shortFilmOrPaperName(filmName).takeIf { it.isNotEmpty() },
    paperName?.takeIf { !isPositive && it.isNotBlank() }?.let(::shortFilmOrPaperName)?.takeIf { it.isNotEmpty() },
    captureLabel.takeIf { it.isNotBlank() },
).joinToString(" · ")

/** Tabular EXIF one-liner below the viewer photo: "1/125 · ISO 100 · Main 1×". */
internal fun viewerExifSummary(exposureNs: Long?, iso: Int?, optics: String): String {
    val shutter = exposureNs?.let(::formatShutter) ?: "–"
    val isoText = iso?.let { "ISO $it" } ?: "ISO –"
    return "$shutter · $isoText · $optics"
}

/** Human-readable file size in bytes, KB, MB, or GB; empty when unknown (<= 0). */
internal fun formatFileSize(bytes: Long): String = when {
    bytes <= 0L -> ""
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> "%.0f KB".format(Locale.US, bytes / 1024.0)
    bytes < 1024L * 1024L * 1024L -> "%.1f MB".format(Locale.US, bytes / (1024.0 * 1024.0))
    else -> "%.1f GB".format(Locale.US, bytes / (1024.0 * 1024.0 * 1024.0))
}

/** Human-readable video bitrate in kbps or Mbps; empty when unknown (<= 0). */
internal fun formatBitrate(bps: Int): String = when {
    bps <= 0 -> ""
    bps < 1_000_000 -> "${bps / 1_000} kbps"
    else -> "%.1f Mbps".format(Locale.US, bps / 1_000_000.0)
}

/** Compact summary of non-default recipe adjustments for the Details sheet, or null when unedited. */
internal fun recipeEditSummary(recipe: Recipe): String? {
    val parts = buildList {
        if (abs(recipe.rating) >= 0.05f) add("${formatEv(recipe.rating)} EV")
        if (abs(recipe.printWarmth) >= 0.5f) add("warmth ${recipe.printWarmth.roundToInt()}")
        if (abs(recipe.printTint) >= 0.5f) add("tint ${recipe.printTint.roundToInt()}")
        if (abs(recipe.grain - 1f) >= 0.05f) add("grain ${(recipe.grain * 100).roundToInt()}%")
        if (abs(recipe.halation - 1f) >= 0.05f) add("halation ${(recipe.halation * 100).roundToInt()}%")
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

/** Pure File row presentation for a photo, handling gallery trash and removed rows cleanly. */
internal fun photoFileRow(
    width: Int,
    height: Int,
    bytes: Long,
    inGalleryTrash: Boolean,
    galleryMissing: Boolean,
    hasDevelopedUri: Boolean,
): FileRowDisplay? {
    val dims = if (width > 0 && height > 0) "$width × $height" else null
    val sizeText = formatFileSize(bytes).takeIf { it.isNotEmpty() }
    val details = listOfNotNull(dims, sizeText).joinToString(" · ").takeIf { it.isNotEmpty() }
    return when {
        inGalleryTrash -> FileRowDisplay(
            title = "In the gallery's trash",
            description = details,
            showOpenInPhotos = false,
        )
        galleryMissing -> FileRowDisplay(
            title = "Removed from gallery",
            description = details,
            showOpenInPhotos = false,
        )
        details != null || hasDevelopedUri -> FileRowDisplay(
            title = "Developed JPEG",
            description = details,
            showOpenInPhotos = hasDevelopedUri,
        )
        else -> null
    }
}

/** Pure File row presentation for a clip (developing RAW, developed MP4, or trashed/removed). */
internal fun clipFileRow(
    bytes: Long,
    inGalleryTrash: Boolean,
    galleryMissing: Boolean,
    hasDevelopedUri: Boolean,
): FileRowDisplay? {
    val sizeText = formatFileSize(bytes).takeIf { it.isNotEmpty() }
    return when {
        inGalleryTrash -> FileRowDisplay(
            title = "In the gallery's trash",
            description = sizeText,
            showOpenInPhotos = false,
        )
        galleryMissing -> FileRowDisplay(
            title = "Removed from gallery",
            description = sizeText,
            showOpenInPhotos = false,
        )
        hasDevelopedUri -> FileRowDisplay(
            title = "Developed MP4",
            description = sizeText,
            showOpenInPhotos = true,
        )
        sizeText != null -> FileRowDisplay(
            title = "RAW clip",
            description = sizeText,
            showOpenInPhotos = false,
        )
        else -> null
    }
}

/** Pure Details sheet rows for a video clip, preferring stored [ClipMeta] and using [facts] only for gaps. */
internal fun buildClipDetails(
    info: ShotInfo,
    clip: ClipMeta,
    facts: ClipFacts?,
    filmName: String,
    paperName: String?,
    isPositive: Boolean,
    hasDeveloped: Boolean = info.developed != null,
): ClipDetailsModel {
    val durationMs = clip.lengthMs.takeIf { it > 0L } ?: (facts?.durationMs ?: 0L)
    val fps = clip.fps.takeIf { it > 0 } ?: (facts?.fps ?: 0)
    val (width, height) = when {
        clip.outputWidth > 0 && clip.outputHeight > 0 -> clip.outputWidth to clip.outputHeight
        facts != null && facts.width > 0 && facts.height > 0 -> facts.width to facts.height
        else -> clip.outputSize()
    }
    val bitrateBps = facts?.bitrateBps?.takeIf { it > 0 }
        ?: if (width > 0 && height > 0 && fps > 0) VideoStocks.bitrateFor(width, height, fps) else clip.videoBitrate()
    val codec = facts?.codec?.takeIf { it.isNotBlank() } ?: DEFAULT_CLIP_CODEC
    val hasAudio = clip.hasAudio || (facts?.hasAudio == true)
    val durationText = formatClipDuration(durationMs) ?: "–"
    val fpsText = if (fps > 0) "$fps fps" else "–"
    val resolutionText = if (width > 0 && height > 0) "$width × $height" else "–"
    val bitrateText = formatBitrate(bitrateBps).ifEmpty { "–" }
    val audioText = if (hasAudio) "AAC · 48 kHz stereo" else "Muted"

    val headerSummary = listOfNotNull(
        durationText.takeIf { it != "–" },
        fpsText.takeIf { it != "–" },
        resolutionText.takeIf { it != "–" },
    ).joinToString(" · ").ifEmpty { "Video clip" }

    val filmRows = listOf(
        DetailsRow("Film", filmName, Symbol.FilmRoll),
        DetailsRow(
            title = if (isPositive) "Scan" else "Print",
            value = if (isPositive) "Scanned transparency" else paperName ?: "Default print paper",
            symbol = Symbol.Paper,
        ),
        DetailsRow("Gate", clip.gate.label, Symbol.Cinema),
        DetailsRow("Aspect", clip.aspect.label, Symbol.Crop),
    )
    val videoRows = listOf(
        DetailsRow("Duration", durationText, Symbol.Videocam),
        DetailsRow("Frame rate", fpsText, Symbol.Videocam),
        DetailsRow("Resolution", resolutionText, Symbol.Crop),
        DetailsRow("Codec", codec, Symbol.Cinema),
        DetailsRow("Bitrate", bitrateText, Symbol.Raw),
        DetailsRow("Audio", audioText, Symbol.Sound),
    )
    val fileRow = clipFileRow(
        bytes = facts?.bytes ?: 0L,
        inGalleryTrash = facts?.inGalleryTrash == true,
        galleryMissing = facts?.galleryMissing == true,
        hasDevelopedUri = hasDeveloped,
    )
    return ClipDetailsModel(
        headerSummary = headerSummary,
        filmRows = filmRows,
        videoRows = videoRows,
        fileRow = fileRow,
    )
}

@Composable
internal fun ViewerDetailsSheet(
    info: ShotInfo,
    facts: FileFacts?,
    filmName: String,
    paperName: String?,
    isPositive: Boolean,
    captureLabel: String,
    hasRaw: Boolean,
    optics: String,
    frameNumber: Int,
    totalFrames: Int,
    onOpenInPhotos: (() -> Unit)?,
    onDismiss: () -> Unit,
    clipFacts: ClipFacts? = null,
) {
    val clip = info.clip
    if (clip != null) {
        ClipDetailsSheetContent(
            info = info,
            clip = clip,
            clipFacts = clipFacts,
            filmName = filmName,
            paperName = paperName,
            isPositive = isPositive,
            frameNumber = frameNumber,
            totalFrames = totalFrames,
            onOpenInPhotos = onOpenInPhotos,
            onDismiss = onDismiss,
        )
        return
    }
    val editSummary = recipeEditSummary(info.recipe)
    val fileRow = photoFileRow(
        width = facts?.width ?: 0,
        height = facts?.height ?: 0,
        bytes = facts?.bytes ?: 0L,
        inGalleryTrash = facts?.inGalleryTrash == true,
        galleryMissing = facts?.galleryMissing == true,
        hasDevelopedUri = info.developed != null,
    )
    val openInPhotos = onOpenInPhotos.takeIf { facts != null && fileRow?.showOpenInPhotos == true }
    val filmRows = if (editSummary != null) 4 else 3
    val fileRows = (if (fileRow != null) 1 else 0) + (if (openInPhotos != null) 1 else 0)

    val scheme = MaterialTheme.colorScheme
    SilvrSheet(
        title = "Details",
        onDismiss = onDismiss,
        note = "$frameNumber / $totalFrames",
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = SilvrSize.SheetMaxHeight)
                .verticalScroll(rememberScrollState())
                .padding(bottom = Space.x4),
            verticalArrangement = Arrangement.spacedBy(Space.x3),
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = SilvrShape.LargeIncreased,
                color = scheme.surfaceContainer,
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(Space.x4),
                    verticalArrangement = Arrangement.spacedBy(Space.x2),
                ) {
                    Text(
                        viewerDateTime(info.takenAt),
                        color = scheme.onSurface,
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        viewerExifSummary(facts?.exposureNs, facts?.iso, optics),
                        color = scheme.onSurfaceVariant,
                        style = Silvr.tabular.small,
                    )
                    facts?.histogram?.let { bins ->
                        SilvrHistogramSpark(
                            bins = resampleBins(bins, 48),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(SilvrSize.DetailsHistogramHeight)
                                .padding(top = Space.x1),
                            color = scheme.onSurface.copy(alpha = 0.78f),
                            trackColor = scheme.onSurface.copy(alpha = 0.14f),
                        )
                    }
                }
            }

            ListGroup(count = filmRows, title = "Film and print") { index, shape ->
                when (index) {
                    0 -> ListRow(
                        title = "Film",
                        shape = shape,
                        description = filmName,
                        leading = Symbol.FilmRoll,
                    )
                    1 -> ListRow(
                        title = if (isPositive) "Scan" else "Print",
                        shape = shape,
                        description = if (isPositive) "Scanned transparency" else paperName ?: "Default print paper",
                        leading = Symbol.Paper,
                    )
                    2 -> ListRow(
                        title = "Capture",
                        shape = shape,
                        description = "$captureLabel · ${info.recipe.format.label} · ${info.recipe.aspect.label}",
                        leading = if (hasRaw) Symbol.Raw else Symbol.PhotoCamera,
                    )
                    else -> ListRow(
                        title = "Edits",
                        shape = shape,
                        description = editSummary,
                        leading = Symbol.Edit,
                    )
                }
            }

            if (fileRows > 0) {
                ListGroup(count = fileRows, title = "File") { index, shape ->
                    if (fileRow != null && index == 0) {
                        ListRow(
                            title = fileRow.title,
                            shape = shape,
                            description = fileRow.description,
                            leading = Symbol.Storage,
                        )
                    } else if (openInPhotos != null) {
                        ListRow(
                            title = "Open in Photos",
                            shape = shape,
                            leading = Symbol.Photo,
                            onClick = {
                                onDismiss()
                                openInPhotos()
                            },
                            trailing = {
                                Icon(
                                    painterResource(Symbol.ChevronForward.res),
                                    contentDescription = null,
                                    tint = scheme.onSurfaceVariant,
                                    modifier = Modifier.size(SilvrSize.IconSmall),
                                )
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ClipDetailsSheetContent(
    info: ShotInfo,
    clip: ClipMeta,
    clipFacts: ClipFacts?,
    filmName: String,
    paperName: String?,
    isPositive: Boolean,
    frameNumber: Int,
    totalFrames: Int,
    onOpenInPhotos: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val model = buildClipDetails(info, clip, clipFacts, filmName, paperName, isPositive)
    val fileRow = model.fileRow
    val openInPhotos = onOpenInPhotos.takeIf { clipFacts != null && fileRow?.showOpenInPhotos == true }
    val fileRows = (if (fileRow != null) 1 else 0) + (if (openInPhotos != null) 1 else 0)

    val scheme = MaterialTheme.colorScheme
    SilvrSheet(
        title = "Details",
        onDismiss = onDismiss,
        note = "$frameNumber / $totalFrames",
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = SilvrSize.SheetMaxHeight)
                .verticalScroll(rememberScrollState())
                .padding(bottom = Space.x4),
            verticalArrangement = Arrangement.spacedBy(Space.x3),
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = SilvrShape.LargeIncreased,
                color = scheme.surfaceContainer,
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(Space.x4),
                    verticalArrangement = Arrangement.spacedBy(Space.x2),
                ) {
                    Text(
                        viewerDateTime(info.takenAt),
                        color = scheme.onSurface,
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        model.headerSummary,
                        color = scheme.onSurfaceVariant,
                        style = Silvr.tabular.small,
                    )
                    info.error?.let { err ->
                        Text(
                            err,
                            color = SilvrColors.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }

            ListGroup(count = model.filmRows.size, title = "Film and print") { index, shape ->
                val row = model.filmRows[index]
                ListRow(
                    title = row.title,
                    shape = shape,
                    description = row.value,
                    leading = row.symbol,
                )
            }

            ListGroup(count = model.videoRows.size, title = "Video") { index, shape ->
                val row = model.videoRows[index]
                ListRow(
                    title = row.title,
                    shape = shape,
                    description = row.value,
                    leading = row.symbol,
                )
            }

            if (fileRows > 0) {
                ListGroup(count = fileRows, title = "File") { index, shape ->
                    if (fileRow != null && index == 0) {
                        ListRow(
                            title = fileRow.title,
                            shape = shape,
                            description = fileRow.description,
                            leading = Symbol.Storage,
                        )
                    } else if (openInPhotos != null) {
                        ListRow(
                            title = "Open in Photos",
                            shape = shape,
                            leading = Symbol.Photo,
                            onClick = {
                                onDismiss()
                                openInPhotos()
                            },
                            trailing = {
                                Icon(
                                    painterResource(Symbol.ChevronForward.res),
                                    contentDescription = null,
                                    tint = scheme.onSurfaceVariant,
                                    modifier = Modifier.size(SilvrSize.IconSmall),
                                )
                            },
                        )
                    }
                }
            }
        }
    }
}

private data class MediaStoreRow(
    val exists: Boolean,
    val bytes: Long,
    val inGalleryTrash: Boolean,
)

/**
 * Queries [uri]'s byte size and trash state, including trashed rows on Android 11+ (a plain
 * query skips `IS_TRASHED = 1` rows, hiding the size of a photo or clip in the gallery's trash).
 */
private fun queryMediaRow(resolver: ContentResolver, uri: Uri): MediaStoreRow {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val args = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        val projection = arrayOf(MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.IS_TRASHED)
        val queried = runCatching {
            resolver.query(uri, projection, args, null)?.use { c ->
                if (c.moveToFirst()) {
                    MediaStoreRow(
                        exists = true,
                        bytes = c.getLong(0).coerceAtLeast(0L),
                        inGalleryTrash = c.getInt(1) == 1,
                    )
                } else {
                    MediaStoreRow(exists = false, bytes = 0L, inGalleryTrash = false)
                }
            }
        }.getOrNull()
        if (queried != null) return queried
    }
    return runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                MediaStoreRow(exists = true, bytes = c.getLong(0).coerceAtLeast(0L), inGalleryTrash = false)
            } else {
                MediaStoreRow(exists = false, bytes = 0L, inGalleryTrash = false)
            }
        }
    }.getOrNull() ?: MediaStoreRow(exists = false, bytes = 0L, inGalleryTrash = false)
}

/** Whether [uri] is currently in Android's gallery trash (Android 11+). */
internal fun isUriInGalleryTrash(resolver: ContentResolver, uri: Uri): Boolean =
    queryMediaRow(resolver, uri).inGalleryTrash

internal fun fileFacts(context: Context, shot: Shot, uri: Uri?): FileFacts {
    val resolver = context.contentResolver
    val row = uri?.let { queryMediaRow(resolver, it) }
    var openedUri = false
    val exif = uri?.let {
        runCatching {
            resolver.openInputStream(it)?.use { stream ->
                openedUri = true
                ExifInterface(stream)
            }
        }.getOrNull()
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    if (uri != null) {
        runCatching {
            resolver.openInputStream(uri)?.use { stream ->
                openedUri = true
                BitmapFactory.decodeStream(stream, null, bounds)
            }
        }
    }
    if (bounds.outWidth <= 0 && shot.viewfinder.length() > 0) {
        runCatching { BitmapFactory.decodeFile(shot.viewfinder.path, bounds) }
    }
    val exposure = runCatching { readShotExposure(shot, exif) }.getOrNull()
    val time = exposure?.exposureSec
    val shutter = time?.let { if (it >= 0.5) "%.1f s".format(it) else "1/${(1 / it).roundToInt()} s" }
    val iso = exposure?.iso
    val sampleBitmap = uri?.let {
        runCatching {
            resolver.openInputStream(it)?.use { stream ->
                openedUri = true
                val opts = BitmapFactory.Options().apply { inSampleSize = max(1, max(bounds.outWidth, bounds.outHeight) / 160) }
                BitmapFactory.decodeStream(stream, null, opts)
            }
        }.getOrNull()
    } ?: shot.viewfinder.takeIf { it.length() > 0 }?.let { vf ->
        runCatching { BitmapFactory.decodeFile(vf.path, BitmapFactory.Options().apply { inSampleSize = 4 }) }.getOrNull()
    }
    val hist = sampleBitmap?.let { bmp ->
        runCatching { computeHistogram(bmp) }.getOrNull().also { bmp.recycle() }
    }
    val inTrash = row?.inGalleryTrash == true
    val missing = uri != null && row?.exists == false && !openedUri
    return FileFacts(
        width = bounds.outWidth.coerceAtLeast(0),
        height = bounds.outHeight.coerceAtLeast(0),
        bytes = row?.bytes ?: 0L,
        exposure = shutter,
        iso = iso,
        histogram = hist,
        exposureNs = time?.let { (it * 1e9).toLong() },
        inGalleryTrash = inTrash,
        galleryMissing = missing,
    )
}

/**
 * Reads file size, trash state, and any missing video metadata for a clip. Prefers stored
 * [ClipMeta] fields and opens [MediaMetadataRetriever] only for a developed URI to read fields
 * [ClipMeta] does not store (such as encoded bitrate, or dimensions/duration/fps if missing).
 */
internal fun clipFileFacts(context: Context, shot: Shot, info: ShotInfo): ClipFacts {
    val clip = info.clip ?: return ClipFacts()
    val uri = info.developed
    if (uri == null) {
        val (outW, outH) = clip.outputSize()
        return ClipFacts(
            width = outW,
            height = outH,
            bytes = shot.clipRawBytes,
            durationMs = clip.lengthMs,
            fps = clip.fps,
            bitrateBps = clip.videoBitrate(),
            codec = DEFAULT_CLIP_CODEC,
            hasAudio = clip.hasAudio,
        )
    }
    val resolver = context.contentResolver
    val row = queryMediaRow(resolver, uri)
    var width = clip.outputWidth
    var height = clip.outputHeight
    var durationMs = clip.lengthMs
    var fps = clip.fps
    var bitrateBps = 0
    var hasAudio = clip.hasAudio
    var openedRetriever = false

    val needsRetriever = !row.inGalleryTrash && (
        bitrateBps <= 0 || width <= 0 || height <= 0 || durationMs <= 0L || fps <= 0
    )
    if (needsRetriever) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            openedRetriever = true
            if (bitrateBps <= 0) {
                bitrateBps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            }
            if (width <= 0 || height <= 0) {
                val rw = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val rh = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                if (rw > 0 && rh > 0) {
                    if (rot == 90 || rot == 270) {
                        width = rh
                        height = rw
                    } else {
                        width = rw
                        height = rh
                    }
                }
            }
            if (durationMs <= 0L) {
                durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            }
            if (fps <= 0) {
                fps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull()?.roundToInt()?.coerceAtLeast(0) ?: 0
            }
            if (!hasAudio) {
                hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)?.equals("yes", ignoreCase = true) == true
            }
        } catch (_: Exception) {
        } finally {
            runCatching { retriever.release() }
        }
    }
    if (width <= 0 || height <= 0) {
        val fallback = clip.outputSize()
        width = fallback.first
        height = fallback.second
    }
    if (bitrateBps <= 0 && width > 0 && height > 0 && fps > 0) {
        bitrateBps = VideoStocks.bitrateFor(width, height, fps)
    }
    val missing = !row.exists && !openedRetriever
    return ClipFacts(
        width = width,
        height = height,
        bytes = row.bytes,
        durationMs = durationMs,
        fps = fps,
        bitrateBps = bitrateBps,
        codec = DEFAULT_CLIP_CODEC,
        hasAudio = hasAudio,
        inGalleryTrash = row.inGalleryTrash,
        galleryMissing = missing,
    )
}

private fun computeHistogram(bitmap: Bitmap): FloatArray {
    val bins = IntArray(64)
    val w = bitmap.width
    val h = bitmap.height
    val pixels = IntArray(w * h)
    bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
    for (p in pixels) {
        val r = (p ushr 16) and 0xFF
        val g = (p ushr 8) and 0xFF
        val b = p and 0xFF
        val y = (0.2126f * r + 0.7152f * g + 0.0722f * b).roundToInt().coerceIn(0, 255)
        bins[(y * 63) / 255]++
    }
    val peak = bins.maxOrNull()?.takeIf { it > 0 } ?: 1
    return FloatArray(64) { i -> bins[i].toFloat() / peak }
}
