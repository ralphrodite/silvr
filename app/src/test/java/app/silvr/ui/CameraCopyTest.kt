package app.silvr.ui

import app.silvr.film.FilmStock
import app.silvr.film.Grain
import app.silvr.film.Halation
import org.junit.Assert.assertEquals
import org.junit.Test

/** Words on the camera body: film chip lines, the picker's leaflet, the advisor's banners. */
class CameraCopyTest {
    private fun stock(name: String, printName: String, reversal: Boolean) = FilmStock(
        id = "test",
        name = name,
        printName = printName,
        lutFile = "",
        lutSize = 33,
        lutColumns = 0,
        stopsAboveMidgray = 4f,
        cine = false,
        reversal = reversal,
        filmFormatMm = 35f,
        halation = Halation(floatArrayOf(0f), floatArrayOf(1f), 1, 0f, false, floatArrayOf(1f), floatArrayOf(1f), floatArrayOf(0f)),
        grain = Grain(1f, floatArrayOf(1f, 1f, 1f), floatArrayOf(1f, 1f, 1f), 0f),
    )

    @Test
    fun theFilmWindowSplitsLongNamesAtASpaceNeverInsideAWord() {
        assertEquals("800T", splitFilmName("800T"))
        assertEquals("C200", splitFilmName("C200"))
        assertEquals("Ektachrome\n100", splitFilmName("Ektachrome 100"))
        assertEquals("Aerochrome\nIII 1443 IR", splitFilmName("Aerochrome III 1443 IR"))
        assertEquals("Color\nNegative 100", splitFilmName("Color Negative 100"))
        // One long word stays whole rather than splitting mid-word.
        assertEquals("Superia1600X", splitFilmName("Superia1600X"))
    }

    @Test
    fun theLeafletSaysASlideIsScannedAndANegativeIsPrinted() {
        assertEquals(
            "Scanned as a transparency. Developed E-6.",
            leafletLine(stock("Kodak Aerochrome III 1443", "Scanned transparency", reversal = true)),
        )
        assertEquals(
            "Printed on Kodak Professional Portra Endura. Developed C-41.",
            leafletLine(stock("CineStill 800T", "Kodak Professional Portra Endura", reversal = false)),
        )
    }

    @Test
    fun theAdvisorLineKeepsTheConditionsFirstWord() {
        assertEquals("Night: try Portra 800", adviceLine("NIGHT · LOW LIGHT", "Portra 800"))
        assertEquals("Night: try 800T", adviceLine("NIGHT · TUNGSTEN", "800T"))
        assertEquals("Portrait: try Portra 400", adviceLine("PORTRAIT", "Portra 400"))
        assertEquals("Even: try Gold 200", adviceLine("EVEN / SHADE", "Gold 200"))
    }

    @Test
    fun thePickersAdvisorLineNamesTwoFilms() {
        assertEquals(
            "Night: Portra 800, Reala 500D",
            pickerAdviceLine("NIGHT · LOW LIGHT", listOf("Portra 800", "Reala 500D", "Delta 3200")),
        )
        assertEquals("Portrait: Portra 400", pickerAdviceLine("PORTRAIT", listOf("Portra 400")))
    }
}
