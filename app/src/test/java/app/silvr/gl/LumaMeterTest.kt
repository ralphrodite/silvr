package app.silvr.gl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LumaMeterTest {

    @Test
    fun modesCycleInOrderWithExpectedFlags() {
        assertEquals(LumaMeterMode.Graph, LumaMeterMode.Off.next())
        assertEquals(LumaMeterMode.GraphAndZebra, LumaMeterMode.Graph.next())
        assertEquals(LumaMeterMode.Off, LumaMeterMode.GraphAndZebra.next())

        assertFalse(LumaMeterMode.Off.showGraph)
        assertTrue(LumaMeterMode.Graph.showGraph)
        assertFalse(LumaMeterMode.Graph.showZebra)
        assertTrue(LumaMeterMode.GraphAndZebra.showZebra)
    }

    @Test
    fun analyzesMidGreyWithoutClipAlertAndClippedHighlightsWithAlert() {
        val midGreyRgba = ByteArray(100 * 4) { idx ->
            if (idx % 4 == 3) 255.toByte() else 128.toByte()
        }
        val midStats = LumaAnalyzer.analyzeRgbaBytes(midGreyRgba, 100)
        assertEquals(LumaAnalyzer.BIN_COUNT, midStats.bins.size)
        assertEquals(0f, midStats.clippedFraction, 1e-6f)
        assertFalse(midStats.clippingAlert)
        val expectedMidBin = ((128 * LumaAnalyzer.BIN_COUNT) / 256)
        assertEquals(1f, midStats.bins[expectedMidBin], 1e-6f)

        val nearWhitePixels = IntArray(100) { 0xFFF8F8F8.toInt() }
        val nearWhiteStats = LumaAnalyzer.analyzeArgbPixels(nearWhitePixels)
        assertEquals(1f, nearWhiteStats.bins.last(), 1e-6f)

        val whitePixels = IntArray(100) { 0xFFFFFFFF.toInt() }
        val whiteStats = LumaAnalyzer.analyzeArgbPixels(whitePixels)
        assertEquals(1f, whiteStats.clippedFraction, 1e-6f)
        assertTrue(whiteStats.clippingAlert)
        assertEquals(1f, whiteStats.bins.last(), 1e-6f)
    }

    @Test
    fun triggersClipAlertAboveThresholdAndHandlesInvalidInput() {
        val empty = LumaAnalyzer.analyzeRgbaBytes(ByteArray(0), 0)
        assertEquals(LumaAnalyzer.BIN_COUNT, empty.bins.size)
        assertFalse(empty.clippingAlert)

        // 1% clipped (1 of 100) stays below 1.5% threshold
        val lowClip = IntArray(100) { i -> if (i == 0) 0xFFFFFFFF.toInt() else 0xFF404040.toInt() }
        val lowStats = LumaAnalyzer.analyzeArgbPixels(lowClip)
        assertEquals(0.01f, lowStats.clippedFraction, 1e-5f)
        assertFalse(lowStats.clippingAlert)

        // 2% clipped (2 of 100) triggers alert
        val highClip = IntArray(100) { i -> if (i < 2) 0xFFFFFFFF.toInt() else 0xFF404040.toInt() }
        val highStats = LumaAnalyzer.analyzeArgbPixels(highClip)
        assertEquals(0.02f, highStats.clippedFraction, 1e-5f)
        assertTrue(highStats.clippingAlert)
    }

    @Test
    fun sceneAnalysisSeparatesFlatNeutralFromHighContrastVivid() {
        val neutralGrey = ByteArray(64 * 4) { idx ->
            if (idx % 4 == 3) 255.toByte() else 128.toByte()
        }
        val flat = LumaAnalyzer.analyzeSceneRgbaBytes(neutralGrey, 64)
        assertEquals(0f, flat.dynamicRangeEv, 0.1f)
        assertEquals(0f, flat.meanChroma, 0.01f)
        assertEquals(0f, flat.highlightFraction, 1e-5f)

        val split = ByteArray(100 * 4)
        for (i in 0 until 100) {
            val base = i * 4
            if (i < 35) {
                split[base] = 10; split[base + 1] = 10; split[base + 2] = 10
            } else if (i < 90) {
                split[base] = 220.toByte(); split[base + 1] = 40; split[base + 2] = 20
            } else {
                split[base] = 252.toByte(); split[base + 1] = 252.toByte(); split[base + 2] = 252.toByte()
            }
            split[base + 3] = 255.toByte()
        }
        val highDr = LumaAnalyzer.analyzeSceneRgbaBytes(split, 100)
        assertTrue("Expected wide DR >= 6 EV, got ${highDr.dynamicRangeEv}", highDr.dynamicRangeEv >= 6f)
        assertEquals(0.10f, highDr.highlightFraction, 1e-5f)
        assertEquals(0.35f, highDr.shadowFraction, 1e-5f)
        assertTrue("Expected vivid chroma > 0.35, got ${highDr.meanChroma}", highDr.meanChroma > 0.35f)
    }

    @Test
    fun analyzeSceneArgbPixelsMatchesAnalyzeSceneRgbaBytes() {
        assertEquals(SceneToneStats(), LumaAnalyzer.analyzeSceneArgbPixels(IntArray(0)))

        val argb = IntArray(100) { i ->
            when {
                i < 35 -> 0xFF0A0A0A.toInt()
                i < 90 -> 0xFFDC2814.toInt()
                else -> 0xFFFCFCFC.toInt()
            }
        }
        val rgba = ByteArray(100 * 4)
        for (i in argb.indices) {
            val p = argb[i]
            val base = i * 4
            rgba[base] = ((p ushr 16) and 0xFF).toByte()
            rgba[base + 1] = ((p ushr 8) and 0xFF).toByte()
            rgba[base + 2] = (p and 0xFF).toByte()
            rgba[base + 3] = 0xFF.toByte()
        }
        val fromArgb = LumaAnalyzer.analyzeSceneArgbPixels(argb)
        val fromRgba = LumaAnalyzer.analyzeSceneRgbaBytes(rgba, 100)
        assertEquals(fromRgba.dynamicRangeEv, fromArgb.dynamicRangeEv, 1e-5f)
        assertEquals(fromRgba.highlightFraction, fromArgb.highlightFraction, 1e-6f)
        assertEquals(fromRgba.shadowFraction, fromArgb.shadowFraction, 1e-6f)
        assertEquals(fromRgba.meanChroma, fromArgb.meanChroma, 1e-6f)
    }
}
