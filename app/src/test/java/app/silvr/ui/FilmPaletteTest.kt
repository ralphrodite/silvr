package app.silvr.ui

import androidx.compose.ui.graphics.Color
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FilmPaletteTest {
    @Test
    fun allManifestAndProfileStocksHaveDistinctCodesAndAccessibleContrast() {
        val manifestFile = findRepoFile("app/src/main/assets/luts/manifest.json")
        val idsFromManifest = Regex(""""id"\s*:\s*"([^"]+)"""")
            .findAll(manifestFile.readText())
            .map { it.groupValues[1] }
            .toList()

        assertTrue("Manifest should contain film stocks", idsFromManifest.isNotEmpty())

        // Match NegsCatalog's default film set: exclude print papers/print films and
        // negs' datasheet-built stocks (`metadata.version` starting with "negs-").
        val profilesDir = findRepoFile("third_party/negs/data/profiles")
        val idsFromProfiles = profilesDir.listFiles()
            ?.filter { it.extension == "json" }
            ?.filter { file ->
                val json = JSONObject(file.readText())
                val info = json.optJSONObject("info")
                val version = json.optJSONObject("metadata")?.optString("version").orEmpty()
                val isPrint = info?.optString("support") == "paper" || info?.optString("stage") == "printing"
                val isNegsBuilt = version.startsWith("negs-")
                !isPrint && !isNegsBuilt
            }
            ?.map { it.nameWithoutExtension }
            .orEmpty()

        val allIds = (idsFromManifest + idsFromProfiles).distinct()
        val seenCodes = mutableMapOf<String, String>()

        for (id in allIds) {
            val bw = id.contains("trix") || id.contains("tmax") || id.contains("doublex") ||
                id.contains("hp5") || id.contains("fp4") || id.contains("delta") || id.contains("acros")
            val theme = FilmPalette.forId(id = id, name = id, bw = bw)

            assertTrue("$id code '${theme.code}' should be 2-4 chars", theme.code.length in 2..4)
            val prev = seenCodes.put(theme.code, id)
            assertTrue("Duplicate DX code ${theme.code} for $prev and $id", prev == null)

            val canvasContrast = FilmPalette.contrast(theme.accent, FilmPalette.ObsidianCanvas)
            assertTrue(
                "$id accent contrast on obsidian canvas ($canvasContrast) must be >= 4.5",
                canvasContrast >= 4.5f,
            )

            val scheme = silvrColorScheme(theme)
            val containerContrast = FilmPalette.contrast(scheme.onPrimaryContainer, scheme.primaryContainer)
            assertTrue("$id primaryContainer contrast ($containerContrast) must be >= 4.5", containerContrast >= 4.5f)
            val primaryContrast = FilmPalette.contrast(scheme.onPrimary, scheme.primary)
            assertTrue("$id primary/onPrimary contrast ($primaryContrast) must be >= 4.5", primaryContrast >= 4.5f)

            val fgContrast = FilmPalette.contrast(theme.accent, theme.onAccent)
            assertTrue(
                "$id accent/onAccent contrast ($fgContrast) must be >= 4.5",
                fgContrast >= 4.5f,
            )
        }
    }

    @Test
    fun distinctFamiliesProduceDistinctAccentColors() {
        val portra = FilmPalette.forId("kodak_portra_400").accent
        val ektachrome = FilmPalette.forId("kodak_ektachrome_100").accent
        val fuji = FilmPalette.forId("fujifilm_c200").accent
        val velvia = FilmPalette.forId("fujifilm_velvia_100").accent
        val trix = FilmPalette.forId("kodak_trix", bw = true).accent

        val accents = listOf(portra, ektachrome, fuji, velvia, trix).map(Color::value).toSet()
        assertTrue("Expected distinct accents across stock families", accents.size == 5)
    }

    private fun findRepoFile(relPath: String): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        return listOf(cwd, cwd.parentFile)
            .filterNotNull()
            .map { File(it, relPath) }
            .first { it.exists() }
    }
}
