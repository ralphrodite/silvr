package app.silvr.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import app.silvr.capture.Shot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max

// Shot thumbnails: the cached tiles the roll grid and the contact sheet draw.

/** A tile's longer side: the roll grid's prints are about 90 dp wide (about 280 px on the POCO). */
private const val THUMB_PX = 320

/**
 * A shot whose info was written this long after it was taken was edited or developed again, and
 * MediaStore's own thumbnail of its photo may still show the old one.
 */
private const val CHANGED_AFTER_MS = 2 * 60 * 1000L

/** Shots edited in this process, so even edits made within [CHANGED_AFTER_MS] bypass MediaStore's thumbnail. */
private val editedShots: MutableSet<String> = ConcurrentHashMap.newKeySet()

internal fun markShotThumbnailEdited(shotId: String) {
    editedShots.add(shotId)
}

/**
 * Thumbnails by shot, revision and when the shot's info was last written (an edit saved in the
 * editor rewrites the photo in place, and the viewer's revisions start again at 0), up to 24 MB
 * (about 60 tiles at [THUMB_PX]).
 */
private val viewerThumbCache = object : android.util.LruCache<String, ImageBitmap>(24 * 1024 * 1024) {
    override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
}

@Composable
internal fun Thumb(shot: Shot, revision: Int, modifier: Modifier, modifiedAt: Long? = null) {
    val context = LocalContext.current
    val written = modifiedAt ?: remember(shot.id, revision) { shot.modifiedAt }
    val edited = shot.id in editedShots
    val cacheKey = "${shot.id}:$revision:$written:$edited"
    val bitmap by produceState<ImageBitmap?>(viewerThumbCache.get(cacheKey), cacheKey) {
        viewerThumbCache.get(cacheKey)?.let {
            value = it
            return@produceState
        }
        val decoded = withContext(Dispatchers.IO) {
            runCatching {
                val info = shot.read()
                val developed = info?.developed
                if (info?.clip != null) {
                    val file = when {
                        developed != null || info.error != null ->
                            shot.poster.takeIf { it.length() > 0 } ?: shot.viewfinder.takeIf { it.length() > 0 }
                        else ->
                            shot.viewfinder.takeIf { it.length() > 0 } ?: shot.poster.takeIf { it.length() > 0 }
                    }
                    file?.let(::decodeThumbFile)
                        ?: developed?.let { context.contentResolver.loadThumbnail(it, android.util.Size(THUMB_PX, THUMB_PX), null).asImageBitmap() }
                } else {
                    val changed = revision > 0 || edited || (info != null && written > info.takenAt + CHANGED_AFTER_MS)
                    when {
                        developed != null && changed -> {
                            val resampled = runCatching {
                                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                context.contentResolver.openInputStream(developed)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                                var sample = 1
                                while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= THUMB_PX) sample *= 2
                                context.contentResolver.openInputStream(developed)?.use {
                                    BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
                                }
                            }.getOrNull()
                            (resampled ?: context.contentResolver.loadThumbnail(developed, android.util.Size(THUMB_PX, THUMB_PX), null)).asImageBitmap()
                        }
                        developed != null -> context.contentResolver.loadThumbnail(developed, android.util.Size(THUMB_PX, THUMB_PX), null).asImageBitmap()
                        else -> shot.viewfinder.takeIf { it.length() > 0 }?.let(::decodeThumbFile)
                    }
                }
            }.getOrNull()
        }
        if (decoded != null) {
            viewerThumbCache.put(cacheKey, decoded)
            value = decoded
        }
    }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
        bitmap?.let { Image(it, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
    }
}

private fun decodeThumbFile(file: File): ImageBitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= THUMB_PX) sample *= 2
    return BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
}
