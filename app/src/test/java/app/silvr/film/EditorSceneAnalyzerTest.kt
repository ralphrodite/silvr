package app.silvr.film

import app.silvr.capture.Roll
import app.silvr.capture.ShotInfo
import app.silvr.capture.ShotScene
import app.silvr.capture.readDngSceneMetadata
import app.silvr.gl.SceneToneStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class EditorSceneAnalyzerTest {
    @get:Rule val temp = TemporaryFolder()

    private fun sampleDng(): File {
        val url = javaClass.classLoader?.getResource("burst-sample/frame-0.dng")
        if (url != null) return File(url.toURI())
        return File("src/test/resources/burst-sample/frame-0.dng").also {
            assertTrue("Expected sample DNG at ${it.absolutePath}", it.exists())
        }
    }

    private fun testStock(id: String, name: String, bw: Boolean = false, reversal: Boolean = false, tungsten: Boolean = false) = FilmStock(
        id = id,
        name = name,
        printName = if (reversal) "Scanned" else "Endura",
        lutFile = "",
        lutSize = 33,
        lutColumns = 6,
        stopsAboveMidgray = 4f,
        cine = false,
        reversal = reversal,
        filmFormatMm = 35f,
        halation = Halation(floatArrayOf(0.05f, 0f, 0f), floatArrayOf(65f, 65f, 65f), 2, 0.5f, true, floatArrayOf(2f, 2f, 2f), floatArrayOf(9f, 9f, 9f), floatArrayOf(0.5f, 0.5f, 0.5f)),
        grain = Grain(0.2f, floatArrayOf(1f, 1f, 1f), floatArrayOf(0.9f, 0.9f, 0.9f), 0.5f),
        bw = bw,
        tungsten = tungsten,
    )

    @Test
    fun readsRealPocoDngMetadataAndProducesEditorAdvice() {
        val dng = sampleDng()
        val meta = readDngSceneMetadata(dng)
        assertNotNull("Expected DNG scene metadata from frame-0.dng", meta)
        assertEquals(5196, meta!!.exposure.iso)
        assertTrue("Expected positive exposureSec, got ${meta.exposure.exposureSec}", (meta.exposure.exposureSec ?: 0.0) > 0.0)
        assertTrue("Expected phone aperture around f/1.5..f/2.2, got ${meta.exposure.aperture}", (meta.exposure.aperture ?: 0f) in 1.2f..2.8f)
        assertNotNull("Expected calibrated Kelvin from ColorMatrix + AsShotNeutral", meta.ambientKelvin)
        assertTrue("Expected Kelvin in 2000..10000 K, got ${meta.ambientKelvin}", meta.ambientKelvin!! in 2000..10000)

        val roll = Roll(temp.newFolder("roll-dng"))
        val shot = roll.newShot(1_800_000_000_000L)
        dng.copyTo(shot.raw, overwrite = true)
        val info = ShotInfo(Recipe("kodak_portra_400"), takenAt = 1_800_000_000_000L, front = false)
        val tone = SceneToneStats(dynamicRangeEv = 6.2f, highlightFraction = 0.02f, shadowFraction = 0.35f, meanChroma = 0.16f)

        val analysis = EditorSceneAnalyzer.analyzeFromMetadataAndTone(shot, info, pixelTone = tone, detectedFaces = 0)
        assertNotNull(analysis)
        assertEquals(SceneAnalysisSource.RawExif, analysis!!.source)
        assertTrue(analysis.refinedWithPixels)
        assertEquals(meta.ambientKelvin, analysis.inputs.ambientKelvin)
        assertTrue("Expected low-light EV100 < 5 on ISO 5196 sample, got ${analysis.inputs.ev100}", analysis.inputs.ev100 < 5f)
        assertEquals(6.2f, analysis.inputs.dynamicRangeEv, 1e-5f)

        val stocks = listOf(
            testStock("cinestill_800t", "CineStill 800T", tungsten = true),
            testStock("kodak_portra_400", "Kodak Portra 400"),
            testStock("ilford_delta_3200", "Ilford Delta 3200", bw = true),
            testStock("kodak_ektachrome_100", "Kodak Ektachrome 100", reversal = true),
        )
        val advice = SceneStockAdvisor.evaluate(stocks, stocks[1], analysis.inputs, preferBaked = false)
        assertNotNull(advice)
        assertEquals(3, advice!!.picks.size)
    }

    @Test
    fun usesSavedCaptureSceneWhenToneMeasuredAndMergesPixelsWhenNot() {
        val roll = Roll(temp.newFolder("roll-saved"))
        val shot = roll.newShot(1_800_000_000_000L)
        val measured = ShotScene(
            ev100 = 11.4f,
            ambientKelvin = 5400,
            offPlanckianTint = 0.02f,
            kelvinJitter = 70f,
            faceCount = 1,
            focusDiopters = 1.1f,
            dynamicRangeEv = 4.8f,
            highlightFraction = 0.01f,
            shadowFraction = 0.08f,
            meanChroma = 0.19f,
            wbLocked = false,
            toneMeasured = true,
        )
        val measuredInfo = ShotInfo(Recipe("kodak_portra_400"), takenAt = 1_800_000_000_000L, front = false, scene = measured)
        val direct = EditorSceneAnalyzer.analyzeFromMetadataAndTone(
            shot,
            measuredInfo,
            pixelTone = SceneToneStats(dynamicRangeEv = 9.0f),
            detectedFaces = 3,
        )!!
        assertEquals(SceneAnalysisSource.Capture, direct.source)
        assertTrue(direct.refinedWithPixels)
        assertEquals(4.8f, direct.inputs.dynamicRangeEv, 1e-5f)
        assertEquals(1, direct.inputs.faceCount)

        // When capture telemetry lacked GL tone readback (toneMeasured = false), merge pixel tone while keeping capture EV/Kelvin/faces.
        val partialInfo = measuredInfo.copy(scene = measured.copy(toneMeasured = false, dynamicRangeEv = 4.2f))
        val merged = EditorSceneAnalyzer.analyzeFromMetadataAndTone(
            shot,
            partialInfo,
            pixelTone = SceneToneStats(dynamicRangeEv = 7.4f, highlightFraction = 0.04f, shadowFraction = 0.28f, meanChroma = 0.25f),
            detectedFaces = 3,
        )!!
        assertEquals(SceneAnalysisSource.Capture, merged.source)
        assertTrue(merged.refinedWithPixels)
        assertEquals(11.4f, merged.inputs.ev100, 1e-5f)
        assertEquals(5400, merged.inputs.ambientKelvin)
        assertEquals(1, merged.inputs.faceCount)
        assertEquals(7.4f, merged.inputs.dynamicRangeEv, 1e-5f)
        assertEquals(0.04f, merged.inputs.highlightFraction, 1e-5f)
    }

    @Test
    fun returnsNullWithoutMetadataOrPixelsAndEstimatesFromPixelsOnlyForJpegShot() {
        val roll = Roll(temp.newFolder("roll-empty"))
        val shot = roll.newShot(1_800_000_000_000L)
        val info = ShotInfo(Recipe("kodak_gold_200"), takenAt = 1_800_000_000_000L, front = false)

        assertNull(EditorSceneAnalyzer.analyzeFromMetadataAndTone(shot, info, pixelTone = null))

        val pixelOnly = EditorSceneAnalyzer.analyzeFromMetadataAndTone(
            shot,
            info,
            pixelTone = SceneToneStats(dynamicRangeEv = 7.1f, highlightFraction = 0.03f, shadowFraction = 0.22f, meanChroma = 0.29f),
            detectedFaces = 2,
        )
        assertNotNull(pixelOnly)
        assertEquals(SceneAnalysisSource.JpegExif, pixelOnly!!.source)
        assertTrue(pixelOnly.refinedWithPixels)
        assertEquals(2, pixelOnly.inputs.faceCount)
        assertEquals(7.1f, pixelOnly.inputs.dynamicRangeEv, 1e-5f)

        // Saved partial telemetry without pixels marks refinedWithPixels = false.
        val unrefined = EditorSceneAnalyzer.analyzeFromMetadataAndTone(
            shot,
            info.copy(scene = ShotScene(ev100 = 8.0f, toneMeasured = false)),
            pixelTone = null,
        )
        assertNotNull(unrefined)
        assertFalse(unrefined!!.refinedWithPixels)
    }
}
