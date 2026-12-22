package app.silvr.ui

import app.silvr.film.AdvisorConfidence
import app.silvr.film.FilmStock
import app.silvr.film.Grain
import app.silvr.film.Halation
import app.silvr.film.SceneCondition
import app.silvr.film.StockAdvice
import app.silvr.film.StockRecommendation
import app.silvr.film.boxSpeedOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The editor's LCD readouts: what goes in segments, what goes beside them as a unit. */
class EditorToolsTest {
    @Test
    fun readoutsSplitIntoSegmentsAndUnit() {
        assertEquals("+0.7" to "EV", splitReadout("+0.7 EV"))
        assertEquals("-1.3" to "EV", splitReadout("−1.3 EV"))
        assertEquals("5500" to "K", splitReadout("5500 K"))
        assertEquals("35" to "%", splitReadout("35%"))
        assertEquals("-2.5" to "°", splitReadout("-2.5°"))
        assertEquals("1.00" to "", splitReadout("1.00"))
        assertEquals("+3" to "", splitReadout(signed(3f)))
        assertEquals("-2" to "", splitReadout(signed(-2f)))
    }

    @Test
    fun aReadoutWithNoNumberIsAllUnit() {
        assertEquals("" to "Daylight", splitReadout("Daylight"))
        assertEquals("" to "-", splitReadout("-"))
    }

    @Test
    fun theFilmTabShowsTheSameBoxSpeedAsThePicker() {
        assertEquals(400, boxSpeedOf("kodak_portra_400", "Kodak Portra 400"))
        assertEquals(125, boxSpeedOf("kodak_aerocolor_2460", "Kodak Aerocolor IV 2460"))
        assertEquals(800, boxSpeedOf("cinestill_800t", "CineStill 800T"))
    }

    @Test
    fun speedsWithALetterSuffixOrNoNumberAreReadRight() {
        assertEquals(100, boxSpeedOf("fujifilm_provia_100f", "Fujifilm Provia 100F"))
        assertEquals(100, boxSpeedOf("fujifilm_astia_100f", "Fujifilm Astia 100F"))
        assertEquals(160, boxSpeedOf("fujifilm_pro_160ns", "Fujifilm Pro 160NS"))
        assertEquals(400, boxSpeedOf("fujifilm_pro_400h", "Fujifilm Pro 400H"))
        assertEquals(64, boxSpeedOf("fujifilm_f64d", "Fujifilm F-64D"))
        assertEquals(500, boxSpeedOf("kodak_vision3_500t", "Kodak Vision3 500T"))
        assertEquals(3200, boxSpeedOf("ilford_delta_3200", "Ilford Delta 3200 Professional"))
        assertEquals(125, boxSpeedOf("ilford_fp4_plus", "Ilford FP4 Plus"))
        assertEquals(100, boxSpeedOf("lomography_lomochrome_metropolis", "LomoChrome Metropolis"))
    }

    @Test
    fun editorAdvisorPresentationRespectsPassiveSettingWhileKeepingOnDemandSheet() {
        fun stock(id: String) = FilmStock(
            id = id,
            name = id,
            printName = "Endura",
            lutFile = "",
            lutSize = 33,
            lutColumns = 6,
            stopsAboveMidgray = 4f,
            cine = false,
            reversal = false,
            filmFormatMm = 35f,
            halation = Halation(floatArrayOf(0f, 0f, 0f), floatArrayOf(65f, 65f, 65f), 2, 0.5f, true, floatArrayOf(2f, 2f, 2f), floatArrayOf(9f, 9f, 9f), floatArrayOf(0.5f, 0.5f, 0.5f)),
            grain = Grain(0.2f, floatArrayOf(1f, 1f, 1f), floatArrayOf(0.9f, 0.9f, 0.9f), 0.5f),
        )
        val advice = StockAdvice(
            condition = SceneCondition.NightTungsten,
            confidence = AdvisorConfidence.High,
            ev100 = 2.5f,
            kelvin = 3050,
            picks = listOf(
                StockRecommendation(stock("cinestill_800t"), "Tungsten balanced", 90f),
                StockRecommendation(stock("kodak_portra_800"), "High speed", 80f),
                StockRecommendation(stock("ilford_delta_3200"), "Low light B&W", 75f),
            ),
            activeWarning = "Slide film struggles in low light",
            currentIsStrongMatch = false,
        )

        val empty = resolveEditorAdvisorPresentation(null, advisorOpen = false, passiveHintsEnabled = true)
        assertFalse(empty.canOpen)
        assertTrue(empty.recommendedIds.isEmpty())
        assertNull(empty.passiveWarning)
        assertFalse(empty.adviseLedOn)

        // Setting ON: passive strip markers, ticker warning, and warning LED are active.
        val active = resolveEditorAdvisorPresentation(advice, advisorOpen = false, passiveHintsEnabled = true)
        assertTrue(active.canOpen)
        assertEquals(setOf("cinestill_800t", "kodak_portra_800", "ilford_delta_3200"), active.recommendedIds)
        assertEquals("Slide film struggles in low light", active.passiveWarning)
        assertTrue(active.adviseLedOn)

        // Setting OFF: passive strip dots, ticker warning, and passive LED hide, while ADVISE stays enabled.
        val quiet = resolveEditorAdvisorPresentation(advice, advisorOpen = false, passiveHintsEnabled = false)
        assertTrue(quiet.canOpen)
        assertTrue(quiet.recommendedIds.isEmpty())
        assertNull(quiet.passiveWarning)
        assertFalse(quiet.adviseLedOn)

        // Setting OFF + sheet open: LED reflects the open sheet without passive hints.
        val quietOpen = resolveEditorAdvisorPresentation(advice, advisorOpen = true, passiveHintsEnabled = false)
        assertTrue(quietOpen.canOpen)
        assertTrue(quietOpen.recommendedIds.isEmpty())
        assertNull(quietOpen.passiveWarning)
        assertTrue(quietOpen.adviseLedOn)
    }

    @Test
    fun editorStatusToneUsesDynamicFilmAccentForActiveToolsAndReservesCautionForWarnings() {
        assertEquals(
            app.silvr.ui.expressive.StatusTone.Accent,
            editorStatusTone(hasError = false, pickingNeutral = false, autoEditing = true, autoExposing = false, showingStyleWarning = false),
        )
        assertEquals(
            app.silvr.ui.expressive.StatusTone.Accent,
            editorStatusTone(hasError = false, pickingNeutral = false, autoEditing = false, autoExposing = true, showingStyleWarning = false),
        )
        assertEquals(
            app.silvr.ui.expressive.StatusTone.Accent,
            editorStatusTone(hasError = false, pickingNeutral = true, autoEditing = false, autoExposing = false, showingStyleWarning = false),
        )
        assertEquals(
            app.silvr.ui.expressive.StatusTone.Neutral,
            editorStatusTone(hasError = false, pickingNeutral = false, autoEditing = false, autoExposing = false, showingStyleWarning = false),
        )
        assertEquals(
            app.silvr.ui.expressive.StatusTone.Caution,
            editorStatusTone(hasError = false, pickingNeutral = false, autoEditing = false, autoExposing = false, showingStyleWarning = true),
        )
        assertEquals(
            app.silvr.ui.expressive.StatusTone.Error,
            editorStatusTone(hasError = true, pickingNeutral = false, autoEditing = true, autoExposing = false, showingStyleWarning = false),
        )
    }

    @Test
    fun clampEditorPanLocksAtOneXAndBoundsAtHigherZoom() {
        assertEquals(androidx.compose.ui.geometry.Offset.Zero, clampEditorPan(120f, -80f, 1000f, 1500f, 1f))
        assertEquals(androidx.compose.ui.geometry.Offset.Zero, clampEditorPan(120f, -80f, 0f, 1500f, 2.5f))
        // At 2.5x on 1000x1500, max pan is (750, 1125)
        assertEquals(androidx.compose.ui.geometry.Offset(750f, -1125f), clampEditorPan(900f, -2000f, 1000f, 1500f, 2.5f))
        assertEquals(androidx.compose.ui.geometry.Offset(200f, -300f), clampEditorPan(200f, -300f, 1000f, 1500f, 2.5f))
    }
}
