package app.silvr.ui.expressive

import app.silvr.ui.FilmPalette
import app.silvr.ui.SilvrShape
import app.silvr.ui.SilvrSize
import app.silvr.ui.Space
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Silvr Expressive kit's pure logic (docs/plan-ui-rebuild-m3-expressive.md, phase 2). */
class ExpressiveKitTest {

    // ---- Shutter ---------------------------------------------------------------------------------

    @Test
    fun readyShutterIsACreamCircleThatTakesAPhoto() {
        val look = shutterLook(SilvrShutterState.Ready, CaptureKind.Photo)
        assertEquals(DiscForm.Circle, look.disc)
        assertEquals(ShutterInk.Cream, look.ring)
        assertEquals(ShutterInk.Cream, look.discInk)
        assertTrue(look.interactive)
        assertFalse(look.recordDot)
        assertFalse(look.breathes)
        assertEquals("Take photo", look.description)
        assertNull(look.stateDescription)
    }

    @Test
    fun readyVideoShutterCarriesTheRecordDot() {
        val look = shutterLook(SilvrShutterState.Ready, CaptureKind.Video)
        assertEquals(DiscForm.Circle, look.disc)
        assertTrue(look.recordDot)
        assertEquals("Start recording", look.description)
        assertEquals("Start recording", look.clickLabel)
    }

    @Test
    fun exposingBurstBloomsIntoTheCookieAndAsksToHoldStill() {
        val look = shutterLook(SilvrShutterState.Exposing, CaptureKind.Photo)
        assertEquals(DiscForm.Cookie, look.disc)
        assertEquals(ShutterInk.Live, look.ring)
        assertEquals(ShutterInk.Cream, look.discInk)
        assertFalse("a burst can't be pressed again", look.interactive)
        assertTrue(look.breathes)
        assertEquals("Capturing, hold still", look.stateDescription)
    }

    @Test
    fun countdownAndRecordingShowAnAmberStopThatCanBePressed() {
        val countdown = shutterLook(SilvrShutterState.CountingDown, CaptureKind.Photo)
        assertEquals(DiscForm.Stop, countdown.disc)
        assertEquals(ShutterInk.Live, countdown.discInk)
        assertTrue(countdown.interactive)
        assertEquals("Cancel self-timer", countdown.description)
        assertFalse(countdown.breathes)

        val recording = shutterLook(SilvrShutterState.Recording, CaptureKind.Video)
        assertEquals(DiscForm.Stop, recording.disc)
        assertEquals(ShutterInk.Live, recording.ring)
        assertTrue(recording.interactive)
        assertTrue(recording.breathes)
        assertEquals("Stop recording", recording.description)
        assertEquals("Recording", recording.stateDescription)
    }

    @Test
    fun unavailableShutterIsMutedAndInert() {
        val look = shutterLook(SilvrShutterState.Unavailable, CaptureKind.Photo)
        assertEquals(ShutterInk.Muted, look.ring)
        assertEquals(ShutterInk.Muted, look.discInk)
        assertFalse(look.interactive)
        assertEquals("Unavailable", look.stateDescription)
    }

    @Test
    fun noStateUsesAmberAsABareSelectedLook() {
        // Live states are always the amber ring or stop, never a cream disc with an amber dot,
        // except the ready video shutter's record dot.
        for (state in SilvrShutterState.entries) {
            val look = shutterLook(state, CaptureKind.Photo)
            assertFalse("$state photo shutter must not show the record dot", look.recordDot)
        }
    }

    // ---- Carousel ----------------------------------------------------------------------------

    private val catalogue = listOf("portra400", "gold200", "ektar100", "xtra400", "velvia50", "hp5", "trix")

    @Test
    fun carouselPutsTheLoadedStockFirstThenTheSuggestionThenRecents() {
        val order = carouselOrder(
            loaded = "ektar100",
            suggested = "gold200",
            recent = listOf("hp5", "ektar100", "trix"),
            catalogue = catalogue,
        )
        assertEquals(listOf("ektar100", "gold200", "hp5", "trix", "portra400", "xtra400", "velvia50"), order)
    }

    @Test
    fun carouselDropsUnknownIdsAndRepeatsAndKeepsTheLimit() {
        val order = carouselOrder(
            loaded = "portra400",
            suggested = "portra400",
            recent = listOf("gone_stock", "gold200", "gold200"),
            catalogue = catalogue,
            limit = 3,
        )
        assertEquals(listOf("portra400", "gold200", "ektar100"), order)
    }

    @Test
    fun carouselWithoutSuggestionOrRecentsFollowsTheCatalogue() {
        val order = carouselOrder(loaded = "velvia50", suggested = null, recent = emptyList(), catalogue = catalogue)
        assertEquals("velvia50", order.first())
        assertEquals(catalogue.size, order.size)
    }

    // ---- Groups and lists -------------------------------------------------------------------------

    @Test
    fun connectedGroupPositions() {
        assertEquals(GroupPosition.Only, groupPosition(0, 1))
        assertEquals(listOf(GroupPosition.Leading, GroupPosition.Trailing), (0 until 2).map { groupPosition(it, 2) })
        assertEquals(
            listOf(GroupPosition.Leading, GroupPosition.Middle, GroupPosition.Middle, GroupPosition.Trailing),
            (0 until 4).map { groupPosition(it, 4) },
        )
    }

    @Test
    fun listRowShapesRoundOnlyTheGroupsOuterCorners() {
        assertSame(SilvrShape.ListOnly, listRowShape(0, 1))
        assertSame(SilvrShape.ListFirst, listRowShape(0, 3))
        assertSame(SilvrShape.ListMiddle, listRowShape(1, 3))
        assertSame(SilvrShape.ListLast, listRowShape(2, 3))
    }

    // ---- Slider ----------------------------------------------------------------------------------

    @Test
    fun detentTicksWhenCrossingOrLandingOnTheDefault() {
        assertTrue(crossesDetent(-0.3f, 0.3f, 0f))
        assertTrue(crossesDetent(0.3f, 0f, 0f))
        assertFalse(crossesDetent(0.3f, 0.6f, 0f))
        assertFalse(crossesDetent(0f, 0f, 0f))
    }

    @Test
    fun exposureSnapsToCameraStepsWithinRange() {
        val third = 1f / 3f
        assertEquals(third, snapToStep(0.4f, third, -2f..2f), 1e-5f)
        assertEquals(-2f, snapToStep(-5f, third, -2f..2f), 1e-5f)
        assertEquals(0.37f, snapToStep(0.37f, 0f, -2f..2f), 1e-5f)
    }

    @Test
    fun exposureSliderTicksOnlyAtWholeStops() {
        val range = -2f..2f
        val steps = 11 // third stops over four stops
        val shown = (0..12).filter { showsTick(it / 12f, range, steps, tickEvery = 1f) }
        assertEquals(listOf(0, 3, 6, 9, 12), shown)
        assertTrue((0..12).all { showsTick(it / 12f, range, steps, tickEvery = 0f) })
        val wide = (0..24).count { showsTick(it / 24f, -4f..4f, 23, tickEvery = 1f) }
        assertEquals(9, wide)
    }

    @Test
    fun asymmetricCenteredSlidersMapDefaultExactlyToCenterAndRoundTrip() {
        // Temperature (2000..12000 K, default 5500 K), Tint (0.5..2.0, default 1.0), Halation (0..3, default 1.0)
        assertTrue(isAsymmetricCentered(2000f..12000f, 5500f))
        assertTrue(isAsymmetricCentered(2000f..12000f, 3200f))
        assertTrue(isAsymmetricCentered(0.5f..2.0f, 1.0f))
        assertTrue(isAsymmetricCentered(0f..3f, 1.0f))

        // Symmetric centered and start-anchored sliders stay linear
        assertFalse(isAsymmetricCentered(-3f..3f, 0f))
        assertFalse(isAsymmetricCentered(0f..2f, 1f))
        assertFalse(isAsymmetricCentered(-15f..15f, 0f))
        assertFalse(isAsymmetricCentered(0f..1f, 0f))

        for ((range, default) in listOf(
            (2000f..12000f) to 5500f,
            (2000f..12000f) to 3200f,
            (0.5f..2.0f) to 1.0f,
            (0f..3f) to 1.0f,
        )) {
            assertEquals(0.5f, valueToCenteredFraction(default, range, default), 1e-5f)
            assertEquals(0f, valueToCenteredFraction(range.start, range, default), 1e-5f)
            assertEquals(1f, valueToCenteredFraction(range.endInclusive, range, default), 1e-5f)
            assertEquals(default, centeredFractionToValue(0.5f, range, default), 1e-3f)
            assertEquals(range.start, centeredFractionToValue(0f, range, default), 1e-3f)
            assertEquals(range.endInclusive, centeredFractionToValue(1f, range, default), 1e-3f)
            val lowMid = (range.start + default) / 2f
            assertEquals(0.25f, valueToCenteredFraction(lowMid, range, default), 1e-4f)
            assertEquals(lowMid, centeredFractionToValue(0.25f, range, default), 1e-2f)
            val highMid = (default + range.endInclusive) / 2f
            assertEquals(0.75f, valueToCenteredFraction(highMid, range, default), 1e-4f)
            assertEquals(highMid, centeredFractionToValue(0.75f, range, default), 1e-2f)
        }
    }

    @Test
    fun filmCardsTakeTheirStocksCanisterColours() {
        val gold = FilmPalette.forId("kodak_gold_200")
        val canister = gold.canister()
        assertEquals(gold.canisterLeft, canister.light)
        assertEquals(gold.canisterMid, canister.body)
        assertEquals(gold.canisterRight, canister.deep)
    }

    @Test
    fun filmRollArtScalesWithCardAndShrinksForTwoLineLabels() {
        val carouselOneLine = filmRollArtSide(width = 76f, height = 59f)
        val carouselTwoLineLoaded = filmRollArtSide(width = 76f, height = 42f)
        val carouselLargeFont = filmRollArtSide(width = 76f, height = 34f)
        val gridCard = filmRollArtSide(width = 118f, height = 84f)

        assertEquals(39.52f, carouselOneLine, 0.05f)
        assertEquals(36.12f, carouselTwoLineLoaded, 0.05f)
        assertTrue("1.3x font scale shrinks roll to fit above two lines", carouselLargeFont < carouselTwoLineLoaded)
        assertTrue("3-column Films grid card draws a proportionally larger roll", gridCard > carouselOneLine * 1.4f)
        assertEquals(0f, filmRollArtSide(0f, 50f), 1e-5f)
        assertEquals(0f, filmRollArtSide(76f, -4f), 1e-5f)
    }

    @Test
    fun filmCarouselDimsWhileDisabled() {
        assertEquals(1f, filmCarouselAlpha(enabled = true), 1e-5f)
        assertTrue("disabled carousel dims during a burst", filmCarouselAlpha(enabled = false) in 0.3f..0.5f)
    }

    @Test
    fun touchTargetsAndShutterKeepMaterial3Metrics() {
        assertTrue(SilvrSize.TouchTarget >= Space.x12)
        assertTrue(SilvrSize.Shutter > SilvrSize.ShutterDisc)
    }
}
