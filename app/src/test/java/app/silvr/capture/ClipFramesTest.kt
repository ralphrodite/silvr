package app.silvr.capture

import app.silvr.TestCatalog
import app.silvr.film.Recipe
import app.silvr.film.VideoAspect
import app.silvr.film.VideoGate
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What each frame of a clip renders with, and how it's framed and timed in the MP4. */
class ClipFramesTest {
    private val catalog = TestCatalog.catalog()

    @Test
    fun aSlideFrameIsScannedAndANegativeFrameIsPrintedBothInSrgbWithTheGatesGrain() {
        val slide = ClipFrames.params(Recipe("kodak_ektachrome_100"), catalog, facts = null, sensorGainEv = 0f, gateMm = VideoGate.Cine16.mm, seed = 7)
        assertTrue(slide.getJSONObject("io").getBoolean("scan_film"))
        assertEquals("sRGB", slide.getJSONObject("io").getString("output_color_space"))
        assertEquals(VideoGate.Cine16.mm.toDouble(), slide.getJSONObject("camera").getDouble("film_format_mm"), 1e-6)
        assertEquals(7, slide.getJSONObject("film_render").getJSONObject("grain").getInt("seed"))

        val negative = ClipFrames.params(Recipe("kodak_vision3_500t"), catalog, facts = null, sensorGainEv = 0f, gateMm = VideoGate.Super35.mm, seed = 1)
        assertFalse(negative.getJSONObject("io").has("scan_film"))
        assertEquals("sRGB", negative.getJSONObject("io").getString("output_color_space"))
        assertEquals(VideoGate.Super35.mm.toDouble(), negative.getJSONObject("camera").getDouble("film_format_mm"), 1e-6)
        assertEquals("the RAW develops with its white balance", true, negative.getJSONObject("io").has("raw_white_balance"))
    }

    @Test
    fun eachFrameGetsItsOwnGrainAndItsSensorGainOnTopOfTheRawCalibration() {
        val recipe = Recipe("kodak_vision3_500t")
        val a = ClipFrames.params(recipe, catalog, null, sensorGainEv = 0f, gateMm = 24.89f, seed = 1)
        val b = ClipFrames.params(recipe, catalog, null, sensorGainEv = 0.5f, gateMm = 24.89f, seed = 2)
        assertEquals(1, a.getJSONObject("film_render").getJSONObject("grain").getInt("seed"))
        assertEquals(2, b.getJSONObject("film_render").getJSONObject("grain").getInt("seed"))
        val evA = a.getJSONObject("camera").getDouble("exposure_compensation_ev")
        val evB = b.getJSONObject("camera").getDouble("exposure_compensation_ev")
        assertEquals(Recipe.RAW_CALIBRATION_EV.toDouble(), evA, 1e-6)
        assertEquals(0.5, evB - evA, 1e-6)
    }

    @Test
    fun aClipPrintsOnItsOwnPaperOrOnVideoModesPaperForItsFilm() {
        assertEquals("kodak_2383", ClipFrames.paper(Recipe("kodak_vision3_500t"), catalog))
        assertEquals("kodak_portra_endura", ClipFrames.paper(Recipe("kodak_vision3_500t", paper = "kodak_portra_endura"), catalog))
    }

    @Test
    fun theUvMatrixCropsTheCentreAndFlipsTheTopRowFirstUpload() {
        // 2.39:1 strip of an upright 1536×2048 frame: full width, the middle 642 rows.
        val crop = VideoAspect.Scope239.uvCropBounds(1536, 2048, 1536, 642)
        val m = ClipFrames.uvMatrix(crop)
        fun uv(x: Float, y: Float) = floatArrayOf(m[0] * x + m[4] * y + m[12], m[1] * x + m[5] * y + m[13])
        // The output's bottom-left (0, 0) samples the crop's bottom row: its v is the crop's vMax.
        assertArrayEquals(floatArrayOf(0f, crop[3]), uv(0f, 0f), 1e-6f)
        // The output's top-right (1, 1) samples the crop's first row at its right edge.
        assertArrayEquals(floatArrayOf(1f, crop[1]), uv(1f, 1f), 1e-6f)
        assertEquals(642f / 2048f, crop[3] - crop[1], 1e-6f)
    }

    @Test
    fun theEncoderSizeIsAlignedAndShrunkKeepingItsShapeUntilTheEncoderTakesIt() {
        assertEquals(2048 to 1536, ClipFrames.fitEncoderSize(2048, 1536, 2, 2) { _, _ -> true })
        // 16-pixel alignment rounds down.
        assertEquals(1536 to 640, ClipFrames.fitEncoderSize(1536, 642, 16, 16) { _, _ -> true })
        // An encoder that refuses anything taller than 2176 px: a portrait 2458 px clip shrinks.
        val (w, h) = ClipFrames.fitEncoderSize(1842, 2458, 2, 2) { _, hh -> hh <= 2176 }
        assertTrue(h <= 2176)
        assertEquals(1842.0 / 2458.0, w.toDouble() / h, 0.01)
        // Nothing accepted at all: the aligned full size, for the encoder to refuse with its own error.
        assertEquals(2048 to 1536, ClipFrames.fitEncoderSize(2049, 1537, 2, 2) { _, _ -> false })
    }

    @Test
    fun framesAreTimedFromFrameZeroKeepingGapsAndSkippingStampsThatGoBack() {
        val stamps = listOf(1_000L, 42_667L, 125_999L, 125_999L, 100_000L, 167_667L)
        assertEquals(listOf(0L, 41_667L, 124_999L, null, null, 166_667L), ClipFrames.presentationTimes(stamps))
        assertEquals(emptyList<Long?>(), ClipFrames.presentationTimes(emptyList()))
        // First to last stamp plus one frame at 24 fps.
        assertEquals(166_667L + 41_666_666L, ClipFrames.durationNs(stamps, 24))
        assertEquals(0L, ClipFrames.durationNs(emptyList(), 24))
    }

    @Test
    fun soundFramesAndPercentagesRoundSensibly() {
        assertEquals(48_000L, ClipFrames.audioFrames(1_000_000_000L))
        assertEquals(2_000L, ClipFrames.audioFrames(41_666_667L))
        assertEquals(0L, ClipFrames.audioFrames(-5L))
        assertEquals(37, ClipFrames.percent(37, 100))
        assertEquals(100, ClipFrames.percent(120, 100))
        assertEquals(0, ClipFrames.percent(3, 0))
    }

    @Test
    fun anUnreadableDngStillGetsLabWhiteBalanceWithoutACast() {
        val params = ClipFrames.params(Recipe("kodak_vision3_500t"), catalog, facts = null, sensorGainEv = 0f, gateMm = 24.89f, seed = 1)
        val wb = params.getJSONObject("io").getJSONObject("raw_white_balance")
        assertNull("no colour data, no cast", wb.optJSONArray("cast"))
    }
}
