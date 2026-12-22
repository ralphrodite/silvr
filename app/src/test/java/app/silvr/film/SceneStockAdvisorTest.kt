package app.silvr.film

import app.silvr.camera.CameraTelemetry
import app.silvr.gl.SceneToneStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SceneStockAdvisorTest {

    private fun stock(
        id: String,
        name: String,
        cine: Boolean = false,
        reversal: Boolean = false,
        bw: Boolean = false,
        tungsten: Boolean = id in TUNGSTEN_STOCK_IDS,
        haloPeak: Float = 0.02f,
        baked: Boolean = true,
    ) = FilmStock(
        id = id,
        name = name,
        printName = if (reversal) "Scanned" else "Endura",
        lutFile = if (baked) "$id.png" else "",
        lutSize = 33,
        lutColumns = 6,
        stopsAboveMidgray = 4f,
        cine = cine,
        reversal = reversal,
        filmFormatMm = 35f,
        halation = Halation(
            strength = floatArrayOf(haloPeak, 0f, 0f),
            firstSigmaUm = floatArrayOf(65f, 65f, 65f),
            bounces = 2,
            bounceDecay = 0.5f,
            renormalize = true,
            scatterCoreUm = floatArrayOf(2f, 2f, 2f),
            scatterTailUm = floatArrayOf(9f, 9f, 9f),
            scatterTailWeight = floatArrayOf(0.5f, 0.5f, 0.5f),
        ),
        grain = Grain(
            particleAreaUm2 = 0.2f,
            particleScale = floatArrayOf(1f, 1f, 1f),
            uniformity = floatArrayOf(0.9f, 0.9f, 0.9f),
            blurPx = 0.5f,
        ),
        bw = bw,
        tungsten = tungsten,
    )

    private val catalog = listOf(
        stock("cinestill_800t", "CineStill 800T", tungsten = true, haloPeak = 0.24f),
        stock("kodak_vision3_500t", "Kodak Vision3 500T", cine = true, tungsten = true),
        stock("kodak_portra_400", "Kodak Portra 400"),
        stock("kodak_portra_800", "Kodak Portra 800"),
        stock("kodak_portra_800_push1", "Kodak Portra 800 (Push 1)"),
        stock("kodak_portra_800_push2", "Kodak Portra 800 (Push 2)"),
        stock("fujifilm_pro_400h", "Fujifilm Pro 400H"),
        stock("kodak_ektar_100", "Kodak Ektar 100"),
        stock("fujifilm_velvia_100", "Fujifilm Velvia 100", reversal = true),
        stock("kodak_ektachrome_100", "Kodak Ektachrome 100", reversal = true),
        stock("ilford_hp5_plus", "Ilford HP5 Plus 400", bw = true),
        stock("ilford_delta_3200", "Ilford Delta 3200", bw = true, baked = false),
        stock("kodak_gold_200", "Kodak Gold 200"),
    )

    @Test
    fun ev100MatchesExposurePhysics() {
        val sunny = SceneStockAdvisor.computeEv100(exposureNs = 100_000L, iso = 100, aperture = 1.8f)
        assertEquals(15.0f, sunny, 0.2f)

        val night = SceneStockAdvisor.computeEv100(exposureNs = 41_666_000L, iso = 1829, aperture = 1.8f)
        assertEquals(2.1f, night, 0.2f)
    }

    @Test
    fun nightTungstenSpecularsFavor800TAndWarnAgainstSlowDaylightSlide() {
        val slide = catalog.first { it.id == "kodak_ektachrome_100" }
        val advice = SceneStockAdvisor.evaluate(
            stocks = catalog,
            activeStock = slide,
            inputs = SceneInputs(
                ev100 = 2.8f,
                ambientKelvin = 3100,
                offPlanckianTint = 0f,
                kelvinJitter = 80f,
                faceCount = 0,
                focusDiopters = 0.2f,
                dynamicRangeEv = 6.2f,
                highlightFraction = 0.03f,
                shadowFraction = 0.4f,
                meanChroma = 0.16f,
                wbLocked = false,
            ),
        )!!
        assertEquals(SceneCondition.NightTungsten, advice.condition)
        assertEquals(AdvisorConfidence.High, advice.confidence)
        assertEquals("cinestill_800t", advice.picks.first().stock.id)
        assertFalse(advice.currentIsStrongMatch)
        assertNotNull(advice.activeWarning)
        assertTrue(advice.activeWarning!!.contains("Slide", ignoreCase = true))
    }

    @Test
    fun portraitPrefersPortraOverEktarOrVelviaAndHidesViewfinderHintWhenAlreadyMatched() {
        val portra = catalog.first { it.id == "kodak_portra_400" }
        val advice = SceneStockAdvisor.evaluate(
            stocks = catalog,
            activeStock = portra,
            inputs = SceneInputs(
                ev100 = 10.2f,
                ambientKelvin = 5200,
                offPlanckianTint = 0f,
                kelvinJitter = 120f,
                faceCount = 1,
                focusDiopters = 1.1f,
                dynamicRangeEv = 4.6f,
                highlightFraction = 0f,
                shadowFraction = 0.05f,
                meanChroma = 0.18f,
                wbLocked = false,
            ),
        )!!
        assertEquals(SceneCondition.Portrait, advice.condition)
        assertTrue(advice.picks.none { it.stock.id == "kodak_ektar_100" })
        assertTrue(advice.picks.none { it.stock.id == "fujifilm_velvia_100" })
        assertTrue(advice.currentIsStrongMatch)
        assertNull(advice.activeWarning)

        val ekta = catalog.first { it.id == "kodak_ektar_100" }
        val ektarPortrait = SceneStockAdvisor.evaluate(catalog, ekta, SceneInputs(10.2f, 5200, 0f, 120f, 1, 1.1f, 4.6f, 0f, 0.05f, 0.18f, false))!!
        assertNotNull(ektarPortrait.activeWarning)
        assertFalse(ektarPortrait.currentIsStrongMatch)
    }

    @Test
    fun topThreePicksAlwaysKeepDistinctEmulsionFamilies() {
        val advice = SceneStockAdvisor.evaluate(
            stocks = catalog,
            activeStock = catalog.first(),
            inputs = SceneInputs(4.0f, 4500, 0f, 100f, 1, 1.0f, 5.0f, 0f, 0.1f, 0.1f, false),
        )!!
        val families = advice.picks.map { SceneStockAdvisor.familyKey(it.stock) }.toSet()
        assertEquals(3, advice.picks.size)
        assertEquals(3, families.size)
    }

    @Test
    fun vividLandscapePrefersFineGrainColorAndMixedLightLowersConfidence() {
        val portra = catalog.first { it.id == "kodak_portra_400" }
        val vivid = SceneStockAdvisor.evaluate(
            stocks = catalog,
            activeStock = portra,
            inputs = SceneInputs(13.2f, 5600, 0f, 50f, 0, 0.15f, 4.5f, 0.005f, 0.02f, 0.28f, false),
        )!!
        assertEquals(SceneCondition.VividDaylight, vivid.condition)
        assertTrue(vivid.picks.any { it.stock.id == "kodak_ektar_100" || it.stock.id == "fujifilm_velvia_100" })

        val mixed = SceneStockAdvisor.evaluate(
            stocks = catalog,
            activeStock = portra,
            inputs = SceneInputs(7.0f, 4200, 0.35f, 900f, 0, 0.5f, 5.2f, 0f, 0.1f, 0.15f, false),
        )!!
        assertEquals(AdvisorConfidence.Uncertain, mixed.confidence)

        val neutralNight = SceneStockAdvisor.evaluate(
            stocks = catalog,
            activeStock = catalog.first { it.id == "kodak_gold_200" },
            inputs = SceneInputs(2.1f, 4630, 0f, 80f, 0, 0.4f, 4.5f, 0f, 0.3f, 0.1f, false),
        )!!
        assertEquals(SceneCondition.NightLowLight, neutralNight.condition)
        assertTrue("Expected non-tungsten high-ISO or B&W option in neutral night", neutralNight.picks.any { !it.stock.tungsten })
    }

    @Test
    fun trackerEnforcesConditionDwellHysteresisAndFaceHold() {
        var now = 1000L
        val tracker = SceneAdvisorTracker(dwellMs = 1200L, clockMs = { now })
        val portra = catalog.first { it.id == "kodak_portra_400" }

        // Start in shaded daylight (~9.7 EV at f/1.8, 1/250 s, ISO 100).
        val t0 = tracker.updateTelemetry(
            CameraTelemetry(exposureNs = 4_000_000L, iso = 100, ambientKelvin = 5500, faceCount = 0, timestampMs = now),
            catalog,
            portra,
        )!!
        assertEquals(SceneCondition.BalancedShade, t0.condition)

        // Single brief face pulse at t=1500 should hold condition AND picks at BalancedShade until dwellMs passes.
        now = 1500L
        val t1 = tracker.updateTelemetry(
            CameraTelemetry(exposureNs = 4_000_000L, iso = 100, ambientKelvin = 5500, faceCount = 1, timestampMs = now),
            catalog,
            portra,
        )!!
        assertEquals(SceneCondition.BalancedShade, t1.condition)
        assertEquals(t0.picks.map { it.stock.id }, t1.picks.map { it.stock.id })
        assertEquals(t0.activeWarning, t1.activeWarning)

        // Face remains present past dwellMs (t=2800 -> 1300 ms elapsed > 1200 ms): commits Portrait.
        now = 2800L
        val t2 = tracker.updateTelemetry(
            CameraTelemetry(exposureNs = 4_000_000L, iso = 100, ambientKelvin = 5500, faceCount = 1, timestampMs = now),
            catalog,
            portra,
        )!!
        assertEquals(SceneCondition.Portrait, t2.condition)

        // Update tone stats without crashing or dropping condition during dwell window.
        now = 3000L
        val t3 = tracker.updateTone(SceneToneStats(dynamicRangeEv = 7.5f, highlightFraction = 0.05f, shadowFraction = 0.3f, meanChroma = 0.2f), catalog, portra)
        assertNotNull(t3)
    }

    @Test
    fun preferBakedFalseRemovesBakedHandicapAndSnapshotTracksToneReadiness() {
        val bakedBw = stock("baked_bw_3200", "Baked BW 3200", bw = true, baked = true)
        val negsBw = stock("negs_bw_3200", "Alpha BW 3200", bw = true, baked = false)
        val nightInputs = SceneInputs(
            ev100 = 1.5f,
            ambientKelvin = 4500,
            offPlanckianTint = 0f,
            kelvinJitter = 80f,
            faceCount = 0,
            focusDiopters = 0.3f,
            dynamicRangeEv = 5.5f,
            highlightFraction = 0f,
            shadowFraction = 0.4f,
            meanChroma = 0.08f,
            wbLocked = false,
        )
        val cameraAdvice = SceneStockAdvisor.evaluate(listOf(bakedBw, negsBw), bakedBw, nightInputs, preferBaked = true)!!
        assertEquals("baked_bw_3200", cameraAdvice.picks.first().stock.id)

        val editorAdvice = SceneStockAdvisor.evaluate(listOf(bakedBw, negsBw), bakedBw, nightInputs, preferBaked = false)!!
        assertEquals(cameraAdvice.picks.first().score - 2.5f, editorAdvice.picks.first().score, 1e-4f)
        // With equal scores and preferBaked = false, alphabetical name tie-break puts "Alpha BW 3200" first.
        assertEquals("negs_bw_3200", editorAdvice.picks.first().stock.id)

        // inputsFromTelemetry returns null for invalid telemetry and valid EV100 otherwise.
        assertNull(SceneStockAdvisor.inputsFromTelemetry(CameraTelemetry()))
        val snap = SceneStockAdvisor.inputsFromTelemetry(
            CameraTelemetry(exposureNs = 10_000_000L, iso = 400, aperture = 1.8f, ambientKelvin = 3200, faceCount = 1),
        )
        assertNotNull(snap)
        assertEquals(3200, snap!!.ambientKelvin)
        assertEquals(1, snap.faceCount)

        // Tracker reports toneMeasured = false until updateTone is called.
        var now = 5000L
        val tracker = SceneAdvisorTracker(dwellMs = 1000L, clockMs = { now })
        assertNull(tracker.latestSnapshot())
        tracker.updateTelemetry(
            CameraTelemetry(exposureNs = 4_000_000L, iso = 100, ambientKelvin = 5500, timestampMs = now),
            catalog,
            catalog.first(),
        )
        val beforeTone = tracker.latestSnapshot()!!
        assertFalse(beforeTone.second)
        tracker.updateTone(SceneToneStats(dynamicRangeEv = 7.0f, highlightFraction = 0.02f, shadowFraction = 0.25f, meanChroma = 0.22f), catalog, catalog.first())
        val afterTone = tracker.latestSnapshot()!!
        assertTrue(afterTone.second)
        assertEquals(7.0f, afterTone.first.dynamicRangeEv, 1e-5f)
    }

    @Test
    fun cinemaOnlyFiltersRecommendationsToCinemaAndCineStillStocks() {
        val mixedCatalog = catalog + listOf(
            stock("kodak_vision3_250d", "Kodak Vision3 250D", cine = true),
            stock("kodak_vision3_50d", "Kodak Vision3 50D", cine = true),
            stock("cinestill_400d", "CineStill 400D", cine = false),
            stock("kodak_doublex", "Kodak Double-X", cine = true, bw = true),
        )
        val daylightInputs = SceneInputs(
            ev100 = 12.5f,
            ambientKelvin = 5500,
            offPlanckianTint = 0f,
            kelvinJitter = 60f,
            faceCount = 0,
            focusDiopters = 0.2f,
            dynamicRangeEv = 4.8f,
            highlightFraction = 0.004f,
            shadowFraction = 0.03f,
            meanChroma = 0.24f,
            wbLocked = false,
        )
        val v500 = mixedCatalog.first { it.id == "kodak_vision3_500t" }
        val advice = SceneStockAdvisor.evaluate(mixedCatalog, v500, daylightInputs, cinemaOnly = true)!!
        assertEquals(3, advice.picks.size)
        assertTrue(
            "All picks must be cinema or CineStill stocks, got ${advice.picks.map { it.stock.id }}",
            advice.picks.all { VideoStocks.isCinemaStock(it.stock) },
        )

        // Switching tracker from Photo (cinemaOnly = false) to Video (cinemaOnly = true) recomputes immediately.
        var now = 10_000L
        val tracker = SceneAdvisorTracker(dwellMs = 1200L, clockMs = { now })
        val photoAdvice = tracker.updateTelemetry(
            CameraTelemetry(exposureNs = 1_000_000L, iso = 100, ambientKelvin = 5500, faceCount = 1, timestampMs = now),
            mixedCatalog,
            mixedCatalog.first { it.id == "kodak_portra_400" },
            cinemaOnly = false,
        )!!
        assertTrue(photoAdvice.picks.any { !VideoStocks.isCinemaStock(it.stock) })

        val videoAdvice = tracker.reevaluateStock(mixedCatalog, v500, cinemaOnly = true)!!
        assertTrue(videoAdvice.picks.all { VideoStocks.isCinemaStock(it.stock) })
    }
}
