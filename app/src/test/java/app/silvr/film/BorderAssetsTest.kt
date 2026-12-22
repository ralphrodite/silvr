package app.silvr.film

import app.silvr.settings.Aspect
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BorderAssetsTest {

    @Test
    fun mapsAspectsToBundledStripFormatsAndAssetCandidates() {
        assertEquals(StripFormat.Full, BorderAssets.stripFormatFor(Aspect.ThreeTwo))
        assertEquals(StripFormat.Half, BorderAssets.stripFormatFor(Aspect.FourThree))
        assertNull(BorderAssets.stripFormatFor(Aspect.FiveFour))
        assertNull(BorderAssets.stripFormatFor(Aspect.Square))

        assertEquals(listOf("negs/borders/film.png"), BorderAssets.assetCandidates(Border.Film, Aspect.FiveFour, "kodak_portra_400"))
        assertEquals(listOf("negs/borders/film.png"), BorderAssets.assetCandidates(Border.Film, Aspect.Square, "kodak_portra_400"))
        assertEquals(
            listOf("negs/borders/35mm/full/kodak_portra_400.png", "negs/borders/35mm/full/generic.png"),
            BorderAssets.assetCandidates(Border.Film35, Aspect.ThreeTwo, "kodak_portra_400"),
        )
        assertEquals(
            listOf("negs/borders/35mm/half/ilford_hp5_plus.png", "negs/borders/35mm/half/generic.png"),
            BorderAssets.assetCandidates(Border.Film35, Aspect.FourThree, "ilford_hp5_plus"),
        )
        assertTrue(BorderAssets.assetCandidates(Border.Film35, Aspect.FiveFour, "kodak_portra_400").isEmpty())
        assertTrue(BorderAssets.assetCandidates(Border.Film35, Aspect.Square, "kodak_portra_400").isEmpty())
    }

    @Test
    fun rotationMatchesNegsBorderGeometry() {
        // 120 Film border asset is landscape, so it turns 270 degrees for portrait images.
        assertFalse(BorderAssets.shouldTurn(Border.Film, Aspect.FourThree, photoPortrait = false))
        assertTrue(BorderAssets.shouldTurn(Border.Film, Aspect.FourThree, photoPortrait = true))

        // Full-frame 35mm strip has a landscape gate -> turns for portrait photos only.
        assertFalse(BorderAssets.shouldTurn(Border.Film35, Aspect.ThreeTwo, photoPortrait = false))
        assertTrue(BorderAssets.shouldTurn(Border.Film35, Aspect.ThreeTwo, photoPortrait = true))

        // Half-frame 35mm strip has a portrait gate -> turns for landscape photos only.
        assertTrue(BorderAssets.shouldTurn(Border.Film35, Aspect.FourThree, photoPortrait = false))
        assertFalse(BorderAssets.shouldTurn(Border.Film35, Aspect.FourThree, photoPortrait = true))
    }

    @Test
    fun film35LayoutRotatesGateWindowCleanly() {
        assertNull(BorderAssets.film35Layout(Aspect.FiveFour, photoPortrait = true))
        assertNull(BorderAssets.film35Layout(Aspect.Square, photoPortrait = true))

        val landscapeFull = BorderAssets.film35Layout(Aspect.ThreeTwo, photoPortrait = false)
        assertNotNull(landscapeFull)
        assertEquals(38f / 35f, landscapeFull!!.canvasRatio, 1e-5f)
        assertEquals(BorderAssets.DEFAULT_WINDOW, landscapeFull.gate)

        val portraitFull = BorderAssets.film35Layout(Aspect.ThreeTwo, photoPortrait = true)!!
        assertEquals(35f / 38f, portraitFull.canvasRatio, 1e-5f)
        val w = BorderAssets.DEFAULT_WINDOW
        assertEquals(w.y, portraitFull.gate.x, 1e-5f)
        assertEquals(1f - w.x - w.width, portraitFull.gate.y, 1e-5f)
        assertEquals(w.height, portraitFull.gate.width, 1e-5f)
        assertEquals(w.width, portraitFull.gate.height, 1e-5f)
    }

    @Test
    fun parsesFramesJsonWindowAndNinePatchSplitsSafely() {
        val sampleJson = """
            {
              "full": { "window": [0.05, 0.10, 0.90, 0.80] },
              "half": { "window": [0.06, 0.14, 0.88, 0.72] }
            }
        """.trimIndent()
        val parsed = BorderAssets.parseWindow(sampleJson, StripFormat.Half)
        assertEquals(NormalizedRect(0.06f, 0.14f, 0.88f, 0.72f), parsed)
        assertEquals(BorderAssets.DEFAULT_WINDOW, BorderAssets.parseWindow("{bad", StripFormat.Full))

        val (dst, src) = BorderAssets.ninePatchAxisSplits(dstLen = 800, dstShort = 600, texLen = 2000, texShort = 1500)
        // 2.5% of 600 = 15, 2.5% of 1500 = 38
        assertArrayEquals(intArrayOf(0, 15, 785, 800), dst)
        assertArrayEquals(intArrayOf(0, 38, 1962, 2000), src)
    }
}
