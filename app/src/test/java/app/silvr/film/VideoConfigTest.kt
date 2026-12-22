package app.silvr.film

import app.silvr.engine.NegsCatalog
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoConfigTest {

    private fun stock(id: String, name: String, cine: Boolean = false) = FilmStock(
        id = id,
        name = name,
        printName = if (cine) "2383" else "Endura",
        lutFile = "$id.png",
        lutSize = 33,
        lutColumns = 6,
        stopsAboveMidgray = 4f,
        cine = cine,
        reversal = false,
        filmFormatMm = 35f,
        halation = Halation(
            strength = floatArrayOf(0f, 0f, 0f),
            firstSigmaUm = floatArrayOf(65f, 65f, 65f),
            bounces = 1,
            bounceDecay = 0.5f,
            renormalize = true,
            scatterCoreUm = floatArrayOf(2f, 2f, 2f),
            scatterTailUm = floatArrayOf(9f, 9f, 9f),
            scatterTailWeight = floatArrayOf(0.5f, 0.5f, 0.5f),
        ),
        grain = Grain(
            particleAreaUm2 = 0.2f,
            particleScale = floatArrayOf(1f, 1f, 1f),
            uniformity = floatArrayOf(0.9f, 0.9f, 0.9f),
            blurPx = 0.5f,
        ),
    )

    @Test
    fun videoGateMatchesCinemaFilmGateDimensions() {
        assertEquals(listOf(VideoGate.Super8, VideoGate.Cine16, VideoGate.Super35), VideoGate.entries)
        assertEquals(5.79f, VideoGate.Super8.mm, 1e-4f)
        assertEquals(10.26f, VideoGate.Cine16.mm, 1e-4f)
        assertEquals(24.89f, VideoGate.Super35.mm, 1e-4f)
    }

    @Test
    fun fourThreeAndSixteenNineFollowOrientationWhileFlatAndScopeStayLandscape() {
        // Viewfinder matte in portrait-locked UI
        assertEquals(3f / 4f, VideoAspect.FourThree.viewfinderAspect, 1e-4f)
        assertEquals(9f / 16f, VideoAspect.SixteenNine.viewfinderAspect, 1e-4f)
        assertEquals(1.85f, VideoAspect.Flat185.viewfinderAspect, 1e-4f)
        assertEquals(2.39f, VideoAspect.Scope239.viewfinderAspect, 1e-4f)

        // Every aspect keeps the recorded EXIF orientation: it's what makes the frame upright.
        for (aspect in VideoAspect.entries) {
            for (tag in 1..8) assertEquals("$aspect, tag $tag", tag, aspect.effectiveExifOrientation(tag))
            assertEquals(1, aspect.effectiveExifOrientation(0))
            assertEquals(1, aspect.effectiveExifOrientation(9))
        }

        // Output dimensions from standard 2048x1536 landscape & 1536x2048 portrait
        assertEquals(2048 to 1536, VideoAspect.FourThree.outputSize(2048, 1536))
        assertEquals(1536 to 2048, VideoAspect.FourThree.outputSize(1536, 2048))
        assertEquals(2048 to 1152, VideoAspect.SixteenNine.outputSize(2048, 1536))
        assertEquals(1152 to 2048, VideoAspect.SixteenNine.outputSize(1536, 2048))
        assertEquals(2048 to 1106, VideoAspect.Flat185.outputSize(2048, 1536))
        assertEquals(2048 to 856, VideoAspect.Scope239.outputSize(2048, 1536))
        // Held upright, a landscape-only clip is the full-width horizontal strip of the portrait frame.
        assertEquals(1536 to 830, VideoAspect.Flat185.outputSize(1536, 2048))
        assertEquals(1536 to 642, VideoAspect.Scope239.outputSize(1536, 2048))

        // Alignment step (e.g. hardware encoder requiring 16x16 alignment)
        val (w16, h16) = VideoAspect.Scope239.outputSize(2048, 1536, widthAlign = 16, heightAlign = 16)
        assertEquals(0, w16 % 16)
        assertEquals(0, h16 % 16)
        assertEquals(2048, w16)
        assertEquals(848, h16)
    }

    @Test
    fun uvCropBoundsCenterSymmetricallyWithoutDistortion() {
        val uv = VideoAspect.Scope239.uvCropBounds(2048, 1536, 2048, 856)
        assertEquals(0f, uv[0], 1e-5f)
        assertEquals(1f, uv[2], 1e-5f)
        assertEquals(856f / 1536f, uv[3] - uv[1], 1e-5f)
        assertEquals(uv[1], 1f - uv[3], 1e-5f)

        val portrait169 = VideoAspect.SixteenNine.uvCropBounds(1536, 2048, 1152, 2048)
        assertEquals(0f, portrait169[1], 1e-5f)
        assertEquals(1f, portrait169[3], 1e-5f)
        assertEquals(1152f / 1536f, portrait169[2] - portrait169[0], 1e-5f)
        assertEquals(portrait169[0], 1f - portrait169[2], 1e-5f)
    }

    @Test
    fun cineStillIsIncludedInCinemaGroupAndPrintsOnKodak2383InVideoMode() {
        val json = JSONObject(
            """
            {"profiles": [
              {"id": "cinestill_800t", "name": "CineStill 800T", "paper": false, "positive": false, "bw": false,
               "target_print": "kodak_portra_endura"},
              {"id": "cinestill_400d", "name": "CineStill 400D", "paper": false, "positive": false, "bw": false,
               "target_print": "kodak_portra_endura"},
              {"id": "kodak_portra_400", "name": "Kodak Portra 400", "paper": false, "positive": false, "bw": false,
               "target_print": "kodak_portra_endura"},
              {"id": "kodak_vision3_500t", "name": "Kodak Vision3 500T", "paper": false, "positive": false, "bw": false,
               "target_print": "kodak_2383"},
              {"id": "kodak_doublex", "name": "Kodak Double-X", "paper": false, "positive": false, "bw": true,
               "target_print": "kodak_2302"},
              {"id": "kodak_portra_endura", "name": "Kodak Portra Endura", "paper": true, "positive": false, "bw": false},
              {"id": "kodak_2383", "name": "Kodak 2383", "paper": true, "positive": false, "bw": false},
              {"id": "kodak_2302", "name": "Kodak 2302", "paper": true, "positive": false, "bw": true}
            ]}
            """.trimIndent(),
        )
        val catalog = NegsCatalog(json)

        // Still catalog prints CineStill on Endura; video mode overrides to Kodak 2383.
        assertEquals("kodak_portra_endura", catalog.paperFor("cinestill_800t"))
        assertEquals("kodak_2383", VideoStocks.paperForVideo("cinestill_800t", catalog))
        assertEquals("kodak_2383", VideoStocks.paperForVideo("cinestill_400d", catalog))
        // Non-CineStill stocks keep their catalog paper.
        assertEquals("kodak_portra_endura", VideoStocks.paperForVideo("kodak_portra_400", catalog))
        assertEquals("kodak_2383", VideoStocks.paperForVideo("kodak_vision3_500t", catalog))
        assertEquals("kodak_2302", VideoStocks.paperForVideo("kodak_doublex", catalog))

        val portra = stock("kodak_portra_400", "Kodak Portra 400", cine = false)
        val cs800 = stock("cinestill_800t", "CineStill 800T", cine = false)
        val v500 = stock("kodak_vision3_500t", "Kodak Vision3 500T", cine = true)
        val v250 = stock("kodak_vision3_250d", "Kodak Vision3 250D", cine = true)
        val eterna = stock("fujifilm_eterna_250d", "Fujifilm Eterna 250D", cine = true)
        val doubleX = stock("kodak_doublex", "Kodak Double-X", cine = true)

        assertTrue(VideoStocks.isCinemaStock(cs800))
        assertTrue(VideoStocks.isCinemaStock(v500))
        assertFalse(VideoStocks.isCinemaStock(portra))

        val ordered = VideoStocks.orderedCinemaFirst(listOf(portra, doubleX, cs800, eterna, v250, v500))
        assertEquals(
            listOf(
                "kodak_vision3_500t",
                "kodak_vision3_250d",
                "fujifilm_eterna_250d",
                "cinestill_800t",
                "kodak_doublex",
                "kodak_portra_400",
            ),
            ordered.map { it.id },
        )
    }

    @Test
    fun bitrateScalesWithResolutionAndFrameRateWithinBounds() {
        val bps24 = VideoStocks.bitrateFor(2048, 1536, 24)
        val bps30 = VideoStocks.bitrateFor(2048, 1536, 30)
        val bpsScope24 = VideoStocks.bitrateFor(2048, 856, 24)

        assertTrue("24fps 2048x1536 should be ~25 Mbps (got $bps24)", bps24 in 24_000_000..26_000_000)
        assertTrue("30fps 2048x1536 should be ~31.5 Mbps (got $bps30)", bps30 in 30_000_000..33_000_000)
        assertTrue("30fps bitrate should exceed 24fps", bps30 > bps24)
        assertTrue("2.39:1 crop should scale down bitrate", bpsScope24 in 13_000_000..15_000_000)
        assertEquals(8_000_000, VideoStocks.bitrateFor(640, 480, 24))
        assertEquals(80_000_000, VideoStocks.bitrateFor(4096, 3072, 60))
    }

    @Test
    fun videoFrameSizeKeepsFullDisabledUntilGatesPass() {
        assertTrue(VideoFrameSize.Standard.enabled)
        assertEquals(2048, VideoFrameSize.Standard.width)
        assertEquals(1536, VideoFrameSize.Standard.height)
        assertFalse(VideoFrameSize.Full.enabled)
    }
}
