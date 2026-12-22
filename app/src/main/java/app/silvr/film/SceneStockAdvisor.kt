package app.silvr.film

import app.silvr.camera.CameraTelemetry
import app.silvr.gl.SceneToneStats
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.roundToInt

enum class SceneCondition(val label: String) {
    NightTungsten("NIGHT · TUNGSTEN"),
    NightLowLight("NIGHT · LOW LIGHT"),
    DimWarm("DIM · WARM LIGHT"),
    DimNeutral("INDOOR · LOW LIGHT"),
    Portrait("PORTRAIT"),
    PortraitDim("PORTRAIT · DIM"),
    HighContrast("HIGH CONTRAST"),
    VividDaylight("BRIGHT · VIVID"),
    BrightDaylight("BRIGHT DAYLIGHT"),
    BalancedShade("EVEN / SHADE"),
}

enum class AdvisorConfidence(val label: String) {
    High("High conf."),
    Moderate("Moderate"),
    Uncertain("Mixed light"),
}

data class StockRecommendation(
    val stock: FilmStock,
    val reason: String,
    val score: Float,
)

data class StockAdvice(
    val condition: SceneCondition,
    val confidence: AdvisorConfidence,
    val ev100: Float,
    val kelvin: Int?,
    val picks: List<StockRecommendation>,
    val activeWarning: String?,
    val currentIsStrongMatch: Boolean,
) {
    val topStock: FilmStock? get() = picks.firstOrNull()?.stock
}

data class SceneInputs(
    val ev100: Float,
    val ambientKelvin: Int?,
    val offPlanckianTint: Float,
    val kelvinJitter: Float,
    val faceCount: Int,
    val focusDiopters: Float?,
    val dynamicRangeEv: Float,
    val highlightFraction: Float,
    val shadowFraction: Float,
    val meanChroma: Float,
    val wbLocked: Boolean,
)

/**
 * Pure physics- and emulsion-grounded stock recommendation scorer.
 *
 * Uses photometric EV100, device-calibrated AWB Kelvin / Planckian tint stability, hardware
 * face detections, and pre-film scene dynamic range/saturation without altering any LUTs,
 * darkroom curves, or manual camera controls.
 */
object SceneStockAdvisor {

    fun computeEv100(exposureNs: Long, iso: Int, aperture: Float): Float {
        if (exposureNs <= 0L || iso <= 0 || aperture <= 0.1f) return 10f
        val tSec = exposureNs / 1_000_000_000.0
        val evApertureTime = log2((aperture * aperture) / tSec)
        val isoShift = log2(iso / 100.0)
        return (evApertureTime - isoShift).toFloat().coerceIn(-4f, 18f)
    }

    /** Builds a snapshot [SceneInputs] from a single [CameraTelemetry] frame (without GL tone readback). */
    fun inputsFromTelemetry(telemetry: CameraTelemetry): SceneInputs? {
        if (telemetry.exposureNs <= 0L || telemetry.iso <= 0) return null
        return SceneInputs(
            ev100 = computeEv100(telemetry.exposureNs, telemetry.iso, telemetry.aperture),
            ambientKelvin = if (telemetry.wbLocked) null else telemetry.ambientKelvin,
            offPlanckianTint = if (telemetry.wbLocked) 0f else telemetry.offPlanckianTint,
            kelvinJitter = 0f,
            faceCount = telemetry.faceCount,
            focusDiopters = telemetry.focusDiopters,
            dynamicRangeEv = 4.2f,
            highlightFraction = 0f,
            shadowFraction = 0f,
            meanChroma = 0.14f,
            wbLocked = telemetry.wbLocked,
        )
    }

    fun evaluate(
        stocks: List<FilmStock>,
        activeStock: FilmStock,
        inputs: SceneInputs,
        preferBaked: Boolean = true,
        cinemaOnly: Boolean = false,
    ): StockAdvice? {
        if (stocks.isEmpty()) return null
        val pool = if (cinemaOnly) stocks.filter(VideoStocks::isCinemaStock).ifEmpty { stocks } else stocks
        val condition = classifyCondition(inputs)
        val confidence = classifyConfidence(inputs)
        val scores = pool.associateWith { scoreStock(it, condition, confidence, inputs, preferBaked) }

        // Pick top 3 diverse emulsion families so push variants don't crowd the suggestions.
        val sortedAll = pool.sortedWith(
            compareByDescending<FilmStock> { scores[it]?.first ?: Float.NEGATIVE_INFINITY }
                .thenByDescending { if (preferBaked) it.baked else false }
                .thenBy { it.name },
        )
        val picks = mutableListOf<StockRecommendation>()
        val usedFamilies = mutableSetOf<String>()
        for (candidate in sortedAll) {
            if (isExperimental(candidate)) continue
            val family = familyKey(candidate)
            if (usedFamilies.add(family)) {
                val (sc, reason) = scores[candidate] ?: continue
                picks += StockRecommendation(candidate, reason, sc)
                if (picks.size == 3) break
            }
        }
        if (picks.size < 3) {
            for (candidate in sortedAll) {
                if (picks.any { it.stock.id == candidate.id }) continue
                val (sc, reason) = scores[candidate] ?: continue
                picks += StockRecommendation(candidate, reason, sc)
                if (picks.size == 3) break
            }
        }

        val activeWarning = warningFor(activeStock, condition, inputs)
        val activeScore = scores[activeStock]?.first
            ?: scoreStock(activeStock, condition, confidence, inputs, preferBaked).first
        val topScore = picks.firstOrNull()?.score ?: Float.NEGATIVE_INFINITY
        val inTop3 = picks.any { it.stock.id == activeStock.id }
        val currentIsStrongMatch = activeWarning == null && (inTop3 || (topScore - activeScore) <= 4f)

        return StockAdvice(
            condition = condition,
            confidence = confidence,
            ev100 = (inputs.ev100 * 2f).roundToInt() / 2f,
            kelvin = inputs.ambientKelvin?.let { ((it + 50) / 100) * 100 },
            picks = picks,
            activeWarning = activeWarning,
            currentIsStrongMatch = currentIsStrongMatch,
        )
    }

    internal fun classifyCondition(inputs: SceneInputs): SceneCondition {
        val warmArtificial = inputs.ambientKelvin != null && inputs.ambientKelvin <= 3850
        val highDr = inputs.dynamicRangeEv >= 6.8f ||
            (inputs.highlightFraction >= 0.04f && inputs.shadowFraction >= 0.24f)
        return when {
            inputs.ev100 < 5.6f && warmArtificial -> SceneCondition.NightTungsten
            inputs.ev100 < 5.2f -> SceneCondition.NightLowLight
            inputs.faceCount > 0 && inputs.ev100 < 8.0f -> SceneCondition.PortraitDim
            inputs.faceCount > 0 -> SceneCondition.Portrait
            inputs.ev100 < 8.2f && warmArtificial -> SceneCondition.DimWarm
            inputs.ev100 < 7.8f -> SceneCondition.DimNeutral
            highDr -> SceneCondition.HighContrast
            inputs.ev100 >= 11.2f && inputs.meanChroma >= 0.19f -> SceneCondition.VividDaylight
            inputs.ev100 >= 11.4f -> SceneCondition.BrightDaylight
            else -> SceneCondition.BalancedShade
        }
    }

    internal fun classifyConfidence(inputs: SceneInputs): AdvisorConfidence {
        val mixedOrUnstable = inputs.offPlanckianTint >= 0.25f || inputs.kelvinJitter >= 650f
        if (mixedOrUnstable) return AdvisorConfidence.Uncertain
        val strongCue = inputs.faceCount > 0 ||
            inputs.ev100 < 5.5f ||
            inputs.ev100 >= 11.5f ||
            (inputs.ambientKelvin != null && inputs.ambientKelvin <= 3700 && !inputs.wbLocked)
        return if (strongCue && !inputs.wbLocked) AdvisorConfidence.High else AdvisorConfidence.Moderate
    }

    private fun scoreStock(
        stock: FilmStock,
        condition: SceneCondition,
        confidence: AdvisorConfidence,
        inputs: SceneInputs,
        preferBaked: Boolean = true,
    ): Pair<Float, String> {
        var score = if (preferBaked && stock.baked) 2.5f else 0f
        var primaryReason = ""
        var bestComponent = Float.NEGATIVE_INFINITY

        fun note(delta: Float, reason: String) {
            score += delta
            if (delta > bestComponent && reason.isNotEmpty()) {
                bestComponent = delta
                primaryReason = reason
            }
        }

        // 1. Speed vs ambient EV100
        val neededIso = when {
            inputs.ev100 < 4.5f -> 800f
            inputs.ev100 < 7.5f -> 400f
            inputs.ev100 < 10.5f -> 200f
            else -> 100f
        }
        val isoDiffStops = abs(log2(max(stock.iso, 25) / neededIso))
        when {
            inputs.ev100 < 6.0f && stock.iso >= 500 -> note(20f - isoDiffStops * 2f, "ISO ${stock.iso} dim")
            inputs.ev100 < 6.0f && stock.iso <= 100 -> note(-22f, "")
            inputs.ev100 >= 11.4f && stock.iso <= 200 -> note(14f - isoDiffStops * 2f, "ISO ${stock.iso} fine")
            inputs.ev100 >= 11.4f && stock.iso >= 800 -> note(-12f, "")
            else -> note(9f - isoDiffStops * 3f, "ISO ${stock.iso}")
        }

        // 2. Color balance vs measured Kelvin
        val kelvin = inputs.ambientKelvin
        if (stock.tungsten) {
            when {
                kelvin != null && kelvin <= 3750 -> note(28f, "3200K balanced")
                condition == SceneCondition.NightLowLight -> note(6f, "Night cine")
                kelvin != null && kelvin >= 4800 && inputs.ev100 >= 8.5f -> note(-24f, "")
                else -> note(-8f, "")
            }
        } else if (!stock.bw && kelvin != null && kelvin <= 3500 && inputs.ev100 < 7.5f) {
            note(-4f, "")
        } else if (condition == SceneCondition.NightLowLight && !stock.bw && !stock.reversal && stock.iso >= 500) {
            note(12f, "Natural night")
        } else if (condition == SceneCondition.NightLowLight && stock.bw && stock.iso >= 1600) {
            note(13f, "Ultra-dim B&W")
        }

        // 3. Dynamic range / highlight protection against E-6 slide clipping
        val highDr = condition == SceneCondition.HighContrast ||
            inputs.dynamicRangeEv >= 6.5f ||
            inputs.highlightFraction >= 0.04f
        if (stock.reversal) {
            if (highDr || inputs.ev100 < 6.0f) {
                note(-26f, "")
            } else if (condition == SceneCondition.VividDaylight || condition == SceneCondition.BrightDaylight) {
                note(12f, "Rich E-6 slide")
            }
        } else if (!stock.bw && highDr) {
            note(11f, "Wide DR")
        }

        // 4. Portrait / skin tone alignment
        if (inputs.faceCount > 0) {
            when {
                stock.id in PORTRAIT_STARS -> note(26f, "Soft skin")
                stock.id in FRIENDLY_COLOR_FOR_FACES -> note(14f, "Warm skin")
                stock.id in HARSH_SKIN_STOCKS -> note(-28f, "")
                stock.bw && stock.id in BW_PORTRAIT_STARS -> note(8f, "Mono portrait")
            }
        }

        // 5. Night speculars & halation
        val hasSpecularGlow = inputs.ev100 < 7.2f && inputs.highlightFraction >= 0.008f
        val haloPeak = stock.halation.strength.maxOrNull() ?: 0f
        if (hasSpecularGlow && haloPeak >= 0.14f) {
            note(14f, "Halation glow")
        }

        // 6. Vivid daylight & landscapes (non-portrait)
        val farFocus = inputs.focusDiopters != null && inputs.focusDiopters <= 0.6f
        if (inputs.faceCount == 0 && (condition == SceneCondition.VividDaylight || condition == SceneCondition.BrightDaylight)) {
            if (stock.id in LANDSCAPE_VIVID_STARS && !highDr) {
                note(if (farFocus) 20f else 15f, "Vivid · fine")
            } else if (stock.id in DAYLIGHT_ALLROUNDERS) {
                note(11f, "Clean daylight")
            }
        }

        // 7. Mixed / uncertain lighting resilience
        if (confidence == AdvisorConfidence.Uncertain) {
            when {
                stock.bw && stock.id in BW_ALLROUNDERS -> note(15f, "Mixed B&W")
                stock.id in MIXED_LIGHT_FORGIVING -> note(14f, "Forgiving DR")
            }
        }

        // 8. General all-rounder baseline so Portra 400 / Vision3 250D / HP5+ anchor shade
        if (condition == SceneCondition.BalancedShade || condition == SceneCondition.DimNeutral) {
            when (stock.id) {
                "kodak_portra_400", "fujifilm_pro_400h", "kodak_vision3_250d", "cinestill_400d" ->
                    note(12f, "Latitude")
                "kodak_gold_200", "fujifilm_c200" ->
                    note(8f, "Warm daylight")
                "ilford_hp5_plus", "kodak_trix400_d76_8min" ->
                    note(6f, "400 B&W")
            }
        }

        if (isExperimental(stock)) score -= 40f

        if (primaryReason.isEmpty()) {
            primaryReason = when {
                stock.bw -> "Monochrome · ISO ${stock.iso}"
                stock.tungsten -> "3200K · ISO ${stock.iso}"
                stock.reversal -> "Slide · ISO ${stock.iso}"
                else -> "C-41/Cine · ISO ${stock.iso}"
            }
        }
        return score to primaryReason
    }

    private fun warningFor(
        stock: FilmStock,
        condition: SceneCondition,
        inputs: SceneInputs,
    ): String? = when {
        stock.reversal && (condition == SceneCondition.HighContrast || inputs.dynamicRangeEv >= 6.8f) ->
            "High contrast (~${inputs.dynamicRangeEv.roundToInt()} EV) — slide highlights may clip"
        stock.reversal && inputs.ev100 < 5.5f && inputs.highlightFraction >= 0.01f ->
            "Low light with bright spots — slide latitude is narrow"
        stock.tungsten && inputs.ambientKelvin != null && inputs.ambientKelvin >= 4900 && inputs.ev100 >= 8.5f ->
            "3200K tungsten film in ~${inputs.ambientKelvin}K daylight shifts cool"
        !stock.tungsten && !stock.bw && inputs.ev100 < 6.0f && inputs.ambientKelvin != null && inputs.ambientKelvin <= 3300 ->
            "Warm ~${inputs.ambientKelvin}K light — 800T / 500T balances amber casts"
        stock.iso <= 100 && inputs.ev100 < 5.2f ->
            "Slow ISO ${stock.iso} in dim light — ISO 400–800 avoids blur"
        inputs.faceCount > 0 && stock.id in HARSH_SKIN_STOCKS ->
            "High saturation/contrast may exaggerate skin reds"
        else -> null
    }

    internal fun familyKey(stock: FilmStock): String {
        val base = stock.id.replace(Regex("_push\\d+$"), "")
        return when {
            base.startsWith("kodak_portra_") -> "kodak_portra"
            base.startsWith("kodak_kodachrome_") -> "kodak_kodachrome"
            base.startsWith("fujifilm_velvia_") -> "fujifilm_velvia"
            base.startsWith("agfa_agfachrome_") -> "agfa_agfachrome"
            base.startsWith("fujifilm_eterna") -> "fujifilm_eterna"
            else -> base
        }
    }

    private fun isExperimental(stock: FilmStock): Boolean = stock.id in EXPERIMENTAL_STOCKS

    private val PORTRAIT_STARS = setOf(
        "kodak_portra_400", "kodak_portra_160", "kodak_portra_800",
        "kodak_portra_800_push1", "fujifilm_pro_400h", "fujifilm_pro_160ns", "fujifilm_astia_100f",
    )
    private val FRIENDLY_COLOR_FOR_FACES = setOf(
        "kodak_gold_200", "fujifilm_c200", "cinestill_400d", "kodak_vision3_250d",
    )
    private val HARSH_SKIN_STOCKS = setOf(
        "kodak_ektar_100", "fujifilm_velvia_50", "fujifilm_velvia_100",
        "lomography_lomochrome_metropolis", "lomography_lomochrome_turquoise",
        "kodak_aerochrome_1443", "fotufilm_infrared_color", "harman_phoenix_200",
    )
    private val BW_PORTRAIT_STARS = setOf("ilford_hp5_plus", "ilford_fp4_plus", "kodak_trix400_d76_8min")
    private val BW_ALLROUNDERS = setOf("ilford_hp5_plus", "kodak_trix400_d76_8min", "kodak_doublex", "ilford_delta_3200")
    private val LANDSCAPE_VIVID_STARS = setOf(
        "kodak_ektar_100", "fujifilm_velvia_100", "fujifilm_velvia_50",
        "fujifilm_provia_100f", "kodak_ektachrome_100", "kodak_vision3_50d", "kodak_kodachrome_64",
    )
    private val DAYLIGHT_ALLROUNDERS = setOf(
        "kodak_gold_200", "fujifilm_c200", "kodak_portra_160", "kodak_portra_400", "cinestill_400d",
    )
    private val MIXED_LIGHT_FORGIVING = setOf(
        "kodak_portra_400", "kodak_portra_800", "kodak_vision3_250d", "kodak_vision3_500t", "fujifilm_pro_400h",
    )
    private val EXPERIMENTAL_STOCKS = setOf(
        "kodak_aerochrome_1443", "fotufilm_infrared_color",
        "lomography_lomochrome_metropolis", "lomography_lomochrome_turquoise", "harman_phoenix_200",
    )
}

/**
 * Stateful temporal smoother & hysteresis filter so live viewfinder recommendations stay steady
 * across brief blinks, AWB shifts, or camera pans.
 */
class SceneAdvisorTracker(
    private val dwellMs: Long = 1200L,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private var evEma: Float? = null
    private var drEma = 4.2f
    private var hiEma = 0f
    private var shEma = 0f
    private var chromaEma = 0.14f
    private var tintEma = 0f
    private var kelvinEma: Float? = null
    private val kelvinWindow = ArrayDeque<Int>(8)
    private var lastFaceCount = 0
    private var faceHoldUntilMs = 0L

    private var committedCondition: SceneCondition? = null
    private var committedAdvice: StockAdvice? = null
    private var committedInputs: SceneInputs? = null
    private var committedStockId: String? = null
    private var committedCinemaOnly: Boolean = false
    private var pendingCondition: SceneCondition? = null
    private var pendingSinceMs = 0L

    private var latestTelemetry: CameraTelemetry? = null
    private var toneMeasured = false

    private fun currentInputs(): SceneInputs? {
        val tel = latestTelemetry ?: return null
        if (tel.exposureNs <= 0L || tel.iso <= 0) return null
        val jitter = if (kelvinWindow.size >= 3) {
            ((kelvinWindow.maxOrNull() ?: 0) - (kelvinWindow.minOrNull() ?: 0)).toFloat()
        } else {
            0f
        }
        return SceneInputs(
            ev100 = evEma ?: SceneStockAdvisor.computeEv100(tel.exposureNs, tel.iso, tel.aperture),
            ambientKelvin = kelvinEma?.roundToInt(),
            offPlanckianTint = tintEma,
            kelvinJitter = jitter,
            faceCount = lastFaceCount,
            focusDiopters = tel.focusDiopters,
            dynamicRangeEv = drEma,
            highlightFraction = hiEma,
            shadowFraction = shEma,
            meanChroma = chromaEma,
            wbLocked = tel.wbLocked,
        )
    }

    /** Returns the latest smoothed [SceneInputs] and whether pre-film GL tone stats were sampled. */
    fun latestSnapshot(): Pair<SceneInputs, Boolean>? {
        val inputs = currentInputs() ?: return null
        return inputs to toneMeasured
    }

    fun updateTelemetry(
        telemetry: CameraTelemetry,
        stocks: List<FilmStock>,
        activeStock: FilmStock,
        cinemaOnly: Boolean = false,
    ): StockAdvice? {
        latestTelemetry = telemetry
        val now = if (telemetry.timestampMs > 0L) telemetry.timestampMs else clockMs()
        val rawEv = SceneStockAdvisor.computeEv100(telemetry.exposureNs, telemetry.iso, telemetry.aperture)
        evEma = lerpNullable(evEma, rawEv, 0.28f)
        if (telemetry.ambientKelvin != null && !telemetry.wbLocked) {
            val k = telemetry.ambientKelvin.toFloat()
            kelvinEma = lerpNullable(kelvinEma, k, 0.25f)
            tintEma = lerp(tintEma, telemetry.offPlanckianTint, 0.25f)
            if (kelvinWindow.size >= 6) kelvinWindow.removeFirst()
            kelvinWindow.addLast(telemetry.ambientKelvin)
        } else if (telemetry.wbLocked) {
            kelvinEma = null
            kelvinWindow.clear()
            tintEma = 0f
        }
        if (telemetry.faceCount > 0) {
            lastFaceCount = telemetry.faceCount
            faceHoldUntilMs = now + 1500L
        } else if (now > faceHoldUntilMs) {
            lastFaceCount = 0
        }
        return recompute(stocks, activeStock, now, cinemaOnly)
    }

    fun updateTone(
        tone: SceneToneStats,
        stocks: List<FilmStock>,
        activeStock: FilmStock,
        cinemaOnly: Boolean = false,
    ): StockAdvice? {
        if (!toneMeasured) {
            drEma = tone.dynamicRangeEv
            hiEma = tone.highlightFraction
            shEma = tone.shadowFraction
            chromaEma = tone.meanChroma
            toneMeasured = true
        } else {
            drEma = lerp(drEma, tone.dynamicRangeEv, 0.35f)
            hiEma = lerp(hiEma, tone.highlightFraction, 0.35f)
            shEma = lerp(shEma, tone.shadowFraction, 0.35f)
            chromaEma = lerp(chromaEma, tone.meanChroma, 0.35f)
        }
        if (latestTelemetry == null) return null
        return recompute(stocks, activeStock, clockMs(), cinemaOnly)
    }

    fun reevaluateStock(
        stocks: List<FilmStock>,
        activeStock: FilmStock,
        cinemaOnly: Boolean = false,
    ): StockAdvice? {
        if (latestTelemetry == null) return null
        return recompute(stocks, activeStock, clockMs(), cinemaOnly)
    }

    private fun recompute(
        stocks: List<FilmStock>,
        activeStock: FilmStock,
        nowMs: Long,
        cinemaOnly: Boolean,
    ): StockAdvice? {
        val inputs = currentInputs() ?: return null
        val candidate = SceneStockAdvisor.evaluate(stocks, activeStock, inputs, cinemaOnly = cinemaOnly) ?: return null
        val prev = committedCondition
        if (prev == null || prev == candidate.condition) {
            committedCondition = candidate.condition
            committedAdvice = candidate
            committedInputs = inputs
            committedStockId = activeStock.id
            committedCinemaOnly = cinemaOnly
            pendingCondition = null
            return candidate
        }
        if (pendingCondition != candidate.condition) {
            pendingCondition = candidate.condition
            pendingSinceMs = nowMs
        }
        return if (nowMs - pendingSinceMs >= dwellMs) {
            committedCondition = candidate.condition
            pendingCondition = null
            quantizeStable(candidate).also {
                committedAdvice = it
                committedInputs = inputs
                committedStockId = activeStock.id
                committedCinemaOnly = cinemaOnly
            }
        } else {
            val held = committedAdvice?.takeIf {
                committedStockId == activeStock.id && committedCinemaOnly == cinemaOnly
            } ?: committedInputs?.let {
                SceneStockAdvisor.evaluate(stocks, activeStock, it, cinemaOnly = cinemaOnly)
            }?.let(::quantizeStable)?.also {
                committedAdvice = it
                committedStockId = activeStock.id
                committedCinemaOnly = cinemaOnly
            }
            held ?: quantizeStable(candidate.copy(condition = prev))
        }
    }

    private fun quantizeStable(advice: StockAdvice): StockAdvice = advice.copy(
        picks = advice.picks.map { it.copy(score = it.score.roundToInt().toFloat()) },
    )

    private fun lerp(a: Float, b: Float, alpha: Float): Float = a + (b - a) * alpha
    private fun lerpNullable(a: Float?, b: Float, alpha: Float): Float = if (a == null) b else lerp(a, b, alpha)
}
