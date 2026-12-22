package app.silvr.engine

import app.silvr.TestCatalog
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NegsCatalogTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun readsProfiles() {
        val catalog = TestCatalog.catalog()
        assertEquals(6, catalog.profiles.size)
        assertTrue(catalog.positive("kodak_ektachrome_100"))
        assertFalse(catalog.positive("kodak_portra_400"))
        assertTrue(catalog.profiles.getValue("ilford_hp5_plus").bw)
        assertEquals(listOf(6.5, 9.5, 14.0), catalog.profiles.getValue("ilford_hp5_plus").developmentTimes)
        assertTrue(catalog.profiles.getValue("kodak_portra_endura").paper)
        assertArrayEquals(doubleArrayOf(1.0, 2.0, 3.0), catalog.granularity("kodak_portra_400"), 0.0)
        assertArrayEquals(floatArrayOf(0.015f, 0.005f, 0f), catalog.profiles.getValue("kodak_portra_400").halationStrength, 0f)
        assertNull(catalog.profiles.getValue("kodak_ektachrome_100").targetPrint) // JSON null, not "null"
    }

    @Test
    fun pairsStocksWithTargetAndCinemaPrintPapers() {
        val json = org.json.JSONObject(
            """
            {"profiles": [
              {"id": "fujifilm_c200", "paper": false, "positive": false, "bw": false, "target_print": "fujifilm_crystal_archive_typeii"},
              {"id": "kodak_doublex", "paper": false, "positive": false, "bw": true, "target_print": null},
              {"id": "ilford_hp5_plus", "paper": false, "positive": false, "bw": true, "target_print": null},
              {"id": "kodak_vision3_50d", "paper": false, "positive": false, "bw": false, "target_print": null},
              {"id": "fujifilm_crystal_archive_typeii", "paper": true, "positive": false, "bw": false},
              {"id": "kodak_2302", "paper": true, "positive": false, "bw": true},
              {"id": "kodak_2383", "paper": true, "positive": false, "bw": false}
            ]}
            """.trimIndent(),
        )
        val data = temp.newFolder("negs-paper")
        data.resolve("profiles").mkdirs()
        data.resolve("profiles/kodak_doublex.json").writeText("""{"info": {"use": "cine"}}""")
        data.resolve("profiles/kodak_vision3_50d.json").writeText("""{"info": {"use": "cine"}}""")
        val catalog = NegsCatalog(json, data)
        assertEquals("fujifilm_crystal_archive_typeii", catalog.paperFor("fujifilm_c200"))
        assertEquals("kodak_2302", catalog.paperFor("kodak_doublex"))
        assertEquals("ilford_mgrc_deluxe_grade2", catalog.paperFor("ilford_hp5_plus"))
        assertEquals("kodak_2383", catalog.paperFor("kodak_vision3_50d"))
    }

    @Test
    fun cinemaComesFromTheProfileFiles() {
        val data = temp.newFolder("negs-data")
        data.resolve("profiles").mkdirs()
        data.resolve("profiles/kodak_vision3_500t.json").writeText("""{"info": {"name": "Kodak Vision3 500T", "use": "cine"}}""")
        data.resolve("profiles/kodak_portra_400.json").writeText("""{"info": {"use" : "still"}}""")
        val catalog = TestCatalog.catalog(data)
        assertTrue(catalog.profiles.getValue("kodak_vision3_500t").cine)
        assertFalse(catalog.profiles.getValue("kodak_portra_400").cine)
        assertFalse(catalog.profiles.getValue("ilford_hp5_plus").cine) // no file: not cine
    }

    @Test
    fun nonBakedPositiveStocksScaleGrainRelativeToProviaRms() {
        val proviaGrain = app.silvr.film.Grain(
            particleAreaUm2 = 0.2f,
            particleScale = floatArrayOf(5.0568f, 5.0568f, 10.1136f),
            uniformity = floatArrayOf(0.97f, 0.97f, 0.97f),
            blurPx = 0.5f,
        )
        val baked = listOf(
            app.silvr.film.FilmStock(
                id = "fujifilm_provia_100f",
                name = "Fujifilm Provia 100F",
                printName = "Scanned transparency",
                lutFile = "fujifilm_provia_100f.png",
                lutSize = 33,
                lutColumns = 6,
                stopsAboveMidgray = 4f,
                cine = false,
                reversal = true,
                filmFormatMm = 35f,
                halation = app.silvr.film.Halation(
                    strength = floatArrayOf(0.01f, 0.005f, 0f),
                    firstSigmaUm = floatArrayOf(65f, 65f, 65f),
                    bounces = 3,
                    bounceDecay = 0.5f,
                    renormalize = true,
                    scatterCoreUm = floatArrayOf(0f, 0f, 0f),
                    scatterTailUm = floatArrayOf(0f, 0f, 0f),
                    scatterTailWeight = floatArrayOf(0f, 0f, 0f),
                ),
                grain = proviaGrain,
            ),
        )
        val json = org.json.JSONObject(
            """
            {"profiles": [
              {"id": "fujifilm_provia_100f", "name": "Fujifilm Provia 100F", "paper": false, "positive": true, "bw": false,
               "grain": {"rms_granularity": [8.0, 8.0, 8.0]}},
              {"id": "fujifilm_velvia_50", "name": "Fujifilm Velvia 50", "paper": false, "positive": true, "bw": false,
               "grain": {"rms_granularity": [8.0, 8.0, 8.0]}},
              {"id": "fujifilm_astia_100f", "name": "Fujifilm Astia 100F", "paper": false, "positive": true, "bw": false,
               "grain": {"rms_granularity": [7.0, 7.0, 7.0]}}
            ]}
            """.trimIndent(),
        )
        val all = app.silvr.film.FilmLibrary.withNegs(baked, NegsCatalog(json, null))
        val velvia = all.first { it.id == "fujifilm_velvia_50" }
        val astia = all.first { it.id == "fujifilm_astia_100f" }
        assertArrayEquals(proviaGrain.particleScale, velvia.grain.particleScale, 1e-4f)
        assertTrue(astia.grain.particleScale[0] < proviaGrain.particleScale[0])
        assertEquals(proviaGrain.particleScale[0] * (7f / 8f) * (7f / 8f), astia.grain.particleScale[0], 1e-3f)
    }

    @Test
    fun negsBuiltFilmsAndPrintsAreLeftOutUnlessAsked() {
        val json = org.json.JSONObject(
            """
            {"profiles": [
              {"id": "kodak_portra_400", "paper": false, "positive": false, "bw": false, "negs_built": false,
               "target_print": "fujifilm_eterna_cp_3514di"},
              {"id": "kodak_trix400_d76_8min", "paper": false, "positive": false, "bw": true},
              {"id": "fujifilm_reala_ace", "paper": false, "positive": false, "bw": false, "negs_built": true},
              {"id": "kodak_supra_endura", "paper": true, "positive": false, "bw": false, "negs_built": false},
              {"id": "fujifilm_eterna_cp_3514di", "paper": true, "positive": false, "bw": false, "negs_built": true}
            ]}
            """.trimIndent(),
        )
        val catalog = NegsCatalog(json)
        assertEquals(setOf("kodak_portra_400", "kodak_trix400_d76_8min", "kodak_supra_endura"), catalog.profiles.keys)
        // A target print that is left out falls back to the default paper.
        assertEquals(NegsCatalog.DEFAULT_PAPER, catalog.paperFor("kodak_portra_400"))
        assertEquals(listOf("kodak_supra_endura"), catalog.papersFor("kodak_portra_400").map { it.id })
        assertTrue(NegsCatalog(json, includeNegsBuilt = true).profiles.keys.containsAll(listOf("fujifilm_reala_ace", "fujifilm_eterna_cp_3514di")))
    }
}
