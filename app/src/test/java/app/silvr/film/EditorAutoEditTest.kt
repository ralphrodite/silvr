package app.silvr.film

import app.silvr.engine.NegsCatalog
import app.silvr.settings.Aspect
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorAutoEditTest {

    private val catalog = NegsCatalog(
        JSONObject(
            """
            {"profiles": [
              {"id": "kodak_portra_400", "name": "Kodak Portra 400", "paper": false, "positive": false, "bw": false},
              {"id": "cinestill_800t", "name": "CineStill 800T", "paper": false, "positive": false, "bw": false},
              {"id": "kodak_ektachrome_100", "name": "Kodak Ektachrome 100", "paper": false, "positive": true, "bw": false},
              {"id": "ilford_hp5_plus", "name": "Ilford HP5 Plus 400", "paper": false, "positive": false, "bw": true},
              {"id": "kodak_endura", "name": "Kodak Endura", "paper": true, "positive": false, "bw": false}
            ]}
            """.trimIndent(),
        ),
    )

    private fun stock(id: String, name: String, bw: Boolean = false, reversal: Boolean = false, tungsten: Boolean = false, halo: Float = 0.02f) = FilmStock(
        id = id,
        name = name,
        printName = if (reversal) "Scanned" else "Endura",
        lutFile = "",
        lutSize = 33,
        lutColumns = 6,
        stopsAboveMidgray = 4f,
        cine = false,
        reversal = reversal,
        filmFormatMm = 35f,
        halation = Halation(floatArrayOf(halo, 0f, 0f), floatArrayOf(65f, 65f, 65f), 2, 0.5f, true, floatArrayOf(2f, 2f, 2f), floatArrayOf(9f, 9f, 9f), floatArrayOf(0.5f, 0.5f, 0.5f)),
        grain = Grain(0.2f, floatArrayOf(1f, 1f, 1f), floatArrayOf(0.9f, 0.9f, 0.9f), 0.5f),
        bw = bw,
        tungsten = tungsten,
    )

    private val stocks = listOf(
        stock("kodak_portra_400", "Kodak Portra 400"),
        stock("cinestill_800t", "CineStill 800T", tungsten = true, halo = 0.24f),
        stock("kodak_ektachrome_100", "Kodak Ektachrome 100", reversal = true),
        stock("ilford_hp5_plus", "Ilford HP5 Plus 400", bw = true),
    )

    private fun adviceFor(stockId: String, condition: SceneCondition = SceneCondition.BalancedShade) = StockAdvice(
        condition = condition,
        confidence = AdvisorConfidence.High,
        ev100 = 10f,
        kelvin = 5400,
        picks = listOf(StockRecommendation(stocks.first { it.id == stockId }, "Fits scene", 90f)),
        activeWarning = null,
        currentIsStrongMatch = true,
    )

    @Test
    fun balancedSceneWithinDeadbandsChangesNothing() {
        val current = Recipe(
            film = "kodak_portra_400",
            aspect = Aspect.ThreeTwo,
            format = FilmFormat.Medium,
            border = Border.White,
            grain = 1.25f,
        )
        val analysis = EditorSceneAnalysis(
            inputs = SceneInputs(
                ev100 = 10.2f,
                ambientKelvin = 5400,
                offPlanckianTint = 0.04f,
                kelvinJitter = 60f,
                faceCount = 0,
                focusDiopters = 0.5f,
                dynamicRangeEv = 4.8f,
                highlightFraction = 0.005f,
                shadowFraction = 0.08f,
                meanChroma = 0.18f,
                wbLocked = false,
            ),
            source = SceneAnalysisSource.Capture,
            exposureSec = 0.01,
        )
        val seed = EditorAutoEdit.prepareExposureSeed(current, catalog, stocks, analysis, adviceFor("kodak_portra_400"))
        val result = EditorAutoEdit.finalize(
            current = current,
            seed = seed,
            catalog = catalog,
            placedRatingEv = 0.1f, // within 0.2 EV deadband
            estimatedTiltDeg = 0.3f, // within 0.5 deg deadband
        )

        assertEquals(current, result.recipe)
        assertTrue(result.changes.isEmpty())
        assertEquals("Auto: already balanced", result.summary)
    }

    @Test
    fun nightSpecularLongExposureSwitchesStockAddsGlowReciprocityExposureAndTilt() {
        val current = Recipe(
            film = "kodak_ektachrome_100",
            aspect = Aspect.Square,
            format = FilmFormat.HalfFrame,
            border = Border.Keyline,
            fromCameraJpeg = true,
            grain = 0.8f,
        )
        val analysis = EditorSceneAnalysis(
            inputs = SceneInputs(
                ev100 = 1.8f,
                ambientKelvin = 3000,
                offPlanckianTint = 0.05f,
                kelvinJitter = 90f,
                faceCount = 0,
                focusDiopters = 0.2f,
                dynamicRangeEv = 6.2f,
                highlightFraction = 0.03f,
                shadowFraction = 0.35f,
                meanChroma = 0.16f,
                wbLocked = false,
            ),
            source = SceneAnalysisSource.RawExif,
            exposureSec = 1.0,
        )
        val seed = EditorAutoEdit.prepareExposureSeed(
            current,
            catalog,
            stocks,
            analysis,
            adviceFor("cinestill_800t", SceneCondition.NightTungsten),
        )
        val result = EditorAutoEdit.finalize(
            current = current,
            seed = seed,
            catalog = catalog,
            placedRatingEv = 0.74f,
            estimatedTiltDeg = -1.64f,
        )

        val r = result.recipe
        assertEquals("cinestill_800t", r.film)
        assertEquals(0.7f, r.rating, 1e-5f)
        assertEquals(0.4f, r.halationBoostEv, 1e-5f) // strong native halation uses gentler 0.4 EV boost
        assertEquals(0.20f, r.obliqueHalation, 1e-5f)
        assertEquals(0.25f, r.reciprocityFailure, 1e-5f)
        assertEquals(-1.6f, r.straighten, 1e-5f)
        assertEquals(0f, r.diffusion, 1e-5f)
        assertEquals(0f, r.preflashExposure, 1e-5f)
        // Framing, format, border, source, and user grain multiplier must stay untouched.
        assertEquals(Aspect.Square, r.aspect)
        assertEquals(FilmFormat.HalfFrame, r.format)
        assertEquals(Border.Keyline, r.border)
        assertTrue(r.fromCameraJpeg)
        assertEquals(0.8f, r.grain, 1e-5f)
        assertTrue(result.summary.startsWith("Auto: 800T"))
    }

    @Test
    fun backlitPortraitAddsPreflashMistAndCoolPortraitWarmthRespectingWbLock() {
        val current = Recipe("kodak_portra_400")
        val baseInputs = SceneInputs(
            ev100 = 10.5f,
            ambientKelvin = 6400,
            offPlanckianTint = 0.32f,
            kelvinJitter = 100f,
            faceCount = 1,
            focusDiopters = 1.1f,
            dynamicRangeEv = 7.2f,
            highlightFraction = 0.03f,
            shadowFraction = 0.22f,
            meanChroma = 0.18f,
            wbLocked = false,
        )
        val unlocked = EditorAutoEdit.finalize(
            current,
            EditorAutoEdit.prepareExposureSeed(
                current,
                catalog,
                stocks,
                EditorSceneAnalysis(baseInputs, SceneAnalysisSource.Capture),
                adviceFor("kodak_portra_400", SceneCondition.Portrait),
            ),
            catalog,
        ).recipe

        assertEquals(2f, unlocked.printWarmth, 1e-5f)
        assertEquals(0f, unlocked.printTint, 1e-5f) // EV 10.5 is outdoor, not indoor fluorescent
        assertEquals(0.04f, unlocked.preflashExposure, 1e-5f)
        assertEquals(0.15f, unlocked.diffusion, 1e-5f)
        assertEquals(0f, unlocked.callierEffect, 1e-5f)

        // Indoor fluorescent (ev100 <= 8.5, offPlanckianTint >= 0.28) nudges magenta printTint; wbLocked blocks both.
        val indoorFluorescent = EditorAutoEdit.prepareExposureSeed(
            current,
            catalog,
            stocks,
            EditorSceneAnalysis(baseInputs.copy(ev100 = 6.5f), SceneAnalysisSource.Capture),
            adviceFor("kodak_portra_400"),
        )
        assertEquals(2f, indoorFluorescent.printTint, 1e-5f)

        val lockedWb = EditorAutoEdit.prepareExposureSeed(
            current,
            catalog,
            stocks,
            EditorSceneAnalysis(baseInputs.copy(ev100 = 6.5f, wbLocked = true), SceneAnalysisSource.Capture),
            adviceFor("kodak_portra_400"),
        )
        assertEquals(0f, lockedWb.printWarmth, 1e-5f)
        assertEquals(0f, lockedWb.printTint, 1e-5f)
    }

    @Test
    fun flatOvercastAddsCondenserContrastAndBwSelectsAppropriateColorFilter() {
        val flatInputs = SceneInputs(
            ev100 = 10.0f,
            ambientKelvin = 5800,
            offPlanckianTint = 0f,
            kelvinJitter = 40f,
            faceCount = 0,
            focusDiopters = 0.2f,
            dynamicRangeEv = 3.1f,
            highlightFraction = 0f,
            shadowFraction = 0.02f,
            meanChroma = 0.12f,
            wbLocked = false,
        )
        val flatNeg = EditorAutoEdit.prepareExposureSeed(
            Recipe("kodak_portra_400"),
            catalog,
            stocks,
            EditorSceneAnalysis(flatInputs, SceneAnalysisSource.Capture),
            adviceFor("kodak_portra_400"),
        )
        assertEquals(0.30f, flatNeg.callierEffect, 1e-5f)
        assertEquals(ColorFilter.None, flatNeg.colorFilter)

        // Positive slide never gets enlarger preflash or condenser.
        val flatSlide = EditorAutoEdit.prepareExposureSeed(
            Recipe("kodak_ektachrome_100"),
            catalog,
            stocks,
            EditorSceneAnalysis(flatInputs, SceneAnalysisSource.Capture),
            adviceFor("kodak_ektachrome_100"),
        )
        assertEquals(0f, flatSlide.callierEffect, 1e-5f)
        assertEquals(0f, flatSlide.preflashExposure, 1e-5f)

        // B&W bright sunny sky gets Yellow (Y2); B&W portrait gets YellowGreen (X0).
        val bwSunny = EditorAutoEdit.prepareExposureSeed(
            Recipe("ilford_hp5_plus"),
            catalog,
            stocks,
            EditorSceneAnalysis(flatInputs.copy(ev100 = 13.0f, dynamicRangeEv = 5.0f, meanChroma = 0.26f), SceneAnalysisSource.Capture),
            adviceFor("ilford_hp5_plus"),
        )
        assertEquals(ColorFilter.Yellow, bwSunny.colorFilter)

        val bwPortrait = EditorAutoEdit.prepareExposureSeed(
            Recipe("ilford_hp5_plus"),
            catalog,
            stocks,
            EditorSceneAnalysis(flatInputs.copy(faceCount = 1, dynamicRangeEv = 5.0f), SceneAnalysisSource.Capture),
            adviceFor("ilford_hp5_plus"),
        )
        assertEquals(ColorFilter.YellowGreen, bwPortrait.colorFilter)
    }

    @Test
    fun ignoresIntentionalDutchTiltAndTracksToggleStateAccurately() {
        val current = Recipe("kodak_portra_400")
        val dutch = EditorAutoEdit.finalize(current, current, catalog, estimatedTiltDeg = 7.4f)
        assertEquals(0f, dutch.recipe.straighten, 1e-5f)

        val applied = current.copy(rating = 0.6f)
        assertTrue(EditorAutoEdit.isToggleActive(applied, applied))
        assertFalse(EditorAutoEdit.isToggleActive(applied.copy(rating = 0.7f), applied))
        assertFalse(EditorAutoEdit.isToggleActive(current, null))
    }
}
