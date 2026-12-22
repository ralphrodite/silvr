package app.silvr.engine

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** The editor's paper sheet offers papers of the film's kind, not every paper negs has. */
class PapersForTest {
    private val catalog = NegsCatalog(
        JSONObject(
            """
            {"profiles": [
              {"id": "kodak_portra_400", "name": "Kodak Portra 400", "paper": false, "positive": false, "bw": false},
              {"id": "ilford_hp5_plus", "name": "Ilford HP5 Plus", "paper": false, "positive": false, "bw": true},
              {"id": "kodak_ektachrome_100", "name": "Kodak Ektachrome 100", "paper": false, "positive": true, "bw": false},
              {"id": "kodak_portra_endura", "name": "Kodak Professional Portra Endura", "paper": true, "positive": false, "bw": false},
              {"id": "kodak_2383", "name": "Kodak Vision 2383", "paper": true, "positive": false, "bw": false},
              {"id": "kodak_2302", "name": "Kodak Print Film 2302", "paper": true, "positive": false, "bw": true},
              {"id": "ilford_multigrade", "name": "Ilford Multigrade RC Deluxe", "paper": true, "positive": false, "bw": true}
            ]}
            """.trimIndent(),
        ),
    )

    @Test
    fun aColourNegativeGetsColourPapersAndColourPrintFilm() {
        assertEquals(listOf("kodak_portra_endura", "kodak_2383"), catalog.papersFor("kodak_portra_400").map { it.id })
    }

    @Test
    fun aBwNegativeGetsBwPapers() {
        assertEquals(listOf("ilford_multigrade", "kodak_2302"), catalog.papersFor("ilford_hp5_plus").map { it.id })
    }

    @Test
    fun aPaperAlreadyInUseStaysOnTheList() {
        assertEquals(
            listOf("ilford_multigrade", "kodak_portra_endura", "kodak_2383"),
            catalog.papersFor("kodak_portra_400", current = "ilford_multigrade").map { it.id },
        )
    }

    @Test
    fun aSlideFilmIsScannedNotPrinted() {
        assertEquals(emptyList<String>(), catalog.papersFor("kodak_ektachrome_100").map { it.id })
    }
}
