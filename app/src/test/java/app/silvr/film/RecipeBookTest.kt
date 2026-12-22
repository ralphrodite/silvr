package app.silvr.film

import app.silvr.settings.Aspect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RecipeBookTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun encodeAndDecodeRoundTripsAllLookFields() {
        val source = UserRecipe(
            id = "id-1",
            name = "  Golden   Afternoon  ",
            recipe = Recipe(
                film = "kodak_portra_400",
                paper = "kodak_portra_endura",
                rating = 0.7f,
                whiteBalance = WhiteBalance.Custom,
                temperature = 6200f,
                wbTint = 1.05f,
                printWarmth = 4f,
                printTint = -2f,
                grain = 0.85f,
                halation = 1.4f,
                aspect = Aspect.Square,
                border = Border.Keyline,
            ),
        )

        val encoded = RecipeCodec.encode(source)
        val decoded = RecipeCodec.decode(encoded, validFilms = setOf("kodak_portra_400")).getOrThrow()

        assertEquals("Golden Afternoon", decoded.name)
        assertEquals("kodak_portra_400", decoded.recipe.film)
        assertEquals(0.7f, decoded.recipe.rating, 0.001f)
        assertEquals(WhiteBalance.Custom, decoded.recipe.whiteBalance)
        assertEquals(6200f, decoded.recipe.temperature, 0.01f)
        assertEquals(4f, decoded.recipe.printWarmth, 0.01f)
        assertEquals(0.85f, decoded.recipe.grain, 0.001f)
        assertEquals(1.4f, decoded.recipe.halation, 0.001f)
        assertEquals(Border.Keyline, decoded.recipe.border)
    }

    @Test
    fun decodeAcceptsBareRecipeJsonAndRejectsInvalidPayloads() {
        val bare = Recipe(film = "ilford_hp5_400", rating = -0.3f, grain = 1.2f).toJson().toString()
        val decoded = RecipeCodec.decode(bare).getOrThrow()
        assertEquals("ilford_hp5_400", decoded.recipe.film)
        assertEquals(-0.3f, decoded.recipe.rating, 0.001f)

        assertTrue(RecipeCodec.decode("").isFailure)
        assertTrue(RecipeCodec.decode("{not-json").isFailure)
        assertTrue(RecipeCodec.decode("""{"hello":"world"}""").isFailure)
        assertTrue(
            RecipeCodec.decode(bare, validFilms = setOf("kodak_portra_400")).isFailure,
        )
    }

    @Test
    fun applyLookToPreservesShotFramingAndCaptureSource() {
        val saved = UserRecipe(
            id = "u1",
            name = "Street 100",
            recipe = Recipe(
                film = "kodak_ektar_100",
                rating = 0.4f,
                printWarmth = -2f,
                grain = 0.65f,
                halation = 0.5f,
                aspect = Aspect.Square,
                zoom = 1.0f,
                straighten = 0f,
                fromCameraJpeg = false,
                border = Border.White,
            ),
        )
        val shotRecipe = Recipe(
            film = "kodak_portra_400",
            aspect = Aspect.FourThree,
            zoom = 2.0f,
            straighten = 1.8f,
            fromCameraJpeg = true,
        )

        val applied = saved.applyLookTo(shotRecipe)
        assertEquals("kodak_ektar_100", applied.film)
        assertEquals(0.4f, applied.rating, 0.001f)
        assertEquals(-2f, applied.printWarmth, 0.01f)
        assertEquals(0.65f, applied.grain, 0.001f)
        assertEquals(Border.White, applied.border)
        assertEquals(Aspect.FourThree, applied.aspect)
        assertEquals(2.0f, applied.zoom, 0.001f)
        assertEquals(1.8f, applied.straighten, 0.001f)
        assertTrue(applied.fromCameraJpeg)
    }

    @Test
    fun applyLookToCarriesTheDarkroomAndOpticsToo() {
        val look = Recipe(
            film = "ilford_fp4_plus",
            paper = "ilford_mgrc_deluxe_grade2",
            format = FilmFormat.Medium,
            colorFilter = ColorFilter.Yellow,
            developmentTime = 9f,
            halationBoostEv = 1f,
            preflashExposure = 0.2f,
            diffusion = 0.3f,
            developerExhaustion = 0.4f,
            sharpen = false,
            lensFalloff = 0.5f,
            reciprocityFailure = 0.6f,
            obliqueHalation = 0.7f,
            callierEffect = 0.8f,
        )
        val shot = Recipe(
            film = "kodak_trix400_d76_8min",
            developmentTime = 12f,
            diffusion = 0.9f,
            aspect = Aspect.Square,
            zoom = 2f,
            straighten = 1f,
            fromCameraJpeg = true,
        )
        val applied = UserRecipe("u2", "Grade 2", look).applyLookTo(shot)
        // Everything but the shot's own framing and source comes from the look, new fields included.
        assertEquals(look.copy(aspect = shot.aspect, zoom = shot.zoom, straighten = shot.straighten, fromCameraJpeg = shot.fromCameraJpeg), applied)

        // A 35mm strip border in a look is cleared on 5:4 shots (negs only frames 3:2 and 4:3); 120 film edge is kept.
        val shot54 = Recipe(film = "kodak_portra_400", aspect = Aspect.FiveFour)
        val look35 = UserRecipe("u3", "35mm strip", Recipe(film = "kodak_gold_200", aspect = Aspect.ThreeTwo, border = Border.Film35))
        val applied35 = look35.applyLookTo(shot54)
        assertEquals(Aspect.FiveFour, applied35.aspect)
        assertEquals(Border.None, applied35.border)
        val look120 = UserRecipe("u4", "120 edge", Recipe(film = "kodak_gold_200", aspect = Aspect.Square, border = Border.Film))
        assertEquals(Border.Film, look120.applyLookTo(shot54).border)
    }

    @Test
    fun recipeBookStorePersistsDeduplicatesAndDeletesSafely() {
        val file = File(temp.root, "recipes.json")
        val store = RecipeBookStore(file)
        assertTrue(store.recipes.value.isEmpty())

        val first = store.save("Warm Gold", Recipe(film = "kodak_gold_200", printWarmth = 3f))
        val second = store.save("Crisp HP5", Recipe(film = "ilford_hp5_400", grain = 1.1f))
        // Saving again with the same name (case-insensitive) updates and moves to top.
        val updated = store.save("warm gold", Recipe(film = "kodak_gold_200", printWarmth = 6f))

        assertEquals(2, store.recipes.value.size)
        assertEquals("warm gold", store.recipes.value[0].name)
        assertEquals(6f, store.recipes.value[0].recipe.printWarmth, 0.01f)
        assertEquals(second.id, store.recipes.value[1].id)
        assertFalse(store.recipes.value.any { it.id == first.id })

        // Fresh store instance reads persisted recipes back from disk.
        val reloaded = RecipeBookStore(file)
        assertEquals(2, reloaded.recipes.value.size)
        assertEquals(updated.id, reloaded.recipes.value[0].id)

        reloaded.delete(second.id)
        assertEquals(1, reloaded.recipes.value.size)
        assertEquals(1, RecipeBookStore(file).recipes.value.size)
    }

    @Test
    fun decodeAndFromJsonSanitizeWhitespaceNullsAndOverflowFloats() {
        val padded = """{"name": null, "recipe": {"film": "  kodak_portra_400  ", "rating": 1e39}}"""
        val decoded = RecipeCodec.decode(padded, validFilms = setOf("kodak_portra_400")).getOrThrow()
        assertEquals("Imported Look", decoded.name)
        assertEquals("kodak_portra_400", decoded.recipe.film)
        assertEquals(0f, decoded.recipe.rating, 0f)
        // toJson() must succeed without throwing JSONException on non-finite numbers.
        assertEquals(0.0, decoded.recipe.toJson().getDouble("rating"), 0.0)

        val nullFilm = """{"film": null}"""
        assertTrue(RecipeCodec.decode(nullFilm).isFailure)
    }

    @Test
    fun builtInPresetsClearPriorDevelopmentTimeWhenSwitchingFilm() {
        val catalog = app.silvr.TestCatalog.catalog()
        val classicMono = BUILT_IN_PRESETS.first { it.id == "classic_mono" }
        val pushedCustom = Recipe(film = "kodak_trix", developmentTime = 14f)
        val applied = classicMono.applyTo(pushedCustom, catalog)
        assertEquals("ilford_hp5_plus", applied.film)
        assertEquals(null, applied.developmentTime)
    }

    @Test
    fun decodeClearsUnknownPaperWhenValidPapersAreProvided() {
        val json = """{"name":"Imported","recipe":{"film":"kodak_portra_400","paper":"deleted_paper"}}"""
        val kept = RecipeCodec.decode(json, validFilms = setOf("kodak_portra_400")).getOrThrow()
        assertEquals("deleted_paper", kept.recipe.paper)

        val cleaned = RecipeCodec.decode(
            json,
            validFilms = setOf("kodak_portra_400"),
            validPapers = setOf("kodak_supra_endura"),
        ).getOrThrow()
        assertEquals(null, cleaned.recipe.paper)

        val knownJson = """{"name":"Imported","recipe":{"film":"kodak_portra_400","paper":"kodak_supra_endura"}}"""
        val preserved = RecipeCodec.decode(
            knownJson,
            validFilms = setOf("kodak_portra_400"),
            validPapers = setOf("kodak_supra_endura"),
        ).getOrThrow()
        assertEquals("kodak_supra_endura", preserved.recipe.paper)
    }
}
