package app.silvr.ui

import app.silvr.film.FilmStock
import app.silvr.film.Grain
import app.silvr.film.Halation
import org.junit.Assert.assertEquals
import org.junit.Test

/** The editor's stock tiles: the film over its speed or variant, short enough for a tile. */
class StockLabelTest {
    private fun fakeStock(name: String, id: String = "test") = FilmStock(
        id = id,
        name = name,
        printName = "",
        lutFile = "",
        lutSize = 33,
        lutColumns = 0,
        stopsAboveMidgray = 4f,
        cine = false,
        reversal = true,
        filmFormatMm = 35f,
        halation = Halation(floatArrayOf(0f), floatArrayOf(1f), 1, 0f, false, floatArrayOf(1f), floatArrayOf(1f), floatArrayOf(0f)),
        grain = Grain(1f, floatArrayOf(1f, 1f, 1f), floatArrayOf(1f, 1f, 1f), 0f),
    )

    @Test
    fun filmOverSpeed() {
        assertEquals("Kodachrome" to "64", stockLabel("Kodak Kodachrome 64"))
        assertEquals("Vision3" to "500T", stockLabel("Kodak Vision3 500T"))
        assertEquals("Portra" to "800 (Push 1)", stockLabel("Kodak Portra 800 (Push 1)"))
        assertEquals("Neopan" to "100 Acros II", stockLabel("Fujifilm Neopan 100 Acros II"))
    }

    @Test
    fun longNamesLoseWhatTheStripAlreadySays() {
        assertEquals("Double-X" to "5222", stockLabel("Kodak Double-X Negative Film 5222"))
        assertEquals("Tri-X Reversal" to "7266", stockLabel("Kodak Tri-X Reversal Film 7266"))
        assertEquals("Tri-X" to "400 exp.", stockLabel("Kodak Tri-X 400 (experimental)"))
        assertEquals("Delta" to "3200", stockLabel("Ilford Delta 3200 Professional"))
        assertEquals("Aerochrome III" to "1443 IR", stockLabel("Kodak Aerochrome III 1443 (infrared)"))
    }

    @Test
    fun theMakerStaysWhereItIsTheName() {
        assertEquals("CineStill" to "800T", stockLabel("CineStill 800T"))
        assertEquals("Infrared Color" to "(creative)", stockLabel("Infrared Color (creative)"))
        assertEquals("LomoChrome" to "Metropolis", stockLabel("LomoChrome Metropolis"))
        assertEquals("C200" to "", stockLabel("Fujifilm C200"))
    }

    @Test
    fun cameraStockLabelsKeepMakerlessNamesIntact() {
        assertEquals("Infrared Color", fakeStock("Infrared Color (creative)").label)
        assertEquals("LomoChrome Metropolis", fakeStock("LomoChrome Metropolis").label)
        assertEquals("Aerochrome III 1443 IR", fakeStock("Kodak Aerochrome III 1443 (infrared)").label)
        assertEquals("Portra 800 +1", fakeStock("Kodak Portra 800 (Push 1)").label)
    }

    @Test
    fun boxSpeedIsNeverACatalogueNumber() {
        assertEquals(800, fakeStock("Kodak Portra 800 (Push 1)").iso)
        assertEquals(500, fakeStock("Kodak Vision3 500T").iso)
        assertEquals(800, fakeStock("CineStill 800T").iso)
        assertEquals(3200, fakeStock("Ilford Delta 3200 Professional").iso)
        assertEquals(125, fakeStock("Kodak Aerocolor IV 2460", id = "kodak_aerocolor_2460").iso)
        assertEquals(250, fakeStock("Kodak Double-X Negative Film 5222", id = "kodak_doublex").iso)
        assertEquals(200, fakeStock("Kodak Tri-X Reversal Film 7266", id = "kodak_trix").iso)
        assertEquals(200, fakeStock("Kodak Aerochrome III 1443 (infrared)", id = "kodak_aerochrome_1443").iso)
        // An unknown catalogue number is not read as a speed: the default stands.
        assertEquals(400, fakeStock("Kodak Mystery Film 2460").iso)
    }
}
