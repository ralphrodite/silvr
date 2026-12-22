package app.silvr.film

import app.silvr.engine.NegsCatalog
import app.silvr.settings.Aspect
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/** RAW white balance, as negs' decoder applies it. */
enum class WhiteBalance(val label: String, val negs: String) {
    /**
     * The default: the light's cast partly corrected, the way a lab prints daylight film
     * ([LabWhiteBalance]): As shot plus negs' `cast`, which [Recipe.rawWhiteBalance] works out
     * from the shot's RAW. Plain As shot when the RAW has no usable colour data.
     */
    Lab("Lab", "as_shot"),
    AsShot("As shot", "as_shot"),
    Daylight("Daylight", "daylight"),
    Tungsten("Tungsten", "tungsten"),
    Custom("Custom", "custom"),
}

/** The film's frame size: grain and halation are sized against it. */
enum class FilmFormat(val label: String, val mm: Float) {
    Cine16("16 mm", 10.26f),
    HalfFrame("Half", 24f),
    Small("35 mm", 35f),
    Medium("120", 60f),
    Large("4×5", 120f),
}

/** Optical glass color filters placed in front of the lens (B&W contrast or tonal shifts). */
enum class ColorFilter(val shortLabel: String, val label: String, val negs: String) {
    None("Off", "None", "none"),
    YellowGreen("X0", "Hoya X0 (yellow-green)", "hoya_x0"),
    Green("X1", "Hoya X1 (green)", "hoya_x1"),
    Yellow("Y2", "Hoya Y2 (yellow)", "hoya_y2"),
    Orange("YA3", "Hoya YA3 (deep yellow)", "hoya_ya3"),
    Red("R1", "Hoya R1 (red)", "hoya_r1"),
}

/** negs' borders. The film ones sit on a white margin; 35 mm needs a 3:2 or 3:4 frame. */
enum class Border(val label: String, val negs: String?) {
    None("None", null),
    White("White", "white"),
    Keyline("Keyline", "keyline"),
    /** A scanned 120 frame edge: black with an irregular border. */
    Film("Film edge", "film"),
    /** A 35 mm strip with sprocket holes and the stock's own edge print. */
    Film35("35 mm frame", "35mm");

    /** Whether negs can frame a photo of [aspect] with this border. */
    fun fits(aspect: Aspect) = this != Film35 || aspect == Aspect.ThreeTwo || aspect == Aspect.FourThree
}

/**
 * How one shot is developed: the film, how it was rated, and the look. Stored beside the
 * shot so it can be developed again with changes (the editor edits this). Silvr's knobs
 * are kept as such and turned into negs parameters at develop time.
 */
data class Recipe(
    /** negs profile id, e.g. kodak_portra_400. */
    val film: String,
    /** Print paper; null prints on the film's own paper. Slides are scanned instead. */
    val paper: String? = null,
    /** Exposure offset in stops: rating the film over or under box speed. */
    val rating: Float = 0f,
    /** Multiplier on the stock's own grain; 0 turns grain off. */
    val grain: Float = 1f,
    /** Multiplier on negs' halation amount. */
    val halation: Float = 1f,
    /** The frame the photo is cropped to. */
    val aspect: Aspect = Aspect.FourThree,
    val whiteBalance: WhiteBalance = WhiteBalance.Lab,
    /** Custom white balance, kelvin. */
    val temperature: Float = 5500f,
    /** Custom white balance tint, 1 = neutral (negs' green–magenta factor). */
    val wbTint: Float = 1f,
    /**
     * Print warmth in colour-correction units: + is warmer (less yellow filtration). Checked
     * on the phone: negs' y_filter_shift +20 prints blue, −20 warm.
     */
    val printWarmth: Float = 0f,
    /** Print tint in colour-correction units: + is more magenta (less magenta filtration). */
    val printTint: Float = 0f,
    val format: FilmFormat = FilmFormat.Small,
    val border: Border = Border.None,
    /**
     * Develop the camera's JPEG instead of the RAW. In dim light the JPEG has the phone's
     * multi-frame noise reduction, which a single RAW frame lacks; in good light the RAW
     * keeps more highlight and colour range.
     */
    val fromCameraJpeg: Boolean = false,
    /** Straightening, degrees clockwise (±10); the frame shrinks to stay inside the turned photo. */
    val straighten: Float = 0f,
    /**
     * The viewfinder's zoom when the shot was taken. Android applies zoom to the preview and the
     * camera's JPEG but never to RAW, so a RAW develop crops its centre by this much.
     */
    val zoom: Float = 1f,
    /** Measured Hoya taking filter in front of the lens. */
    val colorFilter: ColorFilter = ColorFilter.None,
    /** Override development time in minutes for B&W stocks with multiple curve families. */
    val developmentTime: Float? = null,
    /** Specular halation highlight bloom boost in stops (0 = stock default). */
    val halationBoostEv: Float = 0f,
    /** Enlarger paper pre-flashing exposure to soften shadow contrast (0 = off). */
    val preflashExposure: Float = 0f,
    /** Pro-Mist / diffusion filter strength (0 = off). */
    val diffusion: Float = 0f,
    /** Film developer exhaustion (0 = fresh chemistry, 1 = heavily exhausted). */
    val developerExhaustion: Float = 0f,
    /** Scanner unsharp mask (true = negs default [0.7, 0.7], false = pure optical scan [0, 0]). */
    val sharpen: Boolean = true,
    /** Radial cos^4 vintage lens light falloff (0 = off, 1 = ~1.25 EV corner falloff). */
    val lensFalloff: Float = 0f,
    /** Schwarzschild low-light reciprocity failure (0 = off, 1 = shadow compression + channel shift). */
    val reciprocityFailure: Float = 0f,
    /** Oblique film-base TIR cross-layer halation scatter (0 = off, 1 = wide warm amber glow). */
    val obliqueHalation: Float = 0f,
    /** Enlarger Callier condenser contrast effect (0 = diffusion, 1 = collimated condenser). */
    val callierEffect: Float = 0f,
) {
    /** The centre crop a develop from [raw] needs to match the viewfinder (1 for the camera's JPEG). */
    fun zoomCrop(raw: Boolean) = if (raw) zoom.coerceAtLeast(1f) else 1f

    /** Switches to [nextFilm], keeping tonal/warmth balances when [keepBalance] is true. */
    fun switchFilm(nextFilm: String, keepBalance: Boolean = true): Recipe =
        if (keepBalance) {
            copy(film = nextFilm, paper = null, developmentTime = null)
        } else {
            copy(
                film = nextFilm,
                paper = null,
                rating = 0f,
                whiteBalance = WhiteBalance.Lab,
                temperature = 5500f,
                wbTint = 1f,
                printWarmth = 0f,
                printTint = 0f,
                colorFilter = ColorFilter.None,
                developmentTime = null,
                halationBoostEv = 0f,
                preflashExposure = 0f,
                diffusion = 0f,
                developerExhaustion = 0f,
                lensFalloff = 0f,
                reciprocityFailure = 0f,
                obliqueHalation = 0f,
                callierEffect = 0f,
            )
        }

    fun paperOrDefault(catalog: NegsCatalog) = paper ?: catalog.paperFor(film)

    /**
     * negs runtime parameters: only the overrides; negs supplies every other default.
     *
     * Exposure follows the camera's metering, as the viewfinder does, rather than negs'
     * auto exposure, which lifts dim scenes to middle grey. RAW sources restore DNG
     * `BaselineExposure` ([baselineExposureEv]), any HDR darkening ([rawGainEv]), and any
     * empirical sensor calibration ([RAW_CALIBRATION_EV]) via [rawBaselineEv] before adding
     * [rating]. [raw] is whether negs develops the DNG rather than the camera's JPEG, and
     * [rawFacts] what that DNG says about its colour (for Lab white balance) and size (for the
     * scan size).
     */
    fun params(
        catalog: NegsCatalog,
        raw: Boolean,
        rawGainEv: Float = 0f,
        baselineExposureEv: Float = 0f,
        outputColorSpace: String = "sRGB",
        rawFacts: DngFacts? = null,
    ): JSONObject {
        val grainParams = JSONObject()
        if (grain <= 0f) {
            grainParams.put("active", false)
        } else if (grain != 1f) {
            catalog.granularity(film)?.let { g -> grainParams.put("rms_granularity", JSONArray(g.map { it * grain })) }
        }
        val camera = JSONObject()
            .put("auto_exposure", false)
            .put(
                "exposure_compensation_ev",
                (rating + rawBaselineEv(raw, baselineExposureEv, rawGainEv)).toDouble(),
            )
            .put("film_format_mm", format.mm.toDouble())
        if (colorFilter != ColorFilter.None) {
            camera.put("color_filter", colorFilter.negs)
        }
        if (diffusion > 0f) {
            camera.put(
                "diffusion_filter",
                JSONObject().put("active", true).put("strength", diffusion.toDouble()),
            )
        }
        if (lensFalloff > 0f) {
            camera.put("lens_falloff", lensFalloff.toDouble())
        }
        val halationJson = JSONObject().put("halation_amount", halation.toDouble())
        if (halationBoostEv != 0f) {
            halationJson.put("boost_ev", halationBoostEv.toDouble())
        } else if (raw && rawGainEv <= 0f) {
            // A single RAW stops at the sensor's clip, so a lamp has no light above diffuse white
            // to spread; a merge keeps ~2 EV of it. Reconstruct a little, only near the clip.
            halationJson.put("boost_ev", SINGLE_RAW_HALATION_BOOST_EV.toDouble())
                .put("protect_ev", SINGLE_RAW_HALATION_PROTECT_EV.toDouble())
        }
        if (obliqueHalation > 0f) {
            halationJson.put("oblique_scatter", obliqueHalation.toDouble())
        }
        val filmRender = JSONObject()
            .put("grain", grainParams)
            .put("halation", halationJson)
        val devTimes = catalog.profiles[film]?.developmentTimes
        if (developmentTime != null && devTimes != null && devTimes.isNotEmpty()) {
            filmRender.put("development_time", developmentTime.toDouble())
        }
        if (reciprocityFailure > 0f) {
            filmRender.put("reciprocity_failure", reciprocityFailure.toDouble())
        }
        if (developerExhaustion > 0f) {
            filmRender.put(
                "density_curves_morph",
                JSONObject().put("active", true).put("developer_exhaustion", developerExhaustion.toDouble()),
            )
        }
        val params = JSONObject()
            .put("camera", camera)
            .put("film_render", filmRender)
        val io = JSONObject()
        // Slides are scanned directly, not printed.
        if (catalog.positive(film)) io.put("scan_film", true)
        if (outputColorSpace != "sRGB") io.put("output_color_space", outputColorSpace)
        if (raw) {
            io.put("raw_white_balance", rawWhiteBalance(catalog, rawFacts?.color))
            io.put("lens_correction", lensCorrection())
            io.put("raw_chroma_denoise", CHROMA_DENOISE)
            scanLongSidePx(rawFacts?.longSide)?.let { io.put("photo_long_side_px", it) }
        }
        if (io.length() > 0) params.put("io", io)
        if (!sharpen) {
            params.put("scanner", JSONObject().put("unsharp_mask", JSONArray(listOf(0.0, 0.0))))
        }
        params.put("enlarger", enlarger())
        return params
    }

    /**
     * negs' `raw_white_balance` for a RAW whose colour data is [rawColor]. Lab is As shot with
     * the cast from [labCast] (plain As shot without one).
     */
    fun rawWhiteBalance(catalog: NegsCatalog, rawColor: DngColor?): JSONObject {
        val json = JSONObject()
            .put("mode", whiteBalance.negs)
            .put("temperature", temperature.toDouble())
            .put("tint", wbTint.toDouble())
        if (whiteBalance == WhiteBalance.Lab) {
            labCast(catalog, rawColor)?.let { json.put("cast", JSONArray(listOf(it.film.toDouble(), it.light.toDouble()))) }
        }
        return json
    }

    /**
     * The cast Lab white balance leaves on [film] in [rawColor]'s light: a colour negative's lab
     * print, all of it against the film's daylight balance for a slide or black-and-white film.
     * Null without readable colour data.
     */
    fun labCast(catalog: NegsCatalog, rawColor: DngColor?): LabWhiteBalance.Cast? {
        val color = rawColor ?: return null
        val profile = catalog.profiles[film]
        return if (profile?.positive == true || profile?.bw == true) {
            LabWhiteBalance.forFilmBalance(color)
        } else {
            LabWhiteBalance.forNegative(color)
        }
    }

    /**
     * negs' `photo_long_side_px` for a RAW [longSide] px long: the whole frame sized so the
     * photo, after the zoom crop, is about [SCAN_LONG_SIDE_PX] on its long side, like a large
     * lab scan. Null (develop at the RAW's own size) when that would barely shrink it or enlarge it.
     */
    fun scanLongSidePx(longSide: Int?): Int? {
        val source = longSide ?: return null
        val target = (SCAN_LONG_SIDE_PX * zoomCrop(raw = true)).roundToInt()
        return target.takeIf { it < source * 0.95f }
    }

    /**
     * The enlarger. negs' print exposure compensation (on by default) prints the negative so
     * that grey exposed with the camera's exposure offset still prints grey, the way a lab
     * printer auto-corrects: it cancels every offset Silvr sets (rating, the RAW calibration,
     * HDR headroom) for printed films only, so negatives, cinema and B&W came out about 1.5 EV
     * darker than slides. Off, grey at no offset still prints grey and exposure changes show.
     * In colour printing, adding a colour's filter takes that colour out of the print.
     */
    private fun enlarger(): JSONObject {
        val enlarger = JSONObject().put("print_exposure_compensation", false)
        if (printWarmth != 0f || printTint != 0f) {
            enlarger.put("y_filter_shift", -printWarmth.toDouble()).put("m_filter_shift", -printTint.toDouble())
        }
        if (preflashExposure > 0f) {
            enlarger.put("preflash_exposure", preflashExposure.toDouble())
        }
        if (callierEffect > 0f) {
            enlarger.put("callier_effect", callierEffect.toDouble())
        }
        return enlarger
    }

    fun toJson(): JSONObject = JSONObject()
        .put("film", film)
        .put("paper", paper ?: JSONObject.NULL)
        .put("rating", rating.stored())
        .put("grain", grain.stored())
        .put("halation", halation.stored())
        .put("aspect", aspect.name)
        .put("whiteBalance", whiteBalance.name)
        .put("temperature", temperature.stored())
        .put("wbTint", wbTint.stored())
        .put("printWarmth", printWarmth.stored())
        .put("printTint", printTint.stored())
        .put("format", format.name)
        .put("border", border.name)
        .put("fromCameraJpeg", fromCameraJpeg)
        .put("straighten", straighten.stored())
        .put("zoom", zoom.stored())
        .put("colorFilter", colorFilter.name)
        .put("developmentTime", developmentTime?.stored() ?: JSONObject.NULL)
        .put("halationBoostEv", halationBoostEv.stored())
        .put("preflashExposure", preflashExposure.stored())
        .put("diffusion", diffusion.stored())
        .put("developerExhaustion", developerExhaustion.stored())
        .put("sharpen", sharpen)
        .put("lensFalloff", lensFalloff.stored())
        .put("reciprocityFailure", reciprocityFailure.stored())
        .put("obliqueHalation", obliqueHalation.stored())
        .put("callierEffect", callierEffect.stored())

    companion object {
        /**
         * The default scan's long side in pixels: a large 35 mm lab scan (Noritsu/Frontier XL are
         * about 4000–6500, standard about 3000). Grain, halation and the scanner's sharpening
         * then develop at that scale instead of a 12 MP phone frame's, which looks too clinical.
         */
        const val SCAN_LONG_SIDE_PX = 3600

        /** Share of the lens's own vignetting the develop keeps (negs' `keep_vignette`, %). */
        const val KEEP_VIGNETTE_PERCENT = 40

        /** negs' colour noise reduction on RAW develops (0–100; it scales with measured noise). */
        const val CHROMA_DENOISE = 100

        /** Highlight boost for single (unmerged) RAWs, stops, and how far above grey it starts. */
        const val SINGLE_RAW_HALATION_BOOST_EV = 1f
        const val SINGLE_RAW_HALATION_PROTECT_EV = 2.5f

        /** negs' `lens_correction` for every RAW develop: corrections on, some falloff kept. */
        fun lensCorrection(): JSONObject =
            JSONObject().put("enabled", true).put("keep_vignette", KEEP_VIGNETTE_PERCENT)

        /**
         * Exposure added to a phone's DNG so the developed photo lands where the camera's own
         * JPEG did. Measured on the POCO X7 Pro main camera (2026-11-06), a grey wall indoors on
         * Ektachrome 100: +0 EV developed 1.36 EV darker than the JPEG, +1.4 EV 0.80 EV
         * brighter (the film's curve is steeper than 1:1), so about +0.9 EV meets it. One
         * scene so far; refine with more.
         */
        /**
         * Residual per-device RAW calibration EV after DNG `BaselineExposure` (`0xC62A`) and
         * HDR [rawGainEv] are applied. Calibrated on the POCO X7 Pro across 95 shots against
         * live `viewfinder.jpg` (median +0.71 EV, MAE minimum at +0.70 EV) and 33 `camera.jpg`
         * references (+0.83 EV high-ISO / +1.12 EV overall, where still JPEGs lift midtones),
         * avoiding highlight clipping on positive slide stocks.
         */
        const val RAW_CALIBRATION_EV = 0.7f

        fun rawBaselineEv(
            raw: Boolean,
            baselineExposureEv: Float = 0f,
            rawGainEv: Float = 0f,
        ): Float = if (raw) RAW_CALIBRATION_EV + baselineExposureEv + rawGainEv else 0f

        fun fromJson(o: JSONObject) = Recipe(
            film = o.getString("film").trim(),
            paper = o.optString("paper").takeIf { !o.isNull("paper") && it.isNotEmpty() },
            rating = o.optFiniteFloat("rating", 0f),
            grain = o.optFiniteFloat("grain", 1f),
            halation = o.optFiniteFloat("halation", 1f),
            aspect = enumOr(o.optString("aspect"), Aspect.FourThree),
            whiteBalance = enumOr(o.optString("whiteBalance"), WhiteBalance.Lab),
            temperature = o.optFiniteFloat("temperature", 5500f),
            wbTint = o.optFiniteFloat("wbTint", 1f),
            printWarmth = o.optFiniteFloat("printWarmth", 0f),
            printTint = o.optFiniteFloat("printTint", 0f),
            format = enumOr(o.optString("format"), FilmFormat.Small),
            border = enumOr(o.optString("border"), Border.None),
            fromCameraJpeg = o.optBoolean("fromCameraJpeg", false),
            straighten = o.optFiniteFloat("straighten", 0f),
            zoom = o.optFiniteFloat("zoom", 1f),
            colorFilter = enumOr(o.optString("colorFilter"), ColorFilter.None),
            developmentTime = o.optDouble("developmentTime").takeIf { !o.isNull("developmentTime") && !it.isNaN() }?.toFloat()?.takeIf { it.isFinite() },
            halationBoostEv = o.optFiniteFloat("halationBoostEv", 0f),
            preflashExposure = o.optFiniteFloat("preflashExposure", 0f),
            diffusion = o.optFiniteFloat("diffusion", 0f),
            developerExhaustion = o.optFiniteFloat("developerExhaustion", 0f),
            sharpen = o.optBoolean("sharpen", true),
            lensFalloff = o.optFiniteFloat("lensFalloff", 0f),
            reciprocityFailure = o.optFiniteFloat("reciprocityFailure", 0f),
            obliqueHalation = o.optFiniteFloat("obliqueHalation", 0f),
            callierEffect = o.optFiniteFloat("callierEffect", 0f),
        )

        private fun JSONObject.optFiniteFloat(key: String, default: Float): Float =
            optDouble(key, default.toDouble()).toFloat().takeIf { it.isFinite() } ?: default

        /** 0.8f as 0.8 rather than 0.800000011920929. */
        private fun Float.stored(): Double = toString().toDouble()

        private inline fun <reified E : Enum<E>> enumOr(name: String, default: E): E =
            enumValues<E>().firstOrNull { it.name == name } ?: default
    }
}
