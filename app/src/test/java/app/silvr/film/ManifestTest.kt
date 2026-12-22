package app.silvr.film

import java.io.File
import javax.imageio.ImageIO
import kotlin.math.ceil
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ManifestTest {
    private fun findRepoRoot(): File {
        var dir: File? = File(".").canonicalFile
        while (dir != null) {
            if (File(dir, "app/src/main/assets/luts/manifest.json").isFile) return dir
            dir = dir.parentFile
        }
        error("Could not locate repo root from ${File(".").canonicalPath}")
    }

    @Test
    fun bakedManifestMatchesNegsProfilesAndHasValidPngLuts() {
        val root = findRepoRoot()
        val lutsDir = File(root, "app/src/main/assets/luts")
        val profilesDir = File(root, "third_party/negs/data/profiles")
        val entries = JSONArray(File(lutsDir, "manifest.json").readText())
        assertEquals(20, entries.length())

        for (i in 0 until entries.length()) {
            val e = entries.getJSONObject(i)
            val id = e.getString("id")
            assertEquals("$id negs version", "0.13.0", e.getString("negs"))
            val size = e.getInt("size")
            val cols = e.getInt("cols")
            assertEquals("$id size", 33, size)
            assertEquals("$id cols", 6, cols)
            assertEquals("$id headroom", 4.0, e.getDouble("stopsAboveMidgray"), 1e-6)

            val profileFile = File(profilesDir, "$id.json")
            assertTrue("$id missing negs profile", profileFile.isFile)
            val profileInfo = JSONObject(profileFile.readText()).getJSONObject("info")
            if (e.getString("type") == "negative") {
                val targetPrint = profileInfo.optString("target_print").takeIf { it.isNotEmpty() && it != "null" }
                val expectedPrint = when {
                    targetPrint != null -> targetPrint
                    profileInfo.optString("channel_model") == "bw" -> "ilford_mgrc_deluxe_grade2"
                    else -> "kodak_portra_endura"
                }
                assertEquals("$id print mismatch vs profile target_print", expectedPrint, e.getString("print"))
                val paperInfo = JSONObject(File(profilesDir, "$expectedPrint.json").readText()).getJSONObject("info")
                assertEquals("$id printName mismatch", paperInfo.getString("name"), e.getString("printName"))
            }

            val pngFile = File(lutsDir, e.getString("file"))
            assertTrue("${pngFile.name} missing", pngFile.isFile)
            val img = ImageIO.read(pngFile)
            val expectedW = cols * size
            val expectedH = ceil(size.toDouble() / cols).toInt() * size
            assertEquals("${pngFile.name} width", expectedW, img.width)
            assertEquals("${pngFile.name} height", expectedH, img.height)
            assertTrue("${pngFile.name} appears uniform", img.getRGB(0, 0) != img.getRGB(size - 1, size - 1))
        }
    }

    @Test
    fun negativesPairWithStockSpecificTargetPrintPapers() {
        val root = findRepoRoot()
        val entries = JSONArray(File(root, "app/src/main/assets/luts/manifest.json").readText())
        val byId = (0 until entries.length()).associate { entries.getJSONObject(it).getString("id") to entries.getJSONObject(it) }
        assertEquals("fujifilm_crystal_archive_typeii", byId.getValue("fujifilm_c200").getString("print"))
        assertEquals("fujifilm_crystal_archive_typeii", byId.getValue("fujifilm_pro_400h").getString("print"))
        assertEquals("kodak_portra_endura", byId.getValue("kodak_portra_400").getString("print"))
        assertEquals("kodak_2383", byId.getValue("kodak_vision3_500t").getString("print"))
        assertEquals("kodak_2383", byId.getValue("kodak_verita_200d").getString("print"))
    }
}
