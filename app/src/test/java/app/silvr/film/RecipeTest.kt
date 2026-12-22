package app.silvr.film

import app.silvr.TestCatalog
import app.silvr.settings.Aspect
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

class RecipeTest {
    private val catalog = TestCatalog.catalog()

    @Test
    fun printExposureCompensationIsAlwaysOff() {
        // negs' default cancels camera exposure on printed films: negatives came out 1.5 EV dark.
        for (film in listOf("kodak_portra_400", "kodak_ektachrome_100", "ilford_hp5_plus")) {
            val params = Recipe(film).params(catalog, raw = true)
            assertFalse(film, params.getJSONObject("enlarger").getBoolean("print_exposure_compensation"))
        }
    }

    @Test
    fun rawGetsBaselineExposureAndHdrGainButJpegDoesNot() {
        val recipe = Recipe("kodak_portra_400", rating = 0.5f)
        val raw = recipe.params(catalog, raw = true, rawGainEv = 2f, baselineExposureEv = 0.25f).getJSONObject("camera")
        assertFalse(raw.getBoolean("auto_exposure"))
        assertEquals(0.5 + Recipe.RAW_CALIBRATION_EV + 0.25 + 2.0, raw.getDouble("exposure_compensation_ev"), 1e-6)

        val jpeg = recipe.params(catalog, raw = false, rawGainEv = 2f, baselineExposureEv = 0.25f).getJSONObject("camera")
        assertEquals(0.5, jpeg.getDouble("exposure_compensation_ev"), 1e-6)
    }

    @Test
    fun defaultsToNativeFourThreeAspect() {
        assertEquals(Aspect.FourThree, Recipe("kodak_portra_400").aspect)
        assertEquals(Aspect.FourThree, Recipe.fromJson(JSONObject().put("film", "kodak_portra_400")).aspect)
    }

    @Test
    fun slidesAreScannedAndNegativesPrinted() {
        assertTrue(Recipe("kodak_ektachrome_100").params(catalog, raw = false).getJSONObject("io").getBoolean("scan_film"))
        assertFalse(Recipe("kodak_portra_400").params(catalog, raw = false).optJSONObject("io")?.has("scan_film") ?: false)
    }

    @Test
    fun whiteBalanceOnlyForRaw() {
        val recipe = Recipe("kodak_portra_400", whiteBalance = WhiteBalance.Custom, temperature = 3200f, wbTint = 1.1f)
        val io = recipe.params(catalog, raw = true).getJSONObject("io")
        val wb = io.getJSONObject("raw_white_balance")
        assertEquals("custom", wb.getString("mode"))
        assertEquals(3200.0, wb.getDouble("temperature"), 1e-6)
        assertFalse(wb.has("cast"))
        val lens = io.getJSONObject("lens_correction")
        assertTrue(lens.getBoolean("enabled"))
        assertEquals(Recipe.KEEP_VIGNETTE_PERCENT, lens.getInt("keep_vignette"))
        assertEquals(Recipe.CHROMA_DENOISE, io.getInt("raw_chroma_denoise"))
        assertNull(recipe.params(catalog, raw = false).optJSONObject("io"))
    }

    /** A camera grey under tungsten (2856 K), with one plausible phone matrix for both illuminants. */
    private fun tungstenRaw(): DngColor {
        val m = floatArrayOf(0.92f, -0.31f, -0.08f, -0.42f, 1.21f, 0.19f, -0.06f, 0.16f, 0.61f)
        val wp = LabWhiteBalance.whitepoint(2856.0)
        val response = FloatArray(3) { r -> (m[3 * r] * wp[0] + m[3 * r + 1] * wp[1] + m[3 * r + 2] * wp[2]).toFloat() }
        return DngColor(FloatArray(3) { response[it] / response[1] }, IlluminantCalibration(2856f, m, 6504f, m))
    }

    private fun Recipe.rawWb(color: DngColor?) =
        params(catalog, raw = true, rawFacts = DngFacts(color, null)).getJSONObject("io").getJSONObject("raw_white_balance")

    @Test
    fun labIsTheDefaultAndPutsBackPartOfTheCast() {
        val recipe = Recipe("kodak_portra_400")
        assertEquals(WhiteBalance.Lab, recipe.whiteBalance)
        val raw = tungstenRaw()
        val wb = recipe.rawWb(raw)
        // As shot keeps the camera matrix at the light's temperature; the cast puts warmth back.
        assertEquals("as_shot", wb.getString("mode"))
        val cast = wb.getJSONArray("cast")
        val light = LabWhiteBalance.sceneKelvin(raw)!!
        assertEquals(light.toDouble(), cast.getDouble(1), 1e-3)
        val film = cast.getDouble(0)
        assertTrue("Lab's film balance ($film K) sits between the light ($light K) and 5500 K", film > light && film < LabWhiteBalance.FILM_BALANCE_K)
        // The merge's predecode gets the same white balance as the render.
        assertEquals(wb.toString(), recipe.rawWhiteBalance(catalog, raw).toString())
    }

    @Test
    fun labWithoutRawColourIsPlainAsShot() {
        for (film in listOf("kodak_portra_400", "kodak_ektachrome_100")) {
            val wb = Recipe(film).rawWb(null)
            assertEquals("as_shot", wb.getString("mode"))
            assertFalse(film, wb.has("cast"))
        }
    }

    @Test
    fun labLeavesSlidesAndBlackAndWhiteTheWholeCast() {
        val raw = tungstenRaw()
        val light = LabWhiteBalance.sceneKelvin(raw)!!.toDouble()
        for (film in listOf("kodak_ektachrome_100", "ilford_hp5_plus")) {
            val cast = Recipe(film).rawWb(raw).getJSONArray("cast")
            assertEquals(film, LabWhiteBalance.FILM_BALANCE_K.toDouble(), cast.getDouble(0), 1e-6)
            assertEquals(film, light, cast.getDouble(1), 1e-3)
        }
    }

    @Test
    fun chosenWhiteBalanceIgnoresRawColour() {
        for (mode in listOf(WhiteBalance.AsShot, WhiteBalance.Daylight, WhiteBalance.Custom)) {
            val wb = Recipe("kodak_portra_400", whiteBalance = mode).rawWb(tungstenRaw())
            assertEquals(mode.negs, wb.getString("mode"))
            assertFalse(mode.name, wb.has("cast"))
        }
    }

    @Test
    fun rawDevelopsAtScanSizeUnlessThatWouldEnlarge() {
        fun longSide(recipe: Recipe, side: Int?) =
            recipe.params(catalog, raw = true, rawFacts = DngFacts(null, side)).getJSONObject("io").optInt("photo_long_side_px", -1)
        assertEquals(Recipe.SCAN_LONG_SIDE_PX, longSide(Recipe("kodak_portra_400"), 4096))
        // A zoom crops the frame: the whole frame develops larger so the photo is still scan size.
        assertEquals((Recipe.SCAN_LONG_SIDE_PX * 1.05f).roundToInt(), longSide(Recipe("kodak_portra_400", zoom = 1.05f), 4096))
        assertEquals(-1, longSide(Recipe("kodak_portra_400", zoom = 2f), 4096))
        assertEquals(-1, longSide(Recipe("kodak_portra_400"), 3700))
        assertEquals(-1, longSide(Recipe("kodak_portra_400"), null))
        assertNull(Recipe("kodak_portra_400").params(catalog, raw = false).optJSONObject("io"))
    }

    @Test
    fun singleRawsGetAHighlightBoostAndMergesDoNot() {
        fun halation(recipe: Recipe, gainEv: Float, raw: Boolean = true) =
            recipe.params(catalog, raw = raw, rawGainEv = gainEv).getJSONObject("film_render").getJSONObject("halation")
        val single = halation(Recipe("kodak_portra_400"), 0f)
        assertEquals(Recipe.SINGLE_RAW_HALATION_BOOST_EV.toDouble(), single.getDouble("boost_ev"), 1e-6)
        assertEquals(Recipe.SINGLE_RAW_HALATION_PROTECT_EV.toDouble(), single.getDouble("protect_ev"), 1e-6)
        assertFalse(halation(Recipe("kodak_portra_400"), 2f).has("boost_ev"))
        assertFalse(halation(Recipe("kodak_portra_400"), 0f, raw = false).has("boost_ev"))
        val chosen = halation(Recipe("kodak_portra_400", halationBoostEv = 0.5f), 0f)
        assertEquals(0.5, chosen.getDouble("boost_ev"), 1e-6)
        assertFalse(chosen.has("protect_ev"))
    }

    @Test
    fun grainScalesTheStocksOwnGranularity() {
        fun grain(amount: Float) = Recipe("kodak_portra_400", grain = amount).params(catalog, raw = true)
            .getJSONObject("film_render").getJSONObject("grain")
        assertFalse(grain(0f).getBoolean("active"))
        assertFalse(grain(1f).has("rms_granularity"))
        val doubled = grain(2f).getJSONArray("rms_granularity")
        assertEquals(listOf(2.0, 4.0, 6.0), List(3) { doubled.getDouble(it) })
    }

    @Test
    fun halationFormatAndPrintColour() {
        val params = Recipe("kodak_portra_400", halation = 1.5f, format = FilmFormat.Medium, printWarmth = 5f, printTint = -3f)
            .params(catalog, raw = true)
        assertEquals(1.5, params.getJSONObject("film_render").getJSONObject("halation").getDouble("halation_amount"), 1e-6)
        assertEquals(60.0, params.getJSONObject("camera").getDouble("film_format_mm"), 1e-6)
        // Warmer means less yellow filtration; checked on the phone (+20 yellow prints blue).
        val enlarger = params.getJSONObject("enlarger")
        assertEquals(-5.0, enlarger.getDouble("y_filter_shift"), 1e-6)
        assertEquals(3.0, enlarger.getDouble("m_filter_shift"), 1e-6)
    }

    @Test
    fun paperDefaultsToCuratedTargetPrintAndBwToIlford() {
        assertEquals("kodak_portra_endura", Recipe("kodak_portra_400").paperOrDefault(catalog))
        assertEquals("kodak_2383", Recipe("kodak_vision3_500t").paperOrDefault(catalog))
        assertEquals("ilford_mgrc_deluxe_grade2", Recipe("ilford_hp5_plus").paperOrDefault(catalog))
        assertEquals("kodak_supra_endura", Recipe("kodak_ektachrome_100").paperOrDefault(catalog))
        assertEquals("fujifilm_crystal_archive_typeii", Recipe("kodak_portra_400", paper = "fujifilm_crystal_archive_typeii").paperOrDefault(catalog))
    }

    @Test
    fun storesAndRestoresEveryField() {
        val recipe = Recipe(
            film = "kodak_portra_400", paper = "kodak_portra_endura", rating = 0.8f, grain = 1.5f, halation = 0.5f,
            aspect = Aspect.Square, whiteBalance = WhiteBalance.Tungsten, temperature = 4100f, wbTint = 0.9f,
            printWarmth = 2f, printTint = -1f, format = FilmFormat.Medium, border = Border.Keyline, fromCameraJpeg = true,
            straighten = -3.5f, zoom = 2f,
        )
        val json = recipe.toJson()
        assertEquals(0.8, json.getDouble("rating"), 0.0) // stored as 0.8, not 0.800000011920929
        assertEquals(recipe, Recipe.fromJson(JSONObject(json.toString())))
    }

    @Test
    fun olderRecipesGetDefaults() {
        val recipe = Recipe.fromJson(JSONObject("""{"film": "kodak_portra_400", "aspect": "Nope", "paper": null}"""))
        assertEquals(Recipe("kodak_portra_400"), recipe)
    }

    @Test
    fun onlyRawDevelopsCropForZoom() {
        // The camera's JPEG is zoomed already; the RAW never is.
        assertEquals(2f, Recipe("kodak_portra_400", zoom = 2f).zoomCrop(raw = true), 0f)
        assertEquals(1f, Recipe("kodak_portra_400", zoom = 2f).zoomCrop(raw = false), 0f)
    }

    @Test
    fun the35mmBorderNeedsAThreeTwoOrFourThreeFrame() {
        assertTrue(Border.Film35.fits(Aspect.ThreeTwo))
        assertTrue(Border.Film35.fits(Aspect.FourThree))
        assertFalse(Border.Film35.fits(Aspect.FiveFour))
        assertFalse(Border.Film35.fits(Aspect.Square))
        assertTrue(Border.Film.fits(Aspect.FiveFour))
        assertTrue(Border.White.fits(Aspect.FiveFour))
        assertTrue(Border.White.fits(Aspect.Square))

        val fiveFour = Recipe("kodak_portra_400", aspect = Aspect.FiveFour, border = Border.Film)
        assertEquals(fiveFour, Recipe.fromJson(JSONObject(fiveFour.toJson().toString())))
    }

    @Test
    fun switchFilmPreservesOrResetsBalancesAccordingToLock() {
        val tuned = Recipe(
            film = "kodak_portra_400",
            paper = "kodak_supra_endura",
            rating = 0.7f,
            whiteBalance = WhiteBalance.Custom,
            temperature = 4300f,
            wbTint = 1.15f,
            printWarmth = 4f,
            printTint = -2f,
            grain = 1.4f,
            halation = 1.2f,
        )

        val locked = tuned.switchFilm("kodak_ektar_100", keepBalance = true)
        assertEquals("kodak_ektar_100", locked.film)
        assertNull(locked.paper)
        assertEquals(0.7f, locked.rating, 0f)
        assertEquals(WhiteBalance.Custom, locked.whiteBalance)
        assertEquals(4300f, locked.temperature, 0f)
        assertEquals(1.15f, locked.wbTint, 0f)
        assertEquals(4f, locked.printWarmth, 0f)
        assertEquals(-2f, locked.printTint, 0f)
        assertEquals(1.4f, locked.grain, 0f)

        val unlocked = tuned.switchFilm("kodak_ektar_100", keepBalance = false)
        assertEquals("kodak_ektar_100", unlocked.film)
        assertNull(unlocked.paper)
        assertEquals(0f, unlocked.rating, 0f)
        assertEquals(WhiteBalance.Lab, unlocked.whiteBalance)
        assertEquals(5500f, unlocked.temperature, 0f)
        assertEquals(1f, unlocked.wbTint, 0f)
        assertEquals(0f, unlocked.printWarmth, 0f)
        assertEquals(0f, unlocked.printTint, 0f)
        assertEquals(1.4f, unlocked.grain, 0f)
    }

    @Test
    fun builtInPresetRespectsKeepBalanceOption() {
        val base = Recipe(
            film = "kodak_gold_200",
            rating = -0.5f,
            whiteBalance = WhiteBalance.Custom,
            temperature = 6400f,
            wbTint = 0.9f,
            printWarmth = -3f,
            printTint = 1.5f,
        )
        val warmPreset = BUILT_IN_PRESETS.first { it.id == "warm_portrait" }

        val kept = warmPreset.applyTo(base, catalog, keepBalance = true)
        assertEquals(-0.5f, kept.rating, 0f)
        assertEquals(6400f, kept.temperature, 0f)
        assertEquals(-3f, kept.printWarmth, 0f)
        assertEquals(1.5f, kept.printTint, 0f)

        val replaced = warmPreset.applyTo(base, catalog, keepBalance = false)
        assertEquals(3f, replaced.printWarmth, 0f)
        assertEquals(0f, replaced.printTint, 0f)
    }

    @Test
    fun emitsPhotochemicalControlsAndOutputColorSpace() {
        val recipe = Recipe(
            film = "ilford_hp5_plus",
            format = FilmFormat.Large,
            colorFilter = ColorFilter.Red,
            developmentTime = 14f,
            halationBoostEv = 1.5f,
            preflashExposure = 0.06f,
            diffusion = 0.35f,
            developerExhaustion = 0.4f,
            sharpen = false,
        )
        assertEquals(recipe, Recipe.fromJson(JSONObject(recipe.toJson().toString())))

        val params = recipe.params(catalog, raw = true, outputColorSpace = "Display P3")
        val camera = params.getJSONObject("camera")
        assertEquals("hoya_r1", camera.getString("color_filter"))
        assertEquals(120.0, camera.getDouble("film_format_mm"), 1e-6)
        val diff = camera.getJSONObject("diffusion_filter")
        assertTrue(diff.getBoolean("active"))
        assertEquals(0.35, diff.getDouble("strength"), 1e-6)

        val fr = params.getJSONObject("film_render")
        assertEquals(14.0, fr.getDouble("development_time"), 1e-6)
        assertEquals(1.5, fr.getJSONObject("halation").getDouble("boost_ev"), 1e-6)
        val morph = fr.getJSONObject("density_curves_morph")
        assertTrue(morph.getBoolean("active"))
        assertEquals(0.4, morph.getDouble("developer_exhaustion"), 1e-6)

        assertEquals(0.06, params.getJSONObject("enlarger").getDouble("preflash_exposure"), 1e-6)
        assertEquals("Display P3", params.getJSONObject("io").getString("output_color_space"))
        val usm = params.getJSONObject("scanner").getJSONArray("unsharp_mask")
        assertEquals(0.0, usm.getDouble(0), 1e-6)
        assertEquals(0.0, usm.getDouble(1), 1e-6)
        assertNull(recipe.switchFilm("kodak_portra_400", keepBalance = true).developmentTime)
    }

    @Test
    fun emitsOptInTier3PhysicsAndOmitsWhenDefaultZero() {
        val defaultParams = Recipe("kodak_portra_400").params(catalog, raw = true)
        assertFalse(defaultParams.getJSONObject("camera").has("lens_falloff"))
        assertFalse(defaultParams.getJSONObject("film_render").has("reciprocity_failure"))
        assertFalse(defaultParams.getJSONObject("film_render").getJSONObject("halation").has("oblique_scatter"))
        assertFalse(defaultParams.getJSONObject("enlarger").has("callier_effect"))

        val recipe = Recipe(
            film = "ilford_hp5_plus",
            lensFalloff = 0.65f,
            reciprocityFailure = 0.45f,
            obliqueHalation = 0.50f,
            callierEffect = 0.80f,
        )
        assertEquals(recipe, Recipe.fromJson(JSONObject(recipe.toJson().toString())))

        val params = recipe.params(catalog, raw = true)
        assertEquals(0.65, params.getJSONObject("camera").getDouble("lens_falloff"), 1e-6)
        assertEquals(0.45, params.getJSONObject("film_render").getDouble("reciprocity_failure"), 1e-6)
        assertEquals(0.50, params.getJSONObject("film_render").getJSONObject("halation").getDouble("oblique_scatter"), 1e-6)
        assertEquals(0.80, params.getJSONObject("enlarger").getDouble("callier_effect"), 1e-6)

        val reset = recipe.switchFilm("kodak_portra_400", keepBalance = false)
        assertEquals(0f, reset.lensFalloff, 0f)
        assertEquals(0f, reset.reciprocityFailure, 0f)
        assertEquals(0f, reset.obliqueHalation, 0f)
        assertEquals(0f, reset.callierEffect, 0f)
    }
}
