package app.silvr.film

import app.silvr.engine.NegsCatalog
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Motion-picture film gate sizes for video mode (docs/plan-video-mode.md). Kept separate from
 * stills' five-option [FilmFormat] so photo controls stay compact and video offers cinema gates
 * (Super 8, 16 mm, Super 35) directly. [mm] is the full-gate long side in millimetres, which
 * scales negs' and the viewfinder's grain and halation.
 */
enum class VideoGate(val label: String, val mm: Float) {
    Super8("Super 8", 5.79f),
    Cine16("16 mm", 10.26f),
    Super35("Super 35", 24.89f),
}

/**
 * Video frame shapes, cropped at develop time (docs/plan-video-mode.md).
 *
 * `4:3` and `16:9` follow the phone's orientation at record start (allowing vertical `3:4` and
 * `9:16` clips); `1.85:1` and `2.39:1` stay landscape-only so the portrait-locked UI never
 * produces a skinny `1:2.39` vertical strip.
 */
enum class VideoAspect(
    val label: String,
    val landscapeRatio: Float,
    val landscapeOnly: Boolean,
) {
    FourThree("4:3", 4f / 3f, landscapeOnly = false),
    SixteenNine("16:9", 16f / 9f, landscapeOnly = false),
    Flat185("1.85:1", 1.85f, landscapeOnly = true),
    Scope239("2.39:1", 2.39f, landscapeOnly = true);

    /** Width / height for the portrait-locked viewfinder matte. */
    val viewfinderAspect: Float
        get() = if (landscapeOnly) landscapeRatio else 1f / landscapeRatio

    /**
     * EXIF orientation tag (`1..8`) applied when developing a clip with this aspect: the recorded
     * one, for every aspect (anything outside `1..8` reads as `1`).
     *
     * The tag is what turns the sensor's frame upright, so it's never dropped. [landscapeOnly]
     * aspects stay landscape through [outputSize] instead: on a phone held upright the upright
     * frame is portrait (`1536×2048`), and the clip is the full-width horizontal strip of it
     * (`1536×642` at `2.39:1`), the band the viewfinder's matte shows. Dropping a portrait tag
     * (`6`/`8`) would develop the scene on its side and crop a vertical strip of it instead.
     */
    fun effectiveExifOrientation(recordedOrientation: Int): Int =
        if (recordedOrientation in 1..8) recordedOrientation else 1

    /**
     * Centred output `(width, height)` inside an oriented [frameWidth] × [frameHeight] frame,
     * aligned down to [widthAlign] and [heightAlign] (both coerced to even positive multiples
     * for HEVC hardware encoders).
     */
    fun outputSize(
        frameWidth: Int,
        frameHeight: Int,
        widthAlign: Int = 2,
        heightAlign: Int = 2,
    ): Pair<Int, Int> {
        require(frameWidth > 0 && frameHeight > 0) { "Frame size must be positive: ${frameWidth}x$frameHeight" }
        val wAlign = alignStep(widthAlign)
        val hAlign = alignStep(heightAlign)
        val landscape = landscapeOnly || frameWidth >= frameHeight
        val target = if (landscape) landscapeRatio else 1f / landscapeRatio
        val current = frameWidth.toFloat() / frameHeight.toFloat()
        val rawW: Int
        val rawH: Int
        if (target < current) {
            rawW = (frameHeight * target).roundToInt().coerceAtMost(frameWidth)
            rawH = frameHeight
        } else {
            rawW = frameWidth
            rawH = (frameWidth / target).roundToInt().coerceAtMost(frameHeight)
        }
        val outW = alignDown(rawW, wAlign).coerceAtLeast(wAlign)
        val outH = alignDown(rawH, hAlign).coerceAtLeast(hAlign)
        return outW to outH
    }

    /**
     * Normalized `[uMin, vMin, uMax, vMax]` centre crop inside [frameWidth] × [frameHeight]
     * matching [outWidth] × [outHeight] with zero aspect distortion.
     */
    fun uvCropBounds(
        frameWidth: Int,
        frameHeight: Int,
        outWidth: Int,
        outHeight: Int,
    ): FloatArray {
        require(frameWidth > 0 && frameHeight > 0 && outWidth > 0 && outHeight > 0)
        val uSpan = (outWidth.toFloat() / frameWidth.toFloat()).coerceIn(0f, 1f)
        val vSpan = (outHeight.toFloat() / frameHeight.toFloat()).coerceIn(0f, 1f)
        val uPad = (1f - uSpan) * 0.5f
        val vPad = (1f - vSpan) * 0.5f
        return floatArrayOf(uPad, vPad, 1f - uPad, 1f - vPad)
    }

    private companion object {
        fun alignStep(step: Int): Int {
            val s = max(2, step)
            return if (s % 2 == 0) s else s + 1
        }

        fun alignDown(value: Int, align: Int): Int = (value / align) * align
    }
}

/**
 * RAW video capture frame size. [Full] (`3276×2458`) stays disabled until the FOV/mosaic,
 * throughput (~240 MB/s), and encoder height (`c2.mtk.hevc.encoder` max 2176 px) gates pass.
 */
enum class VideoFrameSize(
    val label: String,
    val width: Int,
    val height: Int,
    val enabled: Boolean,
) {
    Standard("Standard", 2048, 1536, enabled = true),
    Full("Full", 3276, 2458, enabled = false),
}

/** Locked RAW video frame rates offered in video mode. */
enum class VideoFps(val fps: Int, val label: String) {
    Fps24(24, "24"),
    Fps30(30, "30");

    companion object {
        fun fromFps(fps: Int): VideoFps = entries.firstOrNull { it.fps == fps } ?: Fps24
    }
}

/**
 * Motion-picture stock grouping, print-film pairing, and HEVC bitrate rules for video mode
 * (docs/plan-video-mode.md).
 */
object VideoStocks {
    const val DEFAULT_STOCK_ID = "kodak_vision3_500t"

    /**
     * CineStill 400D and 800T are marked `"use": "still"` / `kodak_portra_endura` in negs'
     * catalog, but in video mode they belong in the cinema-first group and print on Kodak 2383.
     */
    val CINESTILL_IDS: Set<String> = setOf("cinestill_400d", "cinestill_800t")

    /** Whether [stock] belongs in video mode's cinema-first group and cinema Stock Advisor. */
    fun isCinemaStock(stock: FilmStock): Boolean = stock.cine || stock.id in CINESTILL_IDS

    /** Whether catalog profile [id] belongs in video mode's cinema-first group. */
    fun isCinemaStockId(id: String, profile: NegsCatalog.Profile?): Boolean =
        profile?.cine == true || id in CINESTILL_IDS

    /**
     * Print paper for developing a video clip on [filmId]: CineStill 400D/800T override their
     * still catalog paper to Kodak 2383 (when present in [catalog]); all other stocks follow
     * [NegsCatalog.paperFor] (Vision3/Eterna → 2383, B&W cine → 2302, still negatives → their
     * paper; positive slides are scanned via `scan_film = true`).
     */
    fun paperForVideo(filmId: String, catalog: NegsCatalog): String {
        if (filmId in CINESTILL_IDS && catalog.profiles[NegsCatalog.CINE_DEFAULT_PAPER]?.paper == true) {
            return NegsCatalog.CINE_DEFAULT_PAPER
        }
        return catalog.paperFor(filmId)
    }

    /**
     * Orders [stocks] with cinema stocks first (Vision3 → Eterna → CineStill → other cine),
     * followed by all remaining stocks in their existing order.
     */
    fun orderedCinemaFirst(stocks: List<FilmStock>): List<FilmStock> {
        val cinema = stocks.filter(::isCinemaStock).sortedWith(
            compareBy<FilmStock> { cinemaRank(it.id) }.thenBy { it.name },
        )
        val others = stocks.filterNot(::isCinemaStock)
        return cinema + others
    }

    private fun cinemaRank(id: String): Int = when {
        id == DEFAULT_STOCK_ID -> 0
        id.startsWith("kodak_vision3_") -> 1
        id.startsWith("fujifilm_eterna") -> 2
        id in CINESTILL_IDS -> 3
        id == "kodak_doublex" -> 4
        else -> 5
    }

    /**
     * Automatic SDR BT.709 HEVC bitrate scaled to output pixels and frame rate (~1/3 bit per
     * pixel per frame: ~25.2 Mbps at `2048×1536 @ 24 fps`, ~31.5 Mbps at `2048×1536 @ 30 fps`,
     * ~14.0 Mbps at `2048×856 (2.39:1) @ 24 fps`), high enough for film grain to survive cleanly.
     */
    fun bitrateFor(width: Int, height: Int, fps: Int): Int {
        val safeW = width.coerceAtLeast(1).toLong()
        val safeH = height.coerceAtLeast(1).toLong()
        val safeFps = fps.coerceIn(1, 120).toLong()
        return (safeW * safeH * safeFps / 3L).coerceIn(MIN_BITRATE_BPS, MAX_BITRATE_BPS).toInt()
    }

    private const val MIN_BITRATE_BPS = 8_000_000L
    private const val MAX_BITRATE_BPS = 80_000_000L
}
