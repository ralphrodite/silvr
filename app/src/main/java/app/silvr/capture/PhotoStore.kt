package app.silvr.capture

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.File

class Photo(
    val uri: Uri,
    val name: String,
    val dateTaken: Long,
    val width: Int,
    val height: Int,
    val description: String?,
    /** A developed clip (`video/mp4` in Movies/Silvr) rather than a photo. */
    val isVideo: Boolean = false,
    /** A clip's length; 0 for a photo. */
    val durationMs: Long = 0L,
)

/**
 * Silvr's photos in the shared gallery, under Pictures/Silvr, and its developed clips, under
 * Movies/Silvr. No storage permission needed.
 */
class PhotoStore(private val context: Context) {
    private val resolver = context.contentResolver
    private val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val videos = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    private fun newEntry(shot: Shot, takenAt: Long) = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, "SILVR_${shot.id}.jpg")
        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/$FOLDER")
        put(MediaStore.Images.Media.DATE_TAKEN, takenAt)
        put(MediaStore.Images.Media.IS_PENDING, 1)
    }

    /**
     * [shot]'s gallery entry, made hidden (pending) while its develop renders: inserting it took
     * about 0.12 s on the POCO that the develop used to wait for after saving. [saveDeveloped]
     * fills and shows it; [abandon] removes it if the develop fails. Null if it can't be made.
     */
    fun reserve(shot: Shot, takenAt: Long): Uri? = runCatching { resolver.insert(collection, newEntry(shot, takenAt)) }.getOrNull()

    /** Removes a [reserve]d entry that never got its photo. */
    fun abandon(uri: Uri) {
        runCatching { resolver.delete(uri, null, null) }
    }

    /**
     * Puts a developed JPEG (negs already copied the camera's EXIF into it) in the gallery as
     * SILVR_<shot>.jpg, into the [reserved] entry when there is one. With [replace], that gallery
     * item is overwritten instead: developing a shot again replaces its photo rather than adding
     * another (a reserved entry is then removed).
     *
     * When [exifAlreadyWritten] is true, `negs` already emitted `ImageDescription`, `Software`,
     * and `Orientation = 1` in its single JPEG encode pass, so the expensive full-file
     * `ExifInterface.saveAttributes()` rewrite is skipped.
     */
    fun saveDeveloped(
        file: File,
        shot: Shot,
        takenAt: Long,
        description: String,
        replace: Uri? = null,
        reserved: Uri? = null,
        exifAlreadyWritten: Boolean = false,
    ): Uri? {
        val t0 = System.nanoTime()
        if (!exifAlreadyWritten) {
            // Fallback for non-negs JPEGs (e.g. direct camera JPEG saves): EXIF text is ASCII.
            runCatching {
                ExifInterface(file).apply {
                    setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, asciiExifDescription(description))
                    setAttribute(ExifInterface.TAG_SOFTWARE, EXIF_SOFTWARE)
                    setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
                    saveAttributes()
                }
            }
        }
        val t1 = System.nanoTime()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)

        if (replace != null && overwrite(replace, file, bounds, description)) {
            reserved?.let(::abandon)
            return replace
        }
        val t2 = System.nanoTime()

        val uri = reserved ?: runCatching { resolver.insert(collection, newEntry(shot, takenAt)) }.getOrNull() ?: return null
        return try {
            val t3 = System.nanoTime()
            resolver.openOutputStream(uri, "wt")?.use { out -> file.inputStream().use { it.copyTo(out) } } ?: error("can't write $uri")
            val t4 = System.nanoTime()
            resolver.update(
                uri,
                ContentValues().apply {
                    put(MediaStore.Images.Media.WIDTH, bounds.outWidth)
                    put(MediaStore.Images.Media.HEIGHT, bounds.outHeight)
                    put(MediaStore.Images.Media.DESCRIPTION, description)
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                },
                null, null,
            )
            val t5 = System.nanoTime()
            fun ms(a: Long, b: Long) = (b - a) / 1_000_000
            android.util.Log.i(
                "PhotoStore",
                "gallery: exif ${ms(t0, t1)}, size ${ms(t1, t2)}, insert ${ms(t2, t3)}, copy ${ms(t3, t4)} (${file.length() / 1024} KB), publish ${ms(t4, t5)} ms",
            )
            uri
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    private fun overwrite(uri: Uri, file: File, bounds: BitmapFactory.Options, description: String): Boolean = try {
        val out = resolver.openOutputStream(uri, "wt") ?: error("gone")
        out.use { o -> file.inputStream().use { it.copyTo(o) } }
        resolver.update(
            uri,
            ContentValues().apply {
                put(MediaStore.Images.Media.WIDTH, bounds.outWidth)
                put(MediaStore.Images.Media.HEIGHT, bounds.outHeight)
                put(MediaStore.Images.Media.DESCRIPTION, description)
            },
            null, null,
        )
        true
    } catch (e: Exception) {
        // The photo was deleted from the gallery or can't be written: save a new one.
        false
    }

    /** Keeps what the camera captured (the DNG, or its JPEG) in Pictures/Silvr/RAW. */
    fun saveOriginal(file: File, shot: Shot, takenAt: Long): Uri? {
        val dng = file.extension.equals("dng", ignoreCase = true)
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "SILVR_${shot.id}.${if (dng) "dng" else "jpg"}")
            put(MediaStore.Images.Media.MIME_TYPE, if (dng) "image/x-adobe-dng" else "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/$FOLDER/RAW")
            put(MediaStore.Images.Media.DATE_TAKEN, takenAt)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        return writeMediaEntry(values, file)
    }

    /** Saves a generated contact sheet JPEG into Pictures/Silvr. */
    fun saveContactSheet(file: File, title: String, takenAt: Long = System.currentTimeMillis()): Uri? {
        val safeTitle = title.trim().lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "sheet" }.take(24)
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "SILVR_SHEET_${safeTitle}_${takenAt / 1000}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/$FOLDER")
            put(MediaStore.Images.Media.DATE_TAKEN, takenAt)
            put(MediaStore.Images.Media.DESCRIPTION, title)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        return writeMediaEntry(values, file) {
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                put(MediaStore.Images.Media.WIDTH, bounds.outWidth)
                put(MediaStore.Images.Media.HEIGHT, bounds.outHeight)
            }
        }
    }

    private fun writeMediaEntry(values: ContentValues, file: File, onPublish: ContentValues.() -> Unit = {}): Uri? {
        val uri = runCatching { resolver.insert(collection, values) }.getOrNull() ?: return null
        return try {
            resolver.openOutputStream(uri, "wt")?.use { out -> file.inputStream().use { it.copyTo(out) } } ?: error("can't write $uri")
            val publish = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
                onPublish()
            }
            resolver.update(uri, publish, null, null)
            uri
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    fun recent(limit: Int = 200): List<Photo> {
        val out = ArrayList<Photo>()
        val projection = arrayOf(
            MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.WIDTH, MediaStore.Images.Media.HEIGHT, MediaStore.Images.Media.DESCRIPTION,
        )
        resolver.query(
            collection, projection,
            "${MediaStore.Images.Media.RELATIVE_PATH} = ? AND ${MediaStore.Images.Media.IS_PENDING} = 0",
            arrayOf("Pictures/$FOLDER/"),
            "${MediaStore.Images.Media.DATE_TAKEN} DESC",
        )?.use { c ->
            while (c.moveToNext() && out.size < limit) {
                out += Photo(
                    uri = ContentUris.withAppendedId(collection, c.getLong(0)),
                    name = c.getString(1).orEmpty(),
                    dateTaken = c.getLong(2),
                    width = c.getInt(3),
                    height = c.getInt(4),
                    description = c.getString(5),
                )
            }
        }
        return out
    }

    // region Clips (docs/plan-video-mode.md): the MP4 streams straight into its gallery entry.

    /**
     * [shot]'s gallery video entry, hidden (pending) while the clip develops: the encoder's muxer
     * writes into it through [openVideo], so publishing never needs a second copy of the MP4 on
     * disk. [publishVideo] shows it; [abandonVideo] removes it if the develop fails or is
     * cancelled. Null if MediaStore refuses it.
     */
    fun reserveVideo(shot: Shot, takenAt: Long): Uri? = reserveVideo("SILVR_${shot.id}.mp4", takenAt)

    /** A pending gallery video entry named [displayName] (the adb clip develop's, which has no shot). */
    fun reserveVideo(displayName: String, takenAt: Long): Uri? = runCatching {
        resolver.insert(
            videos,
            ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/$FOLDER")
                put(MediaStore.Video.Media.DATE_TAKEN, takenAt)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            },
        )
    }.getOrNull()

    /**
     * A read-write descriptor on a [reserveVideo]d entry, truncated, for `MediaMuxer(fd, …)`
     * (which needs it seekable and writable). The caller closes it after the muxer stops.
     */
    fun openVideo(uri: Uri): ParcelFileDescriptor? = runCatching { resolver.openFileDescriptor(uri, "rwt") }.getOrNull()

    /** Shows a [reserveVideo]d entry the muxer finished, with its size and length. False if MediaStore refused. */
    fun publishVideo(uri: Uri, width: Int, height: Int, durationMs: Long, description: String): Boolean = runCatching {
        resolver.update(
            uri,
            ContentValues().apply {
                put(MediaStore.Video.Media.WIDTH, width)
                put(MediaStore.Video.Media.HEIGHT, height)
                put(MediaStore.Video.Media.DURATION, durationMs)
                put(MediaStore.Video.Media.DESCRIPTION, description)
                put(MediaStore.Video.Media.IS_PENDING, 0)
            },
            null, null,
        ) > 0
    }.getOrDefault(false)

    /** Removes a [reserveVideo]d entry that never got its clip (or a pending one a killed develop left). */
    fun abandonVideo(uri: Uri) {
        runCatching { resolver.delete(uri, null, null) }
    }

    /** Silvr's developed clips in Movies/Silvr, newest first. */
    fun recentVideos(limit: Int = 200): List<Photo> {
        val out = ArrayList<Photo>()
        val projection = arrayOf(
            MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.DATE_TAKEN,
            MediaStore.Video.Media.WIDTH, MediaStore.Video.Media.HEIGHT, MediaStore.Video.Media.DESCRIPTION,
            MediaStore.Video.Media.DURATION,
        )
        runCatching {
            resolver.query(
                videos, projection,
                "${MediaStore.Video.Media.RELATIVE_PATH} = ? AND ${MediaStore.Video.Media.IS_PENDING} = 0",
                arrayOf("Movies/$FOLDER/"),
                "${MediaStore.Video.Media.DATE_TAKEN} DESC",
            )?.use { c ->
                while (c.moveToNext() && out.size < limit) {
                    out += Photo(
                        uri = ContentUris.withAppendedId(videos, c.getLong(0)),
                        name = c.getString(1).orEmpty(),
                        dateTaken = c.getLong(2),
                        width = c.getInt(3),
                        height = c.getInt(4),
                        description = c.getString(5),
                        isVideo = true,
                        durationMs = c.getLong(6),
                    )
                }
            }
        }
        return out
    }

    /** Silvr's photos and developed clips together, newest first: the camera's last-shot button. */
    fun recentMedia(limit: Int = 200): List<Photo> = newestFirst(recent(limit), recentVideos(limit), limit)

    // endregion

    companion object {
        const val FOLDER = "Silvr"
        const val EXIF_SOFTWARE = "Silvr (negs film engine)"

        /** EXIF ASCII sanitization for `ImageDescription` (replaces middle-dot separator with hyphen). */
        fun asciiExifDescription(description: String): String = description.replace('·', '-')

        /** [photos] and [clips] (each newest first) merged newest first, at most [limit]. */
        internal fun newestFirst(photos: List<Photo>, clips: List<Photo>, limit: Int): List<Photo> =
            (photos + clips).sortedByDescending { it.dateTaken }.take(limit.coerceAtLeast(0))
    }
}
