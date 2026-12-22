package app.silvr.film

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExposurePlacementTest {
    @Test
    fun ratingForPlacementKeepsTheRawHdrBaselineInsideTheRender() {
        // RAW HDR on the POCO (2026-11-18): calibration 0.7 + BaselineExposure 0 + HDR gain 2.0.
        // negs renders at rating + 2.7 EV and solves a Prep gain on top; a photo that already
        // matches its reference solves to about 0 and keeps its rating (it used to drop to -2.7).
        val hdrBaseline = Recipe.rawBaselineEv(raw = true, baselineExposureEv = 0f, rawGainEv = 2f)
        assertEquals(2.7f, hdrBaseline, 0.001f)
        val rating = ratingForPlacement(exposureEv = 0.02, currentRating = 0f)
        assertEquals(0f, rating, 0.001f)
        // What negs exposes after Auto equals what it rendered plus the solved gain.
        assertEquals(0f + hdrBaseline + 0.02f, rating + hdrBaseline, 0.05f)
    }

    @Test
    fun ratingForPlacementAddsTheSolvedChangeToTheCurrentRating() {
        assertEquals(-0.4f, ratingForPlacement(exposureEv = 0.6, currentRating = -1f), 0.001f)
        assertEquals(0.5f, ratingForPlacement(exposureEv = 0.47, currentRating = 0f), 0.001f)
        // Auto again on a placed photo leaves it where it is.
        assertEquals(-1.2f, ratingForPlacement(exposureEv = 0.0, currentRating = -1.2f), 0.001f)
    }

    @Test
    fun ratingForPlacementClampsToEditorRange() {
        assertEquals(3.0f, ratingForPlacement(exposureEv = 2.5, currentRating = 1.5f), 0.001f)
        assertEquals(-3.0f, ratingForPlacement(exposureEv = -2.4, currentRating = -1f), 0.001f)
    }

    @Test
    fun fitReferenceSizePreservesAspectWithinMaxSide() {
        assertEquals(768 to 1024, fitReferenceSize(3000, 4000, maxSide = 1024))
        assertEquals(600 to 800, fitReferenceSize(600, 800, maxSide = 1024))
        assertEquals(1024 to 2, fitReferenceSize(4096, 4, maxSide = 1024))
    }

    @Test
    fun aspectMismatchIsSymmetricAndEnforcesTwoPercentLimit() {
        assertEquals(0.02f, MAX_REFERENCE_ASPECT_MISMATCH, 1e-6f)
        assertEquals(0f, aspectMismatch(4096, 3072, 512, 384), 1e-5f)
        assertTrue(aspectMismatch(4096, 3072, 512, 384) <= MAX_REFERENCE_ASPECT_MISMATCH)

        // Symmetric regardless of argument order
        assertEquals(
            aspectMismatch(1000, 1000, 1025, 1000),
            aspectMismatch(1025, 1000, 1000, 1000),
            1e-6f,
        )
        assertTrue(aspectMismatch(1000, 1000, 1025, 1000) > MAX_REFERENCE_ASPECT_MISMATCH)
        assertTrue(aspectMismatch(3000, 4000, 1024, 768) > MAX_REFERENCE_ASPECT_MISMATCH)
        assertTrue(aspectMismatch(0, 4000, 300, 400).isInfinite())
        assertTrue(aspectMismatch(3000, 4000, -1, 400).isInfinite())
    }

    @Test
    fun meteredRawReferencePixelsAppliesBaselineGainRollsOffHighlightsAndIsOpaque() {
        // Two pixels: midtone neutral grey (118 -> ~0.18 linear) and near-white highlight (245).
        // Alpha intentionally 0x42 in input buffer to verify output forces opaque 0xFF alpha.
        val rgba = byteArrayOf(
            118, 118, 118, 0x42,
            245.toByte(), 245.toByte(), 245.toByte(), 0x10,
        )
        val pixels = meteredRawReferencePixels(
            rgba = rgba,
            pixelCount = 2,
            baselineExposureEv = 0.3f,
            rawGainEv = 0f,
        )
        assertEquals(2, pixels.size)

        val mid = pixels[0]
        val midA = (mid ushr 24) and 0xFF
        val midR = (mid ushr 16) and 0xFF
        val midG = (mid ushr 8) and 0xFF
        val midB = mid and 0xFF
        assertEquals(0xFF, midA)
        assertEquals(midR, midG)
        assertEquals(midG, midB)
        // +0.7 + 0.3 = +1.0 EV lift must brighten mid-grey cleanly without clipping.
        assertTrue("Expected brightened mid-grey > 150, got $midR", midR in 155..200)

        val hi = pixels[1]
        val hiA = (hi ushr 24) and 0xFF
        val hiR = (hi ushr 16) and 0xFF
        val hiG = (hi ushr 8) and 0xFF
        val hiB = hi and 0xFF
        assertEquals(0xFF, hiA)
        assertEquals(hiR, hiG)
        assertEquals(hiG, hiB)
        assertTrue("Expected smooth highlight roll-off in 240..255, got $hiR", hiR in 240..255)
        assertTrue(hiR >= midR)
    }
}
