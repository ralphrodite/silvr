package app.silvr.film

import app.silvr.engine.NegsCatalog
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Result of a universal scene-aware Auto edit in the Editor. */
data class AutoEditResult(
    val recipe: Recipe,
    val changes: List<String>,
    val summary: String,
)

/**
 * Scene-aware universal Auto Edit solver for the Editor.
 *
 * Uses [EditorSceneAnalysis], [StockAdvice] (top film stock across all 62 negs profiles),
 * negs' highlight-safe exposure placement, and visual horizon tilt to compute a complete
 * darkroom recipe — changing only settings whose physical scene conditions cross a deadband,
 * and leaving framing, format, border, source, and un-triggered settings untouched.
 */
object EditorAutoEdit {
    internal const val EXPOSURE_DEADBAND_EV = 0.2f
    internal const val TILT_MIN_DEG = 0.5f
    internal const val TILT_MAX_DEG = 5.0f
    internal const val TILT_CHANGE_DEADBAND_DEG = 0.4f

    /**
     * Stage 1 (pure): builds the target film, darkroom tone, print balance, and optical mood
     * recipe BEFORE running `placeAutoExposure`, so negs meters exposure directly against the
     * target film stock and filters. Resets `rating` to `0f` only on the seed returned for metering.
     */
    fun prepareExposureSeed(
        current: Recipe,
        catalog: NegsCatalog,
        stocks: List<FilmStock>,
        analysis: EditorSceneAnalysis?,
        advice: StockAdvice?,
    ): Recipe {
        val topPick = advice?.topStock
        val targetFilm = topPick?.id?.takeIf { it in catalog.profiles } ?: current.film
        val switchedFilm = targetFilm != current.film
        val profile = catalog.profiles[targetFilm]
        val stock = topPick?.takeIf { it.id == targetFilm } ?: stocks.firstOrNull { it.id == targetFilm }
        val positive = profile?.positive ?: stock?.reversal ?: catalog.positive(targetFilm)
        val bw = profile?.bw ?: stock?.bw ?: false
        val tungsten = stock?.tungsten ?: (targetFilm in TUNGSTEN_STOCK_IDS)

        val inputs = analysis?.inputs
        val exposureSec = analysis?.exposureSec

        var printWarmth = 0f
        var printTint = 0f
        var preflash = 0f
        var callier = 0f
        var colorFilter = ColorFilter.None
        var reciprocity = 0f
        var diffusion = 0f
        var halationBoost = 0f
        var obliqueHalation = 0f

        if (inputs != null) {
            val kelvin = inputs.ambientKelvin
            val isPortrait = inputs.faceCount > 0
            val highContrast = inputs.dynamicRangeEv >= 6.8f &&
                (inputs.shadowFraction >= 0.18f || inputs.highlightFraction >= 0.025f)
            val flatLowContrast = inputs.dynamicRangeEv <= 3.6f &&
                inputs.shadowFraction < 0.06f &&
                inputs.highlightFraction < 0.01f

            // Print colour balance on colour negative prints only (slides are scanned directly).
            if (!positive && !bw && !inputs.wbLocked) {
                if (isPortrait && kelvin != null) {
                    when {
                        kelvin >= 6000 -> printWarmth = 2f
                        kelvin <= 3400 && !tungsten -> printWarmth = -2f
                    }
                }
                // Classic indoor fluorescent / mixed-LED green cast compensation.
                if (inputs.offPlanckianTint >= 0.28f && inputs.ev100 <= 8.5f) {
                    printTint = 2f
                }
            }

            // Enlarger contrast shaping on negative prints only.
            if (!positive) {
                when {
                    highContrast -> preflash = if (inputs.dynamicRangeEv >= 7.8f && inputs.shadowFraction >= 0.25f) 0.06f else 0.04f
                    flatLowContrast -> callier = 0.30f
                }
            }

            // Optical contrast filters on B&W emulsions only.
            if (bw) {
                colorFilter = when {
                    isPortrait -> ColorFilter.YellowGreen
                    inputs.ev100 >= 11.5f && inputs.meanChroma >= 0.20f -> ColorFilter.Yellow
                    else -> ColorFilter.None
                }
            }

            // True Schwarzschild low-light reciprocity regime (long shutter + dim scene).
            if (exposureSec != null && exposureSec >= 0.5 && inputs.ev100 <= 2.5f) {
                reciprocity = if (exposureSec >= 2.0) 0.40f else 0.25f
            }

            // Subtle optical mood: mist diffusion only on backlit/harsh portraits.
            if (isPortrait && (inputs.highlightFraction >= 0.02f || inputs.dynamicRangeEv >= 6.4f)) {
                diffusion = 0.15f
            }

            // Subtle night specular halation lift only on dark scenes with bright point highlights.
            if (!bw && inputs.ev100 <= 3.5f && inputs.highlightFraction >= 0.015f) {
                val strongNativeHalo = (stock?.halation?.strength?.maxOrNull() ?: 0f) >= 0.12f
                halationBoost = if (strongNativeHalo) 0.4f else 0.6f
                obliqueHalation = 0.20f
            }
        }

        val nextPaper = when {
            positive -> null
            switchedFilm -> null
            else -> current.paper
        }
        val nextDevTime = if (switchedFilm) null else current.developmentTime

        return current.copy(
            film = targetFilm,
            paper = nextPaper,
            rating = 0f,
            printWarmth = printWarmth,
            printTint = printTint,
            colorFilter = colorFilter,
            developmentTime = nextDevTime,
            halationBoostEv = halationBoost,
            preflashExposure = preflash,
            diffusion = diffusion,
            reciprocityFailure = reciprocity,
            obliqueHalation = obliqueHalation,
            callierEffect = callier,
        )
    }

    /**
     * Stage 2 (pure): merges the metered exposure placement and visual horizon tilt into [seed]
     * using conservative deadbands, and formats a concise summary of only what actually changed.
     */
    fun finalize(
        current: Recipe,
        seed: Recipe,
        catalog: NegsCatalog,
        placedRatingEv: Float? = null,
        estimatedTiltDeg: Float? = null,
    ): AutoEditResult {
        val switchedFilm = seed.film != current.film

        // Exposure: keep current rating (or box speed 0 EV after a film switch) if placement is within deadband.
        val baseRating = if (switchedFilm) 0f else current.rating
        val finalRating = if (placedRatingEv != null && placedRatingEv.isFinite()) {
            val snapped = ((placedRatingEv * 10f).roundToInt() / 10f).coerceIn(-3f, 3f)
            if (abs(snapped - baseRating) >= EXPOSURE_DEADBAND_EV) snapped else baseRating
        } else {
            baseRating
        }

        // Horizon tilt: only level clear rectilinear tilt in [0.5°, 5.0°] (skip noise & Dutch tilts).
        val finalTilt = if (estimatedTiltDeg != null && estimatedTiltDeg.isFinite()) {
            val snapped = ((estimatedTiltDeg * 10f).roundToInt() / 10f).coerceIn(-10f, 10f)
            val inRange = abs(snapped) in TILT_MIN_DEG..TILT_MAX_DEG
            if (inRange && abs(snapped - current.straighten) >= TILT_CHANGE_DEADBAND_DEG) snapped else current.straighten
        } else {
            current.straighten
        }

        val finalRecipe = seed.copy(
            rating = finalRating,
            straighten = finalTilt,
        )

        val changes = describeChanges(current, finalRecipe, catalog)
        val summary = if (changes.isEmpty()) {
            "Auto: already balanced"
        } else {
            "Auto: ${changes.take(3).joinToString(" · ")}"
        }
        return AutoEditResult(finalRecipe, changes, summary)
    }

    /** True while [committed] still matches the exact recipe produced by the active Auto toggle. */
    fun isToggleActive(committed: Recipe, autoApplied: Recipe?): Boolean =
        autoApplied != null && committed == autoApplied

    internal fun describeChanges(before: Recipe, after: Recipe, catalog: NegsCatalog): List<String> = buildList {
        if (after.film != before.film) {
            val fullName = catalog.profiles[after.film]?.name ?: after.film
            val short = fullName.substringAfter(' ', fullName)
            add(short)
        }
        if (abs(after.rating - before.rating) >= 0.05f) {
            val sign = if (after.rating > 0f) "+" else ""
            add("Exp $sign${"%.1f".format(Locale.US, after.rating)}")
        }
        if (abs(after.printWarmth - before.printWarmth) >= 0.5f || abs(after.printTint - before.printTint) >= 0.5f) {
            add("Balance")
        }
        if (abs(after.preflashExposure - before.preflashExposure) >= 0.005f) {
            add("Preflash")
        }
        if (abs(after.callierEffect - before.callierEffect) >= 0.02f) {
            add("Contrast")
        }
        if (after.colorFilter != before.colorFilter) {
            add(after.colorFilter.shortLabel)
        }
        if (abs(after.diffusion - before.diffusion) >= 0.02f) {
            add("Mist")
        }
        if (abs(after.halationBoostEv - before.halationBoostEv) >= 0.05f ||
            abs(after.obliqueHalation - before.obliqueHalation) >= 0.02f
        ) {
            add("Glow")
        }
        if (abs(after.reciprocityFailure - before.reciprocityFailure) >= 0.02f) {
            add("Recip")
        }
        if (abs(after.straighten - before.straighten) >= 0.05f) {
            val sign = if (after.straighten > 0f) "+" else ""
            add("Tilt $sign${"%.1f".format(Locale.US, after.straighten)}°")
        }
    }
}
