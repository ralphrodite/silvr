package app.silvr.camera

/**
 * The adb-only film video test (`docs/plan-video-test.md`). Started with
 * `adb shell setprop debug.silvr.video 1`, then
 * `adb shell am start -f 0x20000000 -n app.silvr/.MainActivity --es silvr.video 1080p30 --ei silvr.seconds 300`
 * (`--ez silvr.film false` records the camera's own image as the control; `--es silvr.video stop` ends it).
 * It answers whether the phone can record the viewfinder's film pass for minutes; it has no UI.
 */
internal object VideoTest {
    /** A recording size and frame rate. The stream is 16:9 landscape, as the sensor delivers it. */
    data class Mode(val height: Int, val fps: Int) {
        val streamWidth: Int get() = height * 16 / 9
        val label: String get() = "${height}p$fps"
    }

    /**
     * One test as asked for: the mode, whether the film pass runs (false: the control), and
     * whether the stream is 10-bit HLG ([hdr], `--es silvr.hdr hlg` or `hlg-yuv`).
     */
    data class Run(val mode: Mode, val film: Boolean, val hdr: app.silvr.gl.HlgSource? = null)

    /** `1080p24`, `1080p30` or `2160p30`; null for anything else. */
    fun parse(value: String?): Mode? = when (value?.trim()?.lowercase()) {
        "1080p24" -> Mode(1080, 24)
        "1080p30" -> Mode(1080, 30)
        "2160p30" -> Mode(2160, 30)
        else -> null
    }

    /** `raw24` or `raw30`: the RAW recording test's frame rate (docs/plan-video-test.md, test 3); null for anything else. */
    fun parseRaw(value: String?): Int? = when (value?.trim()?.lowercase()) {
        "raw24" -> 24
        "raw30" -> 30
        else -> null
    }

    /** The camera's stream size for [mode] among [sizes] (width to height, landscape), or null if it has none. */
    fun streamSize(sizes: List<Pair<Int, Int>>, mode: Mode): Pair<Int, Int>? =
        sizes.firstOrNull { it.first == mode.streamWidth && it.second == mode.height }

    /** HEVC bitrate in bits per second: about what phones record SDR video at. */
    fun bitrate(mode: Mode): Int = if (mode.height >= 2160) 50_000_000 else 20_000_000

    /** Whether the camera offers the locked range [fps, fps] among [ranges] (CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES). */
    fun lockedRangeOffered(ranges: List<Pair<Int, Int>>, fps: Int): Boolean =
        ranges.any { it.first == fps && it.second == fps }

    /**
     * The viewfinder stream's configurations to try, best first. A video session asks for the
     * VIDEO_RECORD stream use case (the ISP's hint for stabilisation); [hlg] asks for a 10-bit HLG
     * stream. Each falls back, HLG last, to the plain stream.
     */
    fun previewStreams(video: Boolean, hlg: Boolean = false): List<PreviewStream> = buildList {
        if (video) add(PreviewStream(videoUseCase = true, hlg = hlg))
        if (hlg) add(PreviewStream(hlg = true))
        add(PreviewStream())
    }.distinct()

    /**
     * Where a ([left], [top], [right], [bottom]) frame fits a picture of [aspect] (width / height)
     * centred inside it, as the same four values.
     */
    fun letterbox(left: Float, top: Float, right: Float, bottom: Float, aspect: Float): FloatArray {
        val w = right - left
        val h = bottom - top
        if (w <= 0f || h <= 0f || aspect <= 0f) return floatArrayOf(left, top, right, bottom)
        return if (w / h > aspect) {
            val fw = h * aspect
            val x = left + (w - fw) / 2f
            floatArrayOf(x, top, x + fw, bottom)
        } else {
            val fh = w / aspect
            val y = top + (h - fh) / 2f
            floatArrayOf(left, y, right, y + fh)
        }
    }
}

/** How the camera's viewfinder stream is configured. */
internal data class PreviewStream(
    /** SCALER_AVAILABLE_STREAM_USE_CASES_VIDEO_RECORD on the output (API 33+). */
    val videoUseCase: Boolean = false,
    /** DynamicRangeProfiles.HLG10 on the output (API 33+). */
    val hlg: Boolean = false,
) {
    fun describe(): String = listOfNotNull(
        "video-record use case".takeIf { videoUseCase },
        "HLG10".takeIf { hlg },
    ).joinToString(", ").ifEmpty { "default" }
}

/**
 * The adb-only HLG10 viewfinder source (docs/plan-video-test.md, test 2):
 * `adb shell setprop debug.silvr.preview_hdr hlg` (or `hlg-yuv` for the raw Y′CbCr reading), read on
 * every bind; `adb shell setprop debug.silvr.hlg_gain <x>` overrides where reference white lands.
 */
internal object PreviewHdr {
    /** The reading `debug.silvr.preview_hdr` asks for, or null for the usual sRGB stream. */
    fun parse(value: String?): app.silvr.gl.HlgSource? = when (value?.trim()?.lowercase()) {
        "hlg" -> app.silvr.gl.HlgSource.Sampler
        "hlg-yuv" -> app.silvr.gl.HlgSource.Yuv
        else -> null
    }

    /** `debug.silvr.hlg_gain` as a positive finite gain, or null to keep [app.silvr.film.Hlg.referenceWhiteGain]. */
    fun gain(value: String?): Float? = value?.trim()?.toFloatOrNull()?.takeIf { it.isFinite() && it > 0f }
}
