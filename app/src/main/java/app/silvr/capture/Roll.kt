package app.silvr.capture

import android.content.Context
import android.net.Uri
import app.silvr.film.Recipe
import app.silvr.film.SceneInputs
import app.silvr.film.VideoAspect
import app.silvr.film.VideoGate
import app.silvr.film.VideoStocks
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One photo on the roll: what the camera captured (a DNG, and the camera's own JPEG) and
 * how to develop it. Lives in app storage so it can be developed again; the developed
 * JPEG goes to the gallery.
 */
class Shot(val dir: File) {
    val id: String get() = dir.name
    val raw: File get() = File(dir, "raw.dng")
    val cameraJpeg: File get() = File(dir, "camera.jpg")
    /**
     * The RAW HDR reference frame as captured, which negs writes here before it replaces [raw]
     * with its merge. Only there while a merge is unrecorded: a failed one, or one the app died in.
     */
    val unmergedRaw: File get() = File(dir, "raw.unmerged.dng")
    /** The viewfinder's frame at the shutter (what you saw): the first thumbnail, and the colour-match reference. */
    val viewfinder: File get() = File(dir, "viewfinder.jpg")
    private val info: File get() = File(dir, "shot.json")

    /** A clip's RAW frames as recorded (`.slvraw` v3); deleted once its MP4 is published. */
    val rawClip: File get() = File(dir, "raw.slvraw")
    /** A clip's sound as recorded (48 kHz stereo 16-bit PCM); deleted with [rawClip]. */
    val audioPcm: File get() = File(dir, "audio.pcm")
    /** A clip's developed first frame, cropped like the MP4: its tile once developed. */
    val poster: File get() = File(dir, "poster.jpg")

    /** Whether this is a video clip rather than a photo (its info carries [ClipMeta]). */
    val isClip: Boolean get() = read()?.clip != null

    /** Whether a clip still keeps the RAW frames it develops from. */
    val hasRawClip: Boolean get() = rawClip.length() > 0

    /**
     * Whether a clip's RAW file holds at least one complete frame: false for a missing file, one
     * with only its header, or one cut off inside its first frame. Reads the frame records.
     */
    fun hasRawFrames(): Boolean =
        hasRawClip && runCatching { ClipReader(rawClip).use { it.frames.isNotEmpty() } }.getOrDefault(false)

    /** Bytes a clip's recording takes (RAW frames and sound): what deleting them frees. */
    val clipRawBytes: Long get() = rawClip.length() + audioPcm.length()

    /** Deletes a clip's RAW frames and sound, keeping its info and poster. Returns the bytes freed. */
    fun removeClipRaw(): Long {
        var freed = 0L
        for (f in listOf(rawClip, audioPcm)) {
            val bytes = f.length()
            if (f.delete()) freed += bytes
        }
        return freed
    }

    /** When the shot's info was last written (an edit, a develop, a favourite); 0 if never. */
    val modifiedAt: Long get() = info.lastModified()

    /** What negs develops: the RAW when there is one, otherwise the camera's JPEG. */
    val source: File? get() = raw.takeIf { it.length() > 0 } ?: cameraJpeg.takeIf { it.length() > 0 }

    val hasRaw: Boolean get() = raw.length() > 0

    /** What [recipe] develops: the camera's JPEG when it asks for it, otherwise [source]. */
    fun input(recipe: app.silvr.film.Recipe): File? =
        if (recipe.fromCameraJpeg && cameraJpeg.length() > 0) cameraJpeg else source

    /**
     * DNG `BaselineExposure` (tag `0xC62A`) for [raw], preferring the value cached on [info] so
     * editor scrubs avoid re-opening the DNG header, plus the [ShotInfo.sensorGainEv] the RAW lacks.
     */
    fun rawBaselineExposureEv(info: ShotInfo? = read()): Float =
        if (hasRaw) (info?.baselineExposureEv ?: (readDngBaselineExposure(raw) ?: 0f)) + (info?.sensorGainEv ?: 0f) else 0f

    /** The RAW's colour and size a develop needs (Lab white balance, scan size); null without a readable RAW. */
    fun rawFacts(): app.silvr.film.DngFacts? = if (hasRaw) readDngFacts(raw) else null

    /** Bytes the shot takes in app storage. */
    val sizeBytes: Long get() = dir.listFiles()?.sumOf { it.length() } ?: 0L

    /** Bytes its RAW files (the DNG and any brackets) take. */
    val rawBytes: Long get() = dir.listFiles { f -> f.extension.equals("dng", true) }?.sumOf { it.length() } ?: 0L

    /**
     * Deletes the shot's RAW files, keeping its settings and camera JPEG (if any) so it can still
     * be developed from the JPEG. Returns the bytes freed.
     */
    fun removeRaw(): Long {
        var freed = 0L
        dir.listFiles { f -> f.extension.equals("dng", true) }?.forEach { freed += it.length(); it.delete() }
        return freed
    }

    fun read(): ShotInfo? {
        val f = info
        val key = dir.absolutePath
        val fastMtime = f.lastModified()
        val fastLen = f.length()
        if (fastLen <= 0L) {
            INFO_CACHE.remove(key)
            return null
        }
        INFO_CACHE[key]?.let { cached ->
            if (cached.mtime == fastMtime && cached.len == fastLen) return cached.info
        }
        return synchronized(lock) {
            val mtime = f.lastModified()
            val len = f.length()
            if (len <= 0L) {
                INFO_CACHE.remove(key)
                return@synchronized null
            }
            INFO_CACHE[key]?.let { cached ->
                if (cached.mtime == mtime && cached.len == len) return@synchronized cached.info
            }
            val parsed = runCatching { ShotInfo.fromJson(JSONObject(f.readText())) }.getOrNull()
            if (parsed != null) {
                putCached(key, mtime, len, parsed)
            } else {
                INFO_CACHE.remove(key)
            }
            parsed
        }
    }

    /** Writes [value] whole; use [update] to change some fields of the info as it is now. */
    fun write(value: ShotInfo) = synchronized(lock) { writeLocked(value) }

    /**
     * Changes this shot's info as it is now: reads it, applies [change] and writes it back under
     * the shot's lock, so writers on other threads (a favourite on Main, a develop on IO, an
     * editor save) don't overwrite each other's fields. Null when there is no info to read.
     */
    fun update(change: (ShotInfo) -> ShotInfo): ShotInfo? = synchronized(lock) {
        val current = read() ?: return null
        change(current).also(::writeLocked)
    }

    /** Deletes the shot folder under its lock so a concurrent [read] cannot repopulate [INFO_CACHE]. */
    internal fun deleteDir(): Boolean = synchronized(lock) {
        INFO_CACHE.remove(dir.absolutePath)
        val ok = dir.deleteRecursively()
        INFO_CACHE.remove(dir.absolutePath)
        ok
    }

    private val lock: Any get() = LOCKS.getOrPut(dir.absolutePath) { Any() }

    private fun writeLocked(value: ShotInfo) {
        val key = dir.absolutePath
        val temp = File(dir, "shot.json.tmp")
        temp.writeText(value.toJson().toString(1))
        // Invalidate before rename so no concurrent lock-free read hits stale data on equal (mtime, len).
        INFO_CACHE.remove(key)
        if (!temp.renameTo(info)) {
            info.delete()
            temp.renameTo(info)
        }
        // Write-through: keeps cache fresh even when two writes share the same filesystem mtime tick.
        putCached(key, info.lastModified(), info.length(), value)
    }

    internal companion object {
        /** One lock per shot folder, shared by every [Shot] object made for it. */
        val LOCKS = java.util.concurrent.ConcurrentHashMap<String, Any>()

        private class CachedInfo(val mtime: Long, val len: Long, val info: ShotInfo)

        private const val MAX_INFO_CACHE = 512
        private val INFO_CACHE = java.util.concurrent.ConcurrentHashMap<String, CachedInfo>()

        private fun putCached(key: String, mtime: Long, len: Long, info: ShotInfo) {
            if (INFO_CACHE.size >= MAX_INFO_CACHE && !INFO_CACHE.containsKey(key)) {
                INFO_CACHE.clear()
            }
            INFO_CACHE[key] = CachedInfo(mtime, len, info)
        }

        internal fun invalidateCache(dir: File) {
            INFO_CACHE.remove(dir.absolutePath)
        }

        internal fun clearCacheForTest() {
            INFO_CACHE.clear()
        }
    }
}

/**
 * Scene metering and pre-film tonal snapshot captured at shutter press so the Editor's Film
 * Advisor has full hardware telemetry (EV100, calibrated Kelvin/tint, faces, focus distance,
 * dynamic range) without re-estimating from scratch.
 */
data class ShotScene(
    val ev100: Float,
    val ambientKelvin: Int? = null,
    val offPlanckianTint: Float = 0f,
    val kelvinJitter: Float = 0f,
    val faceCount: Int = 0,
    val focusDiopters: Float? = null,
    val dynamicRangeEv: Float = 4.2f,
    val highlightFraction: Float = 0f,
    val shadowFraction: Float = 0f,
    val meanChroma: Float = 0.14f,
    val wbLocked: Boolean = false,
    /** False when only Camera2 telemetry was available (e.g. live viewfinder advisor was off). */
    val toneMeasured: Boolean = true,
) {
    fun toSceneInputs(): SceneInputs = SceneInputs(
        ev100 = ev100,
        ambientKelvin = ambientKelvin,
        offPlanckianTint = offPlanckianTint,
        kelvinJitter = kelvinJitter,
        faceCount = faceCount,
        focusDiopters = focusDiopters,
        dynamicRangeEv = dynamicRangeEv,
        highlightFraction = highlightFraction,
        shadowFraction = shadowFraction,
        meanChroma = meanChroma,
        wbLocked = wbLocked,
    )

    fun toJson(): JSONObject = JSONObject()
        .put("ev100", ev100.finiteOr(10f).toDouble())
        .put("ambientKelvin", ambientKelvin ?: JSONObject.NULL)
        .put("offPlanckianTint", offPlanckianTint.finiteOr(0f).toDouble())
        .put("kelvinJitter", kelvinJitter.finiteOr(0f).toDouble())
        .put("faceCount", faceCount)
        .put("focusDiopters", focusDiopters?.takeIf { it.isFinite() }?.toDouble() ?: JSONObject.NULL)
        .put("dynamicRangeEv", dynamicRangeEv.finiteOr(4.2f).toDouble())
        .put("highlightFraction", highlightFraction.finiteOr(0f).toDouble())
        .put("shadowFraction", shadowFraction.finiteOr(0f).toDouble())
        .put("meanChroma", meanChroma.finiteOr(0.14f).toDouble())
        .put("wbLocked", wbLocked)
        .put("toneMeasured", toneMeasured)

    companion object {
        fun fromInputs(inputs: SceneInputs, toneMeasured: Boolean = true): ShotScene = ShotScene(
            ev100 = inputs.ev100,
            ambientKelvin = inputs.ambientKelvin,
            offPlanckianTint = inputs.offPlanckianTint,
            kelvinJitter = inputs.kelvinJitter,
            faceCount = inputs.faceCount,
            focusDiopters = inputs.focusDiopters,
            dynamicRangeEv = inputs.dynamicRangeEv,
            highlightFraction = inputs.highlightFraction,
            shadowFraction = inputs.shadowFraction,
            meanChroma = inputs.meanChroma,
            wbLocked = inputs.wbLocked,
            toneMeasured = toneMeasured,
        )

        fun fromJson(o: JSONObject): ShotScene? {
            if (!o.has("ev100") || o.isNull("ev100")) return null
            val ev = o.optDouble("ev100", Double.NaN).toFloat()
            if (!ev.isFinite()) return null
            return ShotScene(
                ev100 = ev.coerceIn(-4f, 18f),
                ambientKelvin = if (o.isNull("ambientKelvin") || !o.has("ambientKelvin")) null else o.optInt("ambientKelvin").takeIf { it in 1500..25000 },
                offPlanckianTint = o.optFinite("offPlanckianTint", 0f).coerceIn(0f, 1f),
                kelvinJitter = o.optFinite("kelvinJitter", 0f).coerceAtLeast(0f),
                faceCount = o.optInt("faceCount", 0).coerceAtLeast(0),
                focusDiopters = if (o.isNull("focusDiopters") || !o.has("focusDiopters")) null else o.optDouble("focusDiopters").toFloat().takeIf { it.isFinite() && it >= 0f },
                dynamicRangeEv = o.optFinite("dynamicRangeEv", 4.2f).coerceIn(0f, 12f),
                highlightFraction = o.optFinite("highlightFraction", 0f).coerceIn(0f, 1f),
                shadowFraction = o.optFinite("shadowFraction", 0f).coerceIn(0f, 1f),
                meanChroma = o.optFinite("meanChroma", 0.14f).coerceIn(0f, 1f),
                wbLocked = o.optBoolean("wbLocked", false),
                toneMeasured = o.optBoolean("toneMeasured", true),
            )
        }

        private fun Float.finiteOr(default: Float): Float = if (isFinite()) this else default
        private fun JSONObject.optFinite(key: String, default: Float): Float =
            optDouble(key, default.toDouble()).toFloat().takeIf { it.isFinite() } ?: default
    }
}

/** What a roll entry holds. */
enum class MediaKind { Photo, Clip }

/**
 * A RAW video clip's recording and develop facts, kept in its `shot.json` (docs/plan-video-mode.md).
 * [width] x [height] is the binned sensor frame as recorded (landscape, `2048x1536`); the clip
 * develops upright through [exifOrientation] and is cropped to [aspect]. Clips record on the back
 * camera only.
 */
data class ClipMeta(
    val fps: Int,
    val width: Int,
    val height: Int,
    /** Frames written; 0 while [recording], or for a recording the app died in (the RAW file says). */
    val frames: Int = 0,
    val durationMs: Long = 0L,
    /** EXIF orientation (`1..8`) that turns the sensor's frame upright. */
    val exifOrientation: Int = 1,
    val aspect: VideoAspect = VideoAspect.FourThree,
    val gate: VideoGate = VideoGate.Super35,
    val hasAudio: Boolean = false,
    /** PCM sample 0's time on the camera's clock, ns ([app.silvr.camera.AudioSync]). */
    val audioStartNs: Long? = null,
    /** Frame 0's sensor timestamp, ns. */
    val firstFrameNs: Long? = null,
    /**
     * The microphone's measured sample rate on the camera's clock, Hz: 48 kHz nominal, off by its
     * crystal's drift. Null when it couldn't be measured (the mux then uses the nominal rate).
     */
    val audioRateHz: Double? = null,
    val droppedFrames: Int = 0,
    /** True from the shutter until the recording is finished; a clip still recording isn't developed. */
    val recording: Boolean = false,
    val developFramesDone: Int = 0,
    val developFramesTotal: Int = 0,
    /**
     * The hidden (pending) gallery entry of a develop under way, as a content URI string, so a
     * develop the app died in can remove it before starting again.
     */
    val reservedVideo: String? = null,
    /** The developed MP4's size, once developed. */
    val outputWidth: Int = 0,
    val outputHeight: Int = 0,
) {
    /** Whether [exifOrientation] turns the frame on its side (portrait clips). */
    val rotated: Boolean get() = exifOrientation in 5..8

    /** The frame upright: [width] x [height], swapped when [rotated]. */
    fun orientedSize(): Pair<Int, Int> = if (rotated) height to width else width to height

    /** The MP4's size before encoder alignment: the upright frame cropped to [aspect]. */
    fun outputSize(widthAlign: Int = 2, heightAlign: Int = 2): Pair<Int, Int> {
        val (w, h) = orientedSize()
        return aspect.outputSize(w.coerceAtLeast(1), h.coerceAtLeast(1), widthAlign, heightAlign)
    }

    /** The automatic HEVC bitrate the develop encodes at ([VideoStocks.bitrateFor]). */
    fun videoBitrate(): Int {
        val (w, h) = outputSize()
        return VideoStocks.bitrateFor(w, h, fps)
    }

    /** How long the clip runs: [durationMs] once recorded, otherwise from its frame count. */
    val lengthMs: Long get() = if (durationMs > 0L) durationMs else frames.toLong() * 1000L / fps.coerceAtLeast(1)

    /** Estimated MP4 bytes once developed: video at [videoBitrate] plus AAC sound. */
    fun estimatedMp4Bytes(): Long =
        app.silvr.camera.StorageMonitor.estimatedMp4Bytes(lengthMs, videoBitrate(), hasAudio)

    fun toJson(): JSONObject = JSONObject()
        .put("fps", fps)
        .put("width", width)
        .put("height", height)
        .put("frames", frames)
        .put("durationMs", durationMs)
        .put("exifOrientation", exifOrientation)
        .put("aspect", aspect.name)
        .put("gate", gate.name)
        .put("hasAudio", hasAudio)
        .put("audioStartNs", audioStartNs ?: JSONObject.NULL)
        .put("firstFrameNs", firstFrameNs ?: JSONObject.NULL)
        .put("audioRateHz", audioRateHz?.takeIf { it.isFinite() } ?: JSONObject.NULL)
        .put("droppedFrames", droppedFrames)
        .put("recording", recording)
        .put("developFramesDone", developFramesDone)
        .put("developFramesTotal", developFramesTotal)
        .put("reservedVideo", reservedVideo ?: JSONObject.NULL)
        .put("outputWidth", outputWidth)
        .put("outputHeight", outputHeight)

    companion object {
        /** Null when [o] isn't a usable clip record (no frame rate or frame size). */
        fun fromJson(o: JSONObject): ClipMeta? {
            val fps = o.optInt("fps", 0)
            val width = o.optInt("width", 0)
            val height = o.optInt("height", 0)
            if (fps <= 0 || width <= 0 || height <= 0) return null
            return ClipMeta(
                fps = fps,
                width = width,
                height = height,
                frames = o.optInt("frames", 0).coerceAtLeast(0),
                durationMs = o.optLong("durationMs", 0L).coerceAtLeast(0L),
                exifOrientation = o.optInt("exifOrientation", 1).takeIf { it in 1..8 } ?: 1,
                aspect = VideoAspect.entries.firstOrNull { it.name == o.optString("aspect") } ?: VideoAspect.FourThree,
                gate = VideoGate.entries.firstOrNull { it.name == o.optString("gate") } ?: VideoGate.Super35,
                hasAudio = o.optBoolean("hasAudio", false),
                audioStartNs = o.optLongOrNull("audioStartNs"),
                firstFrameNs = o.optLongOrNull("firstFrameNs"),
                audioRateHz = if (o.isNull("audioRateHz") || !o.has("audioRateHz")) null else o.optDouble("audioRateHz").takeIf { it.isFinite() && it > 0.0 },
                droppedFrames = o.optInt("droppedFrames", 0).coerceAtLeast(0),
                recording = o.optBoolean("recording", false),
                developFramesDone = o.optInt("developFramesDone", 0).coerceAtLeast(0),
                developFramesTotal = o.optInt("developFramesTotal", 0).coerceAtLeast(0),
                reservedVideo = o.optString("reservedVideo").takeIf { !o.isNull("reservedVideo") && it.isNotEmpty() },
                outputWidth = o.optInt("outputWidth", 0).coerceAtLeast(0),
                outputHeight = o.optInt("outputHeight", 0).coerceAtLeast(0),
            )
        }

        private fun JSONObject.optLongOrNull(key: String): Long? =
            if (isNull(key) || !has(key)) null else optLong(key)
    }
}

data class ShotInfo(
    val recipe: Recipe,
    val takenAt: Long,
    val front: Boolean,
    val frame: Int = 1,
    /** The developed photo in the gallery, once there is one. */
    val developed: Uri? = null,
    /** Why the last develop failed, if it did. */
    val error: String? = null,
    /** RAW HDR brackets waiting to be merged into raw.dng (file names in the shot's folder). */
    val brackets: List<String> = emptyList(),
    /** Stops the RAW was darkened by to make headroom (RAW HDR); develop adds them back. */
    val rawGainEv: Float = 0f,
    /** DNG `BaselineExposure` (`0xC62A`) cached from [Shot.raw] once read, in EV. */
    val baselineExposureEv: Float? = null,
    /**
     * Stops of gain the camera gave the preview past its advertised ISO range, which its RAW
     * lacks (the POCO's front camera in dim light); develop adds them back.
     */
    val sensorGainEv: Float = 0f,
    /** Starred in the viewer. */
    val favorite: Boolean = false,
    /** How far the phone leaned off level when it was taken (degrees, clockwise), if known. */
    val tilt: Float? = null,
    /** True when [recipe] changed since [developed] was last saved, so a kill mid-develop still resumes it. */
    val needsDevelop: Boolean = false,
    /** Capture-time scene snapshot for Editor's Film Advisor; null on shots taken before it was saved. */
    val scene: ShotScene? = null,
    /** A video clip's facts; null for a photo (and for every shot saved before video mode). */
    val clip: ClipMeta? = null,
    /** Nominal optical magnification of the physical lens used (e.g. 0.5, 1, 3, 5); 1f for legacy shots. */
    val opticalZoom: Float = 1f,
) {
    /** Photo or clip: a clip is any shot whose info carries [clip]. */
    val kind: MediaKind get() = if (clip != null) MediaKind.Clip else MediaKind.Photo

    fun toJson(): JSONObject = JSONObject()
        .put("recipe", recipe.toJson())
        .put("takenAt", takenAt)
        .put("front", front)
        .put("frame", frame)
        .put("developed", developed?.toString() ?: JSONObject.NULL)
        .put("error", error ?: JSONObject.NULL)
        .put("brackets", org.json.JSONArray(brackets))
        .put("rawGainEv", rawGainEv.toDouble())
        .put("baselineExposureEv", baselineExposureEv?.toDouble() ?: JSONObject.NULL)
        .put("sensorGainEv", sensorGainEv.toDouble())
        .put("favorite", favorite)
        .put("tilt", tilt?.toDouble() ?: JSONObject.NULL)
        .put("needsDevelop", needsDevelop)
        .put("scene", scene?.toJson() ?: JSONObject.NULL)
        .put("clip", clip?.toJson() ?: JSONObject.NULL)
        .put("opticalZoom", opticalZoom.takeIf { it.isFinite() && it > 0f }?.toDouble() ?: 1.0)

    companion object {
        fun fromJson(o: JSONObject) = ShotInfo(
            recipe = Recipe.fromJson(o.getJSONObject("recipe")),
            takenAt = o.getLong("takenAt"),
            front = o.optBoolean("front"),
            frame = o.optInt("frame", 1),
            developed = o.optString("developed").takeIf { !o.isNull("developed") && it.isNotEmpty() }?.let(Uri::parse),
            error = o.optString("error").takeIf { !o.isNull("error") && it.isNotEmpty() },
            brackets = o.optJSONArray("brackets")?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty(),
            rawGainEv = o.optDouble("rawGainEv", 0.0).toFloat(),
            baselineExposureEv = if (o.isNull("baselineExposureEv") || !o.has("baselineExposureEv")) null else o.getDouble("baselineExposureEv").toFloat(),
            sensorGainEv = o.optDouble("sensorGainEv", 0.0).toFloat(),
            favorite = o.optBoolean("favorite", false),
            tilt = if (o.isNull("tilt") || !o.has("tilt")) null else o.getDouble("tilt").toFloat(),
            needsDevelop = o.optBoolean("needsDevelop", false),
            scene = o.optJSONObject("scene")?.let(ShotScene::fromJson),
            clip = o.optJSONObject("clip")?.let(ClipMeta::fromJson),
            opticalZoom = o.optDouble("opticalZoom", 1.0).toFloat().takeIf { it.isFinite() && it > 0f } ?: 1f,
        )
    }
}

/** The shots in app storage, newest first. */
class Roll(private val root: File) {
    constructor(context: Context) : this(File(context.filesDir, "roll"))

    init {
        root.mkdirs()
    }

    fun newShot(now: Long = System.currentTimeMillis()): Shot {
        val base = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(now))
        var dir = File(root, base)
        var n = 1
        while (dir.exists()) dir = File(root, "${base}_${n++}")
        dir.mkdirs()
        return Shot(dir)
    }

    fun shots(): List<Shot> = root.listFiles { f -> f.isDirectory }.orEmpty().sortedByDescending { it.name }.map(::Shot)

    fun get(id: String): Shot? = File(root, id).takeIf { it.isDirectory }?.let(::Shot)

    /**
     * Shots whose develop never finished, oldest first: no photo, no error, and an image to
     * develop. A failed develop records its error, so only the app dying mid-develop (killed, or
     * swiped away) leaves one.
     */
    fun unfinished(): List<Shot> = shots().filter { shot ->
        val info = shot.read() ?: return@filter false
        // Clips develop through their own queue (unfinishedClips).
        if (info.clip != null) return@filter false
        shotNeedsResume(
            hasPhoto = info.developed != null,
            needsDevelop = info.needsDevelop,
            hasError = info.error != null,
            hasSource = shot.source != null,
        )
    }.reversed()

    /**
     * Clips whose develop never finished, oldest first: RAW frames still there, no MP4 and no
     * error. Includes a recording the app died in (still marked recording, begun before
     * [startedBefore]): what reached the RAW file develops.
     */
    fun unfinishedClips(startedBefore: Long = Long.MAX_VALUE): List<Shot> = shots().filter { shot ->
        val info = shot.read() ?: return@filter false
        // A recording begun since [startedBefore] (this process) may still be running.
        if (info.clip?.recording == true && info.takenAt >= startedBefore) return@filter false
        clipNeedsResume(
            isClip = info.clip != null,
            hasVideo = info.developed != null,
            hasError = info.error != null,
            hasRawClip = shot.hasRawClip,
        )
    }.reversed()

    /**
     * Recordings the app died in before their first frame reached the disk: still marked
     * recording, with no complete RAW frame (the file's header alone is written before any frame
     * comes). Nothing can develop from them, and the roll would show them as clips with no
     * picture. Only recordings begun before [startedBefore] (this process's start), so one
     * starting now, with no frame on disk yet, is left alone.
     */
    fun emptyRecordings(startedBefore: Long = Long.MAX_VALUE): List<Shot> = shots().filter { shot ->
        val info = shot.read() ?: return@filter false
        val clip = info.clip ?: return@filter false
        clip.recording && info.takenAt < startedBefore && !shot.hasRawFrames()
    }

    /** A clip that still keeps its RAW frames, as the RAW files screen lists it. */
    class ClipRawEntry(
        val shot: Shot,
        val takenAt: Long,
        /** What deleting it frees: its RAW frames and sound. */
        val rawBytes: Long,
        /** Why its develop failed; null while it waits to develop. */
        val error: String?,
    )

    /**
     * Clips that still keep their RAW frames, newest first: ones whose develop failed (kept for
     * Retry) and ones waiting to develop. Listed apart from [rawEntries], whose stills count
     * leaves them out, so a multi-GB failed clip is never left where nothing shows it.
     */
    fun clipRawEntries(): List<ClipRawEntry> = shots().mapNotNull { shot ->
        val info = shot.read() ?: return@mapNotNull null
        val clip = info.clip ?: return@mapNotNull null
        if (clip.recording) return@mapNotNull null
        val bytes = shot.clipRawBytes
        if (bytes == 0L) null else ClipRawEntry(shot, info.takenAt, bytes, info.error)
    }

    /** Deletes the shot from app storage (its RAW, settings and camera JPEG). */
    fun delete(shot: Shot): Boolean = shot.deleteDir()

    /**
     * What the roll takes in app storage, and how much its kept and old RAWs take. [shots] counts
     * the shots the roll shows ([RollBrowser.loadEntry]), so a shot whose RAW was purged, leaving
     * only its gallery photo, isn't counted; [bytes] still includes what such a shot leaves behind.
     * [rawShots] and [rawBytes] match [rawEntries] so Settings never invites the user into an empty
     * RAW archive when only JPEG or clip shots are stored.
     */
    class Usage(
        val shots: Int,
        val bytes: Long,
        val oldRawShots: Int,
        val oldRawBytes: Long,
        val rawShots: Int = oldRawShots,
        val rawBytes: Long = oldRawBytes,
    )

    fun usage(now: Long = System.currentTimeMillis(), olderThanMs: Long = OLD_RAW_MS): Usage {
        var bytes = 0L
        var shown = 0
        var rawShots = 0
        var rawBytes = 0L
        var oldShots = 0
        var oldBytes = 0L
        for (shot in shots()) {
            bytes += shot.sizeBytes
            if (RollBrowser.loadEntry(shot) != null) shown++
            val info = shot.read()
            if (info != null && info.clip == null) {
                val raw = shot.rawBytes
                if (raw > 0L && !isRawBusy(info, now, BUSY_MS)) {
                    rawShots++
                    rawBytes += raw
                }
                if (raw > 0L && isOldInfo(info, now, olderThanMs)) {
                    oldShots++
                    oldBytes += raw
                }
            }
        }
        return Usage(shown, bytes, oldShots, oldBytes, rawShots, rawBytes)
    }

    /** A shot that still keeps its RAW, as the RAW files screen lists it. */
    class RawEntry(
        val shot: Shot,
        val takenAt: Long,
        /** What deleting its RAW frees. */
        val rawBytes: Long,
        /** A merged RAW HDR shot. */
        val hdr: Boolean,
        /** Its photo in the gallery; null if it was never developed. */
        val developed: Uri?,
    )

    /**
     * The shots that still keep a RAW, newest first. A shot still merging or developing (no photo
     * and no error yet, taken in the last [busyMs]) isn't offered: its RAW is about to be used.
     */
    fun rawEntries(now: Long = System.currentTimeMillis(), busyMs: Long = BUSY_MS): List<RawEntry> = shots().mapNotNull { shot ->
        val info = shot.read() ?: return@mapNotNull null
        // Photos only: a clip keeps a RAW clip, not a DNG, and clipRawEntries lists it.
        if (info.clip != null) return@mapNotNull null
        val bytes = shot.rawBytes
        if (bytes == 0L || isRawBusy(info, now, busyMs)) null else RawEntry(shot, info.takenAt, bytes, info.rawGainEv > 0f, info.developed)
    }

    /** Removes the RAWs of [shots]; their photos stay in the gallery. Returns the bytes freed. */
    fun removeRaws(shots: List<Shot>): Long = shots.sumOf { it.removeRaw() }

    /**
     * Removes the RAWs of shots older than [olderThanMs] that have their photo in the gallery,
     * which stays. A shot that never developed keeps its RAW: it is all there is of it.
     */
    fun removeOldRaws(now: Long = System.currentTimeMillis(), olderThanMs: Long = OLD_RAW_MS): Long =
        shots().filter { isOld(it, now, olderThanMs) }.sumOf { it.removeRaw() }

    private fun isRawBusy(info: ShotInfo, now: Long, busyMs: Long): Boolean =
        info.brackets.isNotEmpty() ||
            (info.needsDevelop && info.error == null) ||
            (info.developed == null && info.error == null && now - info.takenAt < busyMs)

    private fun isOldInfo(info: ShotInfo, now: Long, olderThanMs: Long): Boolean = rawIsOld(
        hasPhoto = info.developed != null,
        waitingToMerge = info.brackets.isNotEmpty() || (info.needsDevelop && info.error == null),
        info.takenAt,
        now,
        olderThanMs,
    )

    private fun isOld(shot: Shot, now: Long, olderThanMs: Long): Boolean {
        val info = shot.read() ?: return false
        return isOldInfo(info, now, olderThanMs)
    }

    companion object {
        /** RAWs older than this are offered for removal: 30 days. */
        const val OLD_RAW_MS = 30L * 24 * 60 * 60 * 1000
        /** A shot with no photo and no error for this long isn't still being developed: 10 minutes. */
        const val BUSY_MS = 10L * 60 * 1000
    }
}

/** Whether a shot still needs developing: never developed or edited since last save, with no error and a source image. */
internal fun shotNeedsResume(
    hasPhoto: Boolean,
    needsDevelop: Boolean,
    hasError: Boolean,
    hasSource: Boolean,
): Boolean = (!hasPhoto || needsDevelop) && !hasError && hasSource

/**
 * Whether a clip still needs developing: a clip with no MP4 and no error that still has the RAW
 * frames it develops from. A cancelled clip is deleted whole, so it never comes back here.
 */
internal fun clipNeedsResume(
    isClip: Boolean,
    hasVideo: Boolean,
    hasError: Boolean,
    hasRawClip: Boolean,
): Boolean = isClip && !hasVideo && !hasError && hasRawClip

/**
 * Whether a shot's RAW is old enough to offer for removal: taken more than [olderThanMs] ago, with
 * its photo in the gallery. Not while brackets wait to merge (the shot hasn't developed yet), and
 * never for a shot with no photo, whose RAW is all there is of it.
 */
internal fun rawIsOld(hasPhoto: Boolean, waitingToMerge: Boolean, takenAt: Long, now: Long, olderThanMs: Long): Boolean =
    hasPhoto && !waitingToMerge && now - takenAt > olderThanMs
