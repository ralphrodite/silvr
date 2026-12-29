package app.silvr.camera

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * A discovered rear physical camera lens (ultra-wide, main wide, or telephoto).
 *
 * Android devices expose rear multi-camera arrays in two ways:
 * - **Direct standalone** ([physicalId] == null): opened directly via `CameraManager.openCamera(openCameraId)`
 *   (common on Samsung, Xiaomi/POCO, OnePlus, Sony, Motorola).
 * - **Logical sub-camera** ([physicalId] != null): [openCameraId] is the logical multi-camera
 *   (e.g. `"0"` on Pixel 6–10 Pro) and RAW/preview streams target [physicalId] via either
 *   `MultiResolutionImageReader` (API 31+, seamless zoom-ratio switching) or
 *   `OutputConfiguration.setPhysicalCameraId(physicalId)`.
 */
data class CameraLens(
    /** Camera ID passed to `CameraManager.openCamera(...)`. */
    val openCameraId: String,
    /** Physical sub-camera ID within [openCameraId], or null when [openCameraId] is opened directly. */
    val physicalId: String?,
    /** Normalized optical magnification relative to the 1× main lens (e.g. 0.5, 0.6, 1, 3, 5). */
    val opticalZoom: Float,
    /** 35mm-equivalent focal length in mm, or 0f if unavailable. */
    val equiv35mm: Float,
    /** Whether this lens advertises RAW capability and non-empty RAW_SENSOR output sizes. */
    val supportsRaw: Boolean,
    /** Sensor-local digital zoom ceiling (`>= 1f`). */
    val maxDigitalZoom: Float,
    /** Largest still output pixel count (used to prefer full sensors and drop 2 MP macro/depth sensors). */
    val maxPixels: Long = 0L,
    /** True for the primary 1× main wide lens. */
    val isMain: Boolean = false,
    /** True when the primary logical camera's MultiResolutionImageReader covers this lens for RAW. */
    val coveredByMultiResRaw: Boolean = false,
) {
    /** Stable key identifying how this lens is bound. */
    val key: String get() = if (physicalId != null) "$openCameraId:$physicalId" else openCameraId
}

/** Pure, framework-free snapshot of one Camera2 camera's static characteristics for lens discovery. */
internal data class CameraProbeInfo(
    val id: String,
    /** True if present in `CameraManager.cameraIdList` (directly openable via `openCamera`). */
    val directlyOpenable: Boolean,
    /** True if `REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA` is advertised. */
    val isLogical: Boolean = false,
    /** Underlying physical sub-camera IDs when [isLogical] is true. */
    val physicalIds: Set<String> = emptySet(),
    /** Physical camera IDs present in `SCALER_MULTI_RESOLUTION_STREAM_CONFIGURATION_MAP` for `RAW_SENSOR` (API 31+). */
    val multiResRawPhysicalIds: Set<String> = emptySet(),
    /** Largest multi-resolution `RAW_SENSOR` pixel count (`width * height`) per physical ID, when reported. */
    val multiResRawPixelsByPhysicalId: Map<String, Long> = emptyMap(),
    val focalLengthMm: Float = 0f,
    val sensorWidthMm: Float = 0f,
    val sensorHeightMm: Float = 0f,
    val activeFractionW: Float = 1f,
    val activeFractionH: Float = 1f,
    val supportsRaw: Boolean = false,
    val supportsColorOutput: Boolean = true,
    val isMonochrome: Boolean = false,
    val minZoom: Float = 1f,
    val maxZoom: Float = 1f,
    val maxRawPixels: Long = 0L,
    val maxJpegPixels: Long = 0L,
)

/** Discovered rear camera array topology across logical and standalone Camera2 devices. */
internal data class BackCameraTopology(
    /** Primary rear camera ID (logical multi-camera when present, else primary standalone back camera). */
    val primaryCameraId: String,
    /** Logical multi-camera ID backing hidden physical sub-cameras, or null if none. */
    val logicalCameraId: String?,
    val logicalMinZoom: Float,
    val logicalMaxZoom: Float,
    /** True when [logicalCameraId] advertises multi-resolution RAW across 2+ distinct physical sub-cameras. */
    val supportsMultiResRaw: Boolean,
    /** Deduplicated rear lenses sorted ascending by [CameraLens.opticalZoom]. */
    val lenses: List<CameraLens>,
    /** Overall minimum display zoom across all rear lenses and the logical camera. */
    val minZoom: Float,
    /** Overall maximum display zoom across all rear lenses and the logical camera. */
    val maxZoom: Float,
    /** Maps every known rear physical or standalone camera ID to its normalized optical zoom. */
    val opticalZoomByCameraId: Map<String, Float>,
)

internal object CameraLenses {
    /** Diagonal of a 35mm full-frame negative (`sqrt(36^2 + 24^2)` mm). */
    private const val FULL_FRAME_DIAGONAL_MM = 43.266615f
    /** Auxiliary non-primary sensors below 3 MP (e.g. 2 MP macro/depth cameras) are excluded. */
    private const val MIN_AUXILIARY_STILL_PIXELS = 3_000_000L
    /** Reference wide focal length used as a fallback when identifying the 1× main lens. */
    private const val TYPICAL_MAIN_EQUIV_MM = 24f
    /** Two lenses within 15% of each other in optical ratio are treated as the same focal length. */
    private const val DEDUP_RATIO_THRESHOLD = 1.15f
    /** Minimum multi-res to native RAW pixel ratio required to use `MultiResolutionImageReader` without losing resolution. */
    private const val MULTI_RES_MIN_PIXEL_RATIO = 0.90
    /** Max discrete pills in the viewfinder zoom bar (fits 48dp touch targets & MaterialGlass batch budget). */
    const val MAX_ZOOM_STOPS = 5

    /** Computes the 35mm-equivalent focal length from lens focal length and active sensor physical dimensions. */
    fun equiv35mmFocalLength(
        focalLengthMm: Float,
        sensorWidthMm: Float,
        sensorHeightMm: Float,
        activeFractionW: Float = 1f,
        activeFractionH: Float = 1f,
    ): Float {
        if (!focalLengthMm.isFinite() || focalLengthMm <= 0f) return 0f
        if (!sensorWidthMm.isFinite() || !sensorHeightMm.isFinite() || sensorWidthMm <= 0f || sensorHeightMm <= 0f) return 0f
        val effW = sensorWidthMm * activeFractionW.coerceIn(0.1f, 1f)
        val effH = sensorHeightMm * activeFractionH.coerceIn(0.1f, 1f)
        val diag = hypot(effW.toDouble(), effH.toDouble()).toFloat()
        if (!diag.isFinite() || diag <= 0f) return 0f
        return focalLengthMm * FULL_FRAME_DIAGONAL_MM / diag
    }

    /** Snaps raw optical magnification ratios to clean photography markings (`0.5`, `0.6`, `1`, `2`, `3`, `5`, `10`). */
    fun snapOpticalZoom(rawRatio: Float): Float {
        if (!rawRatio.isFinite() || rawRatio <= 0f) return 1f
        return when (rawRatio) {
            in 0.44f..0.55f -> 0.5f
            in 0.55f..0.67f -> 0.6f
            in 0.67f..0.78f -> 0.7f
            in 0.88f..1.12f -> 1f
            in 1.85f..2.18f -> 2f
            in 2.75f..3.28f -> 3f
            in 4.50f..5.45f -> 5f
            in 9.00f..10.80f -> 10f
            else -> ((rawRatio * 10f).roundToInt() / 10f).coerceAtLeast(0.3f)
        }
    }

    private data class RawCandidate(
        val probe: CameraProbeInfo,
        val openCameraId: String,
        val physicalId: String?,
        val equiv35mm: Float,
        val maxPixels: Long,
        val isPrimaryStandalone: Boolean,
    )

    /**
     * Discovers the rear multi-lens topology from static Camera2 [probes] (including both
     * directly-openable IDs in `cameraIdList` and hidden sub-cameras from `physicalCameraIds`).
     */
    fun discoverBackCameraTopology(probes: List<CameraProbeInfo>): BackCameraTopology? {
        val openable = probes.filter { it.directlyOpenable }
        if (openable.isEmpty()) return null
        val byId = probes.associateBy { it.id }

        // Select primary rear camera: prefer a logical multi-camera with the widest zoom-out
        // (matching Silvr's existing lowest-minZoom heuristic for logical clusters), otherwise use
        // the first back camera in cameraIdList (guaranteed by Android CDD to be the 1× main lens).
        val logical = openable
            .filter { it.isLogical && it.physicalIds.isNotEmpty() }
            .minByOrNull { it.minZoom }
        val primary = logical ?: openable.first()

        val fullResMultiResIds: Set<String> = if (logical != null) {
            val candidateIds = logical.multiResRawPixelsByPhysicalId.keys.ifEmpty { logical.multiResRawPhysicalIds }
            candidateIds.filterTo(LinkedHashSet()) { pid ->
                val mrPx = logical.multiResRawPixelsByPhysicalId[pid] ?: 0L
                val nativePx = byId[pid]?.maxRawPixels ?: 0L
                mrPx <= 0L || nativePx <= 0L || mrPx >= (nativePx * MULTI_RES_MIN_PIXEL_RATIO).toLong()
            }
        } else {
            emptySet()
        }
        val supportsMultiResRaw = fullResMultiResIds.size >= 2

        val candidates = mutableListOf<RawCandidate>()
        val seenProbeIds = HashSet<String>()

        fun addCandidate(probe: CameraProbeInfo, openCameraId: String, physicalId: String?, isPrimaryStandalone: Boolean) {
            if (!probe.supportsColorOutput || probe.isMonochrome) return
            val equiv = equiv35mmFocalLength(
                probe.focalLengthMm,
                probe.sensorWidthMm,
                probe.sensorHeightMm,
                probe.activeFractionW,
                probe.activeFractionH,
            )
            if (equiv <= 0f) return
            val maxPx = maxOf(probe.maxRawPixels, probe.maxJpegPixels)
            if (!isPrimaryStandalone && maxPx in 1L until MIN_AUXILIARY_STILL_PIXELS) return
            if (!seenProbeIds.add(probe.id)) return
            candidates += RawCandidate(
                probe = probe,
                openCameraId = openCameraId,
                physicalId = physicalId,
                equiv35mm = equiv,
                maxPixels = maxPx,
                isPrimaryStandalone = isPrimaryStandalone,
            )
        }

        // 1. Add directly-openable non-logical standalone rear cameras first.
        for (p in openable) {
            if (!p.isLogical) {
                addCandidate(p, openCameraId = p.id, physicalId = null, isPrimaryStandalone = p.id == primary.id)
            }
        }

        // 2. Add physical sub-cameras of logical multi-cameras. If a sub-camera is ALSO directly
        // openable in cameraIdList, it was already added above as a standalone direct lens.
        if (logical != null) {
            for (pid in logical.physicalIds) {
                val p = byId[pid] ?: continue
                if (p.directlyOpenable) {
                    addCandidate(p, openCameraId = p.id, physicalId = null, isPrimaryStandalone = false)
                } else {
                    addCandidate(p, openCameraId = logical.id, physicalId = pid, isPrimaryStandalone = false)
                }
            }
        }

        // Fallback when no sub-camera/standalone focal lengths were usable: keep primary as single 1× lens.
        if (candidates.isEmpty()) {
            val maxPx = maxOf(primary.maxRawPixels, primary.maxJpegPixels)
            val single = CameraLens(
                openCameraId = primary.id,
                physicalId = null,
                opticalZoom = 1f,
                equiv35mm = equiv35mmFocalLength(
                    primary.focalLengthMm,
                    primary.sensorWidthMm,
                    primary.sensorHeightMm,
                    primary.activeFractionW,
                    primary.activeFractionH,
                ),
                supportsRaw = primary.supportsRaw,
                maxDigitalZoom = primary.maxZoom.coerceAtLeast(1f),
                maxPixels = maxPx,
                isMain = true,
                coveredByMultiResRaw = false,
            )
            return BackCameraTopology(
                primaryCameraId = primary.id,
                logicalCameraId = logical?.id,
                logicalMinZoom = primary.minZoom.coerceAtLeast(0.1f),
                logicalMaxZoom = primary.maxZoom.coerceAtLeast(1f),
                supportsMultiResRaw = false,
                lenses = listOf(single),
                minZoom = primary.minZoom.coerceAtLeast(0.1f),
                maxZoom = primary.maxZoom.coerceAtLeast(1f),
                opticalZoomByCameraId = mapOf(primary.id to 1f),
            )
        }

        // 3. Identify the 1× main reference focal length.
        val mainCandidate = selectMainCandidate(candidates, logical)
        val mainEquiv = mainCandidate.equiv35mm

        // 4. Convert every candidate into a normalized CameraLens and map every camera/physical ID.
        val opticalZoomByCameraId = LinkedHashMap<String, Float>()
        val rawLenses = candidates.map { c ->
            val rawRatio = c.equiv35mm / mainEquiv
            val isMain = c.probe.id == mainCandidate.probe.id
            val optical = if (isMain) 1f else snapOpticalZoom(rawRatio)
            opticalZoomByCameraId[c.probe.id] = optical

            // For the 1× main sub-camera behind a logical multi-camera that itself supports RAW,
            // keep physicalId = null when binding the main lens directly so 1×/2× retains exact
            // logical-camera compatibility (HDR, HLG10, OIS, video mode). If the logical camera
            // itself lacks RAW but the main physical sub-camera supports RAW, keep physicalId so
            // physical RAW still works.
            val useLogicalMain = isMain &&
                logical != null &&
                c.openCameraId == logical.id &&
                c.physicalId != null &&
                (logical.supportsRaw || !c.probe.supportsRaw)

            val lensMaxDigital = if (useLogicalMain) {
                logical.maxZoom.coerceAtLeast(1f)
            } else {
                c.probe.maxZoom.coerceAtLeast(1f)
            }
            val coveredByMultiRes = supportsMultiResRaw && c.probe.id in fullResMultiResIds

            CameraLens(
                openCameraId = if (useLogicalMain) logical.id else c.openCameraId,
                physicalId = if (useLogicalMain) null else c.physicalId,
                opticalZoom = optical,
                equiv35mm = c.equiv35mm,
                supportsRaw = if (useLogicalMain) logical.supportsRaw else c.probe.supportsRaw,
                maxDigitalZoom = lensMaxDigital,
                maxPixels = c.maxPixels,
                isMain = isMain,
                coveredByMultiResRaw = coveredByMultiRes,
            )
        }
        if (logical != null) {
            opticalZoomByCameraId.putIfAbsent(logical.id, 1f)
        }

        // 5. Deduplicate candidates with equivalent focal length (within 15% ratio).
        val deduped = deduplicateLenses(rawLenses)

        val logicalMin = (logical ?: primary).minZoom.coerceAtLeast(0.1f)
        val logicalMax = (logical ?: primary).maxZoom.coerceAtLeast(1f)
        val lensesMin = deduped.minOf { it.opticalZoom }
        val lensesMax = deduped.maxOf { it.opticalZoom * it.maxDigitalZoom }
        val overallMin = minOf(logicalMin, lensesMin).coerceAtLeast(0.1f)
        val overallMax = maxOf(logicalMax, lensesMax, 1f)

        return BackCameraTopology(
            primaryCameraId = primary.id,
            logicalCameraId = logical?.id,
            logicalMinZoom = logicalMin,
            logicalMaxZoom = logicalMax,
            supportsMultiResRaw = supportsMultiResRaw,
            lenses = deduped,
            minZoom = overallMin,
            maxZoom = overallMax,
            opticalZoomByCameraId = opticalZoomByCameraId,
        )
    }

    private fun selectMainCandidate(
        candidates: List<RawCandidate>,
        logical: CameraProbeInfo?,
    ): RawCandidate {
        candidates.firstOrNull { it.isPrimaryStandalone }?.let { return it }
        val widest = candidates.minOf { it.equiv35mm }
        if (logical != null) {
            val expectedMain = if (logical.minZoom in 0.1f..0.92f) widest / logical.minZoom else widest
            val bestLogicalMatch = candidates.minByOrNull { abs(ln((it.equiv35mm / expectedMain).toDouble())) }
            if (bestLogicalMatch != null) {
                val ratio = bestLogicalMatch.equiv35mm / expectedMain
                if (ratio in 0.65f..1.50f) return bestLogicalMatch
            }
        }
        return candidates.minByOrNull { abs(ln((it.equiv35mm / TYPICAL_MAIN_EQUIV_MM).toDouble())) }
            ?: candidates.first()
    }

    private fun deduplicateLenses(lenses: List<CameraLens>): List<CameraLens> {
        val sorted = lenses.sortedBy { it.opticalZoom }
        val clusters = mutableListOf<MutableList<CameraLens>>()
        for (lens in sorted) {
            val cluster = clusters.lastOrNull()
            if (cluster != null && lens.opticalZoom / cluster.first().opticalZoom < DEDUP_RATIO_THRESHOLD) {
                cluster += lens
            } else {
                clusters += mutableListOf(lens)
            }
        }
        return clusters.map { cluster ->
            cluster.minWith(
                compareBy<CameraLens>(
                    { if (it.isMain) 0 else 1 },
                    { if (it.supportsRaw) 0 else 1 },
                    { if (it.physicalId == null) 0 else 1 },
                    { -it.maxPixels },
                ),
            )
        }.sortedBy { it.opticalZoom }
    }

    /**
     * Digital crop factor on top of the active physical sensor: `1f` at native optical magnification
     * (e.g. `0.5×` on ultra-wide, `1×` on main, `5×` on 5× tele), `2f` at `10×` on a `5×` tele lens.
     */
    fun computeDigitalZoom(
        displayZoom: Float,
        opticalZoom: Float,
        maxDigitalZoom: Float = Float.MAX_VALUE,
    ): Float {
        if (!displayZoom.isFinite() || !opticalZoom.isFinite() || opticalZoom <= 0f) return 1f
        val safeMax = maxDigitalZoom.takeIf { it.isFinite() && it >= 1f } ?: 1f
        val raw = displayZoom / opticalZoom
        return if (raw <= 1.02f) 1f else raw.coerceIn(1f, safeMax)
    }

    /**
     * Picks the physical lens for [displayZoom].
     *
     * When [useHysteresis] is false (discrete stop tap or initial bind), chooses the longest optical
     * lens with `opticalZoom <= displayZoom * 1.03f` (or the widest lens if below all stops).
     * When [useHysteresis] is true (continuous pinch-to-zoom), keeps [currentLens] across a small
     * boundary deadband (`[current.opticalZoom * 0.90, next.opticalZoom * 0.98)`) to avoid rebind
     * thrashing on lens boundaries.
     */
    fun selectLensForZoom(
        lenses: List<CameraLens>,
        displayZoom: Float,
        currentLens: CameraLens? = null,
        useHysteresis: Boolean = false,
    ): CameraLens? {
        if (lenses.isEmpty()) return null
        val sorted = lenses.sortedBy { it.opticalZoom }
        if (!useHysteresis || currentLens == null) {
            return sorted.lastOrNull { it.opticalZoom <= displayZoom * 1.03f } ?: sorted.first()
        }
        val idx = sorted.indexOfFirst { it.key == currentLens.key }
        if (idx < 0) {
            return sorted.lastOrNull { it.opticalZoom <= displayZoom * 1.03f } ?: sorted.first()
        }
        val cur = sorted[idx]
        // Stepping down to a wider lens requires crossing 10% below the current lens's native zoom.
        if (idx > 0 && displayZoom < cur.opticalZoom * 0.90f) {
            return sorted.subList(0, idx).lastOrNull { it.opticalZoom <= displayZoom * 1.03f } ?: sorted.first()
        }
        // Stepping up to a longer lens requires reaching at least 98% of the next lens's native zoom.
        val longer = sorted.subList(idx + 1, sorted.size).lastOrNull { displayZoom >= it.opticalZoom * 0.98f }
        return longer ?: cur
    }

    /**
     * Builds compact discrete zoom stops (at most [MAX_ZOOM_STOPS]) incorporating every discovered
     * physical optical lens plus useful intermediate crop stops (`2×` on main, and `2×` crop on the
     * longest telephoto lens — e.g. `10×` on a `5×` telephoto like Pixel 10 Pro).
     */
    fun buildZoomStops(
        lenses: List<CameraLens>,
        minZoom: Float,
        maxZoom: Float,
    ): List<Float> {
        val safeMin = minZoom.coerceAtLeast(0.1f)
        val safeMax = maxZoom.coerceAtLeast(safeMin)
        if (safeMax < safeMin * 1.15f) return listOf(safeMin)

        // When no multi-lens hardware was discovered (e.g. OEM hid physical sub-cameras behind a
        // logical camera with a wide zoom range), synthesize stops from the logical zoom range.
        if (lenses.size <= 1) {
            return rangeBasedZoomStops(safeMin, safeMax)
        }

        val stops = mutableListOf<Float>()
        fun addIfDistinct(z: Float) {
            val clamped = z.coerceIn(safeMin, safeMax)
            if (stops.none { existing ->
                    val hi = maxOf(existing, clamped)
                    val lo = minOf(existing, clamped)
                    lo > 0f && hi / lo < 1.14f
                }
            ) {
                stops += clamped
            }
        }

        // 1. Every physical optical lens (e.g. 0.5×, 1×, 5× on Pixel 10 Pro; 0.6×, 1×, 3×, 5× on S24 Ultra).
        for (lens in lenses.sortedBy { it.opticalZoom }) {
            addIfDistinct(lens.opticalZoom)
        }

        // Ensure 1× is always present when inside range.
        if (1f in safeMin..safeMax) addIfDistinct(1f)

        // 2. Add a 2× crop stop on the longest optical telephoto lens (e.g. 5× → 10×, 3× → 6×).
        val longestOptical = lenses.maxOf { it.opticalZoom }
        if (longestOptical >= 2.5f && stops.size < MAX_ZOOM_STOPS) {
            val teleDouble = (longestOptical * 2f).roundToInt().toFloat()
            if (teleDouble <= safeMax + 0.05f) {
                addIfDistinct(teleDouble)
            }
        }

        // 3. Add a 2× portrait crop on the main sensor when there is room and no physical ~2× lens.
        if (stops.size < MAX_ZOOM_STOPS && safeMax >= 2f && stops.none { it in 1.6f..2.6f }) {
            addIfDistinct(2f)
        }

        // 4. Trim gracefully if a device has > MAX_ZOOM_STOPS optical lenses, keeping widest, 1×, and longest stops.
        val sorted = stops.sorted()
        if (sorted.size <= MAX_ZOOM_STOPS) return sorted
        val kept = linkedSetOf<Float>()
        kept += sorted.first()
        sorted.minByOrNull { abs(it - 1f) }?.let { kept += it }
        for (z in sorted.asReversed()) {
            if (kept.size >= MAX_ZOOM_STOPS) break
            kept += z
        }
        return kept.sorted()
    }

    /**
     * Range-based quick zoom stops when physical sub-cameras aren't enumerated individually:
     * preserves compact 3-stop bars on standard phones (`[0.6, 1, 2]`, `[1, 2, 3]`) while exposing
     * telephoto stops (`5×`, `10×`) on wide-range telephoto flagships (`maxZoom >= 10×`).
     */
    fun rangeBasedZoomStops(minZoom: Float, maxZoom: Float): List<Float> {
        val safeMin = minZoom.coerceAtLeast(0.1f)
        val safeMax = maxZoom.coerceAtLeast(safeMin)
        if (safeMax < safeMin * 1.15f) return listOf(safeMin)

        if (safeMax >= 12f) {
            return buildList {
                if (safeMin < 0.9f) add(snapOpticalZoom(safeMin))
                add(1f)
                add(2f)
                add(5f)
                add(10f)
            }.take(MAX_ZOOM_STOPS)
        }
        if (safeMax >= 8f && safeMin >= 0.9f) {
            return listOf(1f, 2f, 5f)
        }
        return buildList {
            add(safeMin)
            for (step in listOf(1f, 2f, 3f, 5f, 10f)) {
                if (step >= last() * 1.2f && safeMax >= step * 1.25f) add(step)
            }
            add(safeMax)
        }.take(3)
    }

    /** Formats lens + zoom info for the Viewer Details sheet ("Front", "0.5× ultra-wide", "Main 1×", "5× tele", "10× tele"). */
    fun formatOpticsSummary(front: Boolean, opticalZoom: Float, digitalZoom: Float): String {
        if (front) return "Front"
        val safeOptical = opticalZoom.takeIf { it.isFinite() && it > 0f } ?: 1f
        val safeDigital = digitalZoom.takeIf { it.isFinite() && it >= 1f } ?: 1f
        val total = safeOptical * safeDigital
        fun label(z: Float): String {
            val tenths = (z * 10f).roundToInt()
            return if (tenths % 10 == 0) "${tenths / 10}" else "${tenths / 10}.${tenths % 10}"
        }
        return when {
            safeOptical < 0.9f && safeDigital <= 1.05f -> "${label(safeOptical)}× ultra-wide"
            safeOptical > 1.5f -> "${label(total)}× tele"
            safeDigital > 1.05f -> "${label(total)}× tele"
            safeOptical < 0.9f -> "${label(total)}× ultra-wide"
            else -> "Main 1×"
        }
    }
}
