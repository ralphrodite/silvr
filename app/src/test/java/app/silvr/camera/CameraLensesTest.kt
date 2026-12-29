package app.silvr.camera

import app.silvr.capture.ShotInfo
import app.silvr.film.Recipe
import app.silvr.ui.activeZoomStopIndex
import app.silvr.ui.quickZoomStops
import app.silvr.ui.zoomStopLabels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraLensesTest {

    @Test
    fun pixel10ProLogicalMultiCameraWithMultiResRawDiscoversAllThreeRawLensesAndTeleStops() {
        val probes = listOf(
            // Logical back camera "0" (only back camera listed in cameraIdList on Pixel)
            CameraProbeInfo(
                id = "0",
                directlyOpenable = true,
                isLogical = true,
                physicalIds = setOf("2", "3", "4"),
                multiResRawPhysicalIds = setOf("2", "3", "4"),
                focalLengthMm = 6.9f,
                sensorWidthMm = 10.2f,
                sensorHeightMm = 7.7f,
                supportsRaw = true,
                minZoom = 0.5f,
                maxZoom = 30f,
                maxRawPixels = 4080L * 3072L,
            ),
            // Hidden physical "2": Ultra-wide (~12.6 mm equiv → 0.5×)
            CameraProbeInfo(
                id = "2",
                directlyOpenable = false,
                focalLengthMm = 2.0f,
                sensorWidthMm = 5.6f,
                sensorHeightMm = 4.2f,
                supportsRaw = true,
                minZoom = 1f,
                maxZoom = 4f,
                maxRawPixels = 4080L * 3072L,
            ),
            // Hidden physical "3": Main wide (~23.4 mm equiv → 1×)
            CameraProbeInfo(
                id = "3",
                directlyOpenable = false,
                focalLengthMm = 6.9f,
                sensorWidthMm = 10.2f,
                sensorHeightMm = 7.7f,
                supportsRaw = true,
                minZoom = 1f,
                maxZoom = 8f,
                maxRawPixels = 4080L * 3072L,
            ),
            // Hidden physical "4": 5× periscope telephoto (~115 mm equiv → 5×)
            CameraProbeInfo(
                id = "4",
                directlyOpenable = false,
                focalLengthMm = 18.0f,
                sensorWidthMm = 5.4f,
                sensorHeightMm = 4.05f,
                supportsRaw = true,
                minZoom = 1f,
                maxZoom = 6f,
                maxRawPixels = 4032L * 3024L,
            ),
        )

        val topo = CameraLenses.discoverBackCameraTopology(probes)
        assertNotNull(topo)
        topo!!

        assertEquals("0", topo.primaryCameraId)
        assertEquals("0", topo.logicalCameraId)
        assertTrue(topo.supportsMultiResRaw)
        assertEquals(0.5f, topo.minZoom, 0.01f)
        assertEquals(30f, topo.maxZoom, 0.01f)

        assertEquals(listOf(0.5f, 1f, 5f), topo.lenses.map { it.opticalZoom })
        assertTrue(topo.lenses.all { it.supportsRaw })
        assertTrue(topo.lenses.all { it.coveredByMultiResRaw })

        val uw = topo.lenses[0]
        val main = topo.lenses[1]
        val tele = topo.lenses[2]
        assertEquals("0", uw.openCameraId)
        assertEquals("2", uw.physicalId)
        assertEquals("0", main.openCameraId)
        assertNull("1× main keeps logical direct bind when logical supports RAW", main.physicalId)
        assertTrue(main.isMain)
        assertEquals("0", tele.openCameraId)
        assertEquals("4", tele.physicalId)

        // All physical IDs map cleanly to optical magnification for live ACTIVE_PHYSICAL_ID lookups.
        assertEquals(0.5f, topo.opticalZoomByCameraId["2"]!!, 0.01f)
        assertEquals(1f, topo.opticalZoomByCameraId["3"]!!, 0.01f)
        assertEquals(5f, topo.opticalZoomByCameraId["4"]!!, 0.01f)

        // Zoom stops expose 0.5×, 1×, 2×, 5×, and 10× (all within 5-pill budget).
        val stops = CameraLenses.buildZoomStops(topo.lenses, topo.minZoom, topo.maxZoom)
        assertEquals(listOf(0.5f, 1f, 2f, 5f, 10f), stops)
        assertEquals(listOf(".5", "1", "2", "5×", "10"), zoomStopLabels(stops, 5f))
        assertEquals(listOf(".5", "1", "2", "5", "10×"), zoomStopLabels(stops, 10f))

        // Sensor-local digital zoom: zero crop on optical 0.5× / 1× / 5×, clean 2× crop at 10× on 5× tele.
        assertEquals(1f, CameraLenses.computeDigitalZoom(0.5f, uw.opticalZoom), 0.001f)
        assertEquals(1f, CameraLenses.computeDigitalZoom(1f, main.opticalZoom), 0.001f)
        assertEquals(2f, CameraLenses.computeDigitalZoom(2f, main.opticalZoom), 0.001f)
        assertEquals(1f, CameraLenses.computeDigitalZoom(5f, tele.opticalZoom), 0.001f)
        assertEquals(2f, CameraLenses.computeDigitalZoom(10f, tele.opticalZoom), 0.001f)
    }

    @Test
    fun logicalCameraWithoutLogicalRawStillBindsMainPhysicalSubCameraForRaw() {
        val probes = listOf(
            CameraProbeInfo(
                id = "0",
                directlyOpenable = true,
                isLogical = true,
                physicalIds = setOf("2", "3"),
                supportsRaw = false, // Logical wrapper lacks RAW; physical sub-cameras advertise RAW
                minZoom = 1f,
                maxZoom = 20f,
            ),
            CameraProbeInfo(
                id = "2",
                directlyOpenable = false,
                focalLengthMm = 6.5f,
                sensorWidthMm = 9.6f,
                sensorHeightMm = 7.2f,
                supportsRaw = true,
                maxZoom = 8f,
                maxRawPixels = 4000L * 3000L,
            ),
            CameraProbeInfo(
                id = "3",
                directlyOpenable = false,
                focalLengthMm = 19.5f,
                sensorWidthMm = 5.76f,
                sensorHeightMm = 4.32f,
                supportsRaw = true,
                maxZoom = 4f,
                maxRawPixels = 4000L * 3000L,
            ),
        )

        val topo = CameraLenses.discoverBackCameraTopology(probes)!!
        assertFalse(topo.supportsMultiResRaw)
        assertEquals(listOf(1f, 5f), topo.lenses.map { it.opticalZoom })
        assertEquals("2", topo.lenses[0].physicalId)
        assertTrue(topo.lenses[0].supportsRaw)
        assertEquals("3", topo.lenses[1].physicalId)
        assertTrue(topo.lenses[1].supportsRaw)
    }

    @Test
    fun galaxyUltraFourLensArrayProducesCompactFiveStopBarAndPrefersDirectOpen() {
        val probes = listOf(
            CameraProbeInfo(
                id = "0",
                directlyOpenable = true,
                isLogical = true,
                physicalIds = setOf("2", "3", "4", "5"),
                supportsRaw = true,
                minZoom = 0.6f,
                maxZoom = 100f,
                maxRawPixels = 4000L * 3000L,
            ),
            CameraProbeInfo(
                id = "2",
                directlyOpenable = true, // Standalone UW exposed directly
                focalLengthMm = 2.2f,
                sensorWidthMm = 5.6f,
                sensorHeightMm = 4.2f,
                supportsRaw = true,
                maxZoom = 4f,
                maxRawPixels = 4000L * 3000L,
            ),
            CameraProbeInfo(
                id = "3",
                directlyOpenable = false, // Hidden Main behind logical
                focalLengthMm = 6.3f,
                sensorWidthMm = 9.6f,
                sensorHeightMm = 7.2f,
                supportsRaw = true,
                maxZoom = 10f,
                maxRawPixels = 4000L * 3000L,
            ),
            CameraProbeInfo(
                id = "4",
                directlyOpenable = true, // Standalone 3× tele
                focalLengthMm = 7.9f,
                sensorWidthMm = 4.0f,
                sensorHeightMm = 3.0f,
                supportsRaw = true,
                maxZoom = 10f,
                maxRawPixels = 3648L * 2736L,
            ),
            CameraProbeInfo(
                id = "5",
                directlyOpenable = true, // Standalone 5× periscope
                focalLengthMm = 18.6f,
                sensorWidthMm = 5.6f,
                sensorHeightMm = 4.2f,
                supportsRaw = true,
                maxZoom = 20f,
                maxRawPixels = 4000L * 3000L,
            ),
        )

        val topo = CameraLenses.discoverBackCameraTopology(probes)!!
        assertEquals(listOf(0.6f, 1f, 3f, 5f), topo.lenses.map { it.opticalZoom })
        // Standalone UW, 3×, and 5× open directly without needing setPhysicalCameraId.
        assertEquals("2", topo.lenses[0].openCameraId)
        assertNull(topo.lenses[0].physicalId)
        assertEquals("4", topo.lenses[2].openCameraId)
        assertNull(topo.lenses[2].physicalId)
        assertEquals("5", topo.lenses[3].openCameraId)
        assertNull(topo.lenses[3].physicalId)

        // Five-stop bar keeps all 4 real optical lenses + 10× (2× crop on 5× periscope).
        val stops = CameraLenses.buildZoomStops(topo.lenses, topo.minZoom, topo.maxZoom)
        assertEquals(listOf(0.6f, 1f, 3f, 5f, 10f), stops)
    }

    @Test
    fun discreteOemLayoutFiltersOutTwoMpMacroAndMonochromeSensors() {
        val probes = listOf(
            // Main 1× (first in cameraIdList)
            CameraProbeInfo(
                id = "0",
                directlyOpenable = true,
                focalLengthMm = 5.4f,
                sensorWidthMm = 7.8f,
                sensorHeightMm = 5.85f,
                supportsRaw = true,
                maxZoom = 8f,
                maxRawPixels = 4096L * 3072L,
            ),
            // Standalone UW (0.6×)
            CameraProbeInfo(
                id = "2",
                directlyOpenable = true,
                focalLengthMm = 2.0f,
                sensorWidthMm = 4.8f,
                sensorHeightMm = 3.6f,
                supportsRaw = false,
                maxZoom = 2f,
                maxJpegPixels = 3264L * 2448L, // 8 MP — real lens
            ),
            // Standalone 3× tele
            CameraProbeInfo(
                id = "3",
                directlyOpenable = true,
                focalLengthMm = 10.0f,
                sensorWidthMm = 4.8f,
                sensorHeightMm = 3.6f,
                supportsRaw = true,
                maxZoom = 5f,
                maxRawPixels = 4000L * 3000L,
            ),
            // Junk 2 MP macro sensor
            CameraProbeInfo(
                id = "4",
                directlyOpenable = true,
                focalLengthMm = 2.1f,
                sensorWidthMm = 2.8f,
                sensorHeightMm = 2.1f,
                supportsRaw = false,
                maxJpegPixels = 1600L * 1200L, // 1.92 MP < 3 MP
            ),
            // Monochrome auxiliary sensor
            CameraProbeInfo(
                id = "5",
                directlyOpenable = true,
                focalLengthMm = 5.4f,
                sensorWidthMm = 7.8f,
                sensorHeightMm = 5.85f,
                isMonochrome = true,
                maxJpegPixels = 4000L * 3000L,
            ),
        )

        val topo = CameraLenses.discoverBackCameraTopology(probes)!!
        assertEquals(listOf(0.6f, 1f, 3f), topo.lenses.map { it.opticalZoom })
        assertEquals(0.6f, topo.minZoom, 0.01f)
        assertEquals(15f, topo.maxZoom, 0.01f) // 3× optical * 5× digital
        assertEquals(listOf(0.6f, 1f, 2f, 3f, 6f), CameraLenses.buildZoomStops(topo.lenses, topo.minZoom, topo.maxZoom))
    }

    @Test
    fun thirtyFiveMmMainLensSmartphoneIdentifiesMainViaLogicalMinZoom() {
        // Nubia-style 18mm UW + 35mm Main + 85mm Tele behind logical 0.5×..30×
        val probes = listOf(
            CameraProbeInfo(
                id = "0",
                directlyOpenable = true,
                isLogical = true,
                physicalIds = setOf("2", "3", "4"),
                supportsRaw = true,
                minZoom = 0.5f,
                maxZoom = 30f,
            ),
            CameraProbeInfo(
                id = "2",
                directlyOpenable = false,
                focalLengthMm = 2.9f,
                sensorWidthMm = 5.6f,
                sensorHeightMm = 4.2f, // ~17.9 mm equiv
                supportsRaw = true,
                maxRawPixels = 4000L * 3000L,
            ),
            CameraProbeInfo(
                id = "3",
                directlyOpenable = false,
                focalLengthMm = 8.1f,
                sensorWidthMm = 8.0f,
                sensorHeightMm = 6.0f, // ~35.0 mm equiv
                supportsRaw = true,
                maxRawPixels = 4000L * 3000L,
            ),
            CameraProbeInfo(
                id = "4",
                directlyOpenable = false,
                focalLengthMm = 14.0f,
                sensorWidthMm = 5.6f,
                sensorHeightMm = 4.2f, // ~86.5 mm equiv (~2.5× relative to 35mm)
                supportsRaw = true,
                maxRawPixels = 4000L * 3000L,
            ),
        )

        val topo = CameraLenses.discoverBackCameraTopology(probes)!!
        val main = topo.lenses.first { it.isMain }
        assertEquals(35f, main.equiv35mm, 1f)
        assertEquals(0.5f, topo.lenses.first().opticalZoom, 0.05f)
        assertEquals(2.5f, topo.lenses.last().opticalZoom, 0.1f)
    }

    @Test
    fun twoLensPhoneWithoutTelephotoKeepsCleanThreeStopBar() {
        val probes = listOf(
            CameraProbeInfo(
                id = "0",
                directlyOpenable = true,
                isLogical = true,
                physicalIds = setOf("2", "3"),
                supportsRaw = true,
                minZoom = 0.6f,
                maxZoom = 10f,
            ),
            CameraProbeInfo(
                id = "2",
                directlyOpenable = false,
                focalLengthMm = 2.0f,
                sensorWidthMm = 4.8f,
                sensorHeightMm = 3.6f,
                supportsRaw = false,
                maxJpegPixels = 3264L * 2448L,
            ),
            CameraProbeInfo(
                id = "3",
                directlyOpenable = false,
                focalLengthMm = 5.4f,
                sensorWidthMm = 7.8f,
                sensorHeightMm = 5.85f,
                supportsRaw = true,
                maxRawPixels = 4096L * 3072L,
            ),
        )

        val topo = CameraLenses.discoverBackCameraTopology(probes)!!
        assertEquals(listOf(0.6f, 1f), topo.lenses.map { it.opticalZoom })
        assertEquals(listOf(0.6f, 1f, 2f), CameraLenses.buildZoomStops(topo.lenses, topo.minZoom, topo.maxZoom))
    }

    @Test
    fun lensSelectionAppliesHysteresisOnPinchAndSwitchesImmediatelyOnTap() {
        val uw = CameraLens("0", "2", opticalZoom = 0.5f, equiv35mm = 13f, supportsRaw = true, maxDigitalZoom = 4f)
        val main = CameraLens("0", null, opticalZoom = 1f, equiv35mm = 25f, supportsRaw = true, maxDigitalZoom = 8f, isMain = true)
        val tele = CameraLens("0", "4", opticalZoom = 5f, equiv35mm = 118f, supportsRaw = true, maxDigitalZoom = 6f)
        val lenses = listOf(uw, main, tele)

        // Immediate discrete taps always land on the exact physical lens.
        assertEquals(uw, CameraLenses.selectLensForZoom(lenses, 0.5f, currentLens = main, useHysteresis = false))
        assertEquals(main, CameraLenses.selectLensForZoom(lenses, 1f, currentLens = tele, useHysteresis = false))
        assertEquals(main, CameraLenses.selectLensForZoom(lenses, 2f, currentLens = tele, useHysteresis = false))
        assertEquals(tele, CameraLenses.selectLensForZoom(lenses, 5f, currentLens = main, useHysteresis = false))
        assertEquals(tele, CameraLenses.selectLensForZoom(lenses, 10f, currentLens = main, useHysteresis = false))

        // Continuous pinch hysteresis prevents rapid thrashing around the 5× boundary.
        assertEquals(main, CameraLenses.selectLensForZoom(lenses, 4.8f, currentLens = main, useHysteresis = true))
        assertEquals(tele, CameraLenses.selectLensForZoom(lenses, 4.95f, currentLens = main, useHysteresis = true))
        assertEquals(tele, CameraLenses.selectLensForZoom(lenses, 4.65f, currentLens = tele, useHysteresis = true))
        assertEquals(main, CameraLenses.selectLensForZoom(lenses, 4.4f, currentLens = tele, useHysteresis = true))

        // Continuous pinch hysteresis around 0.5× ↔ 1× boundary.
        assertEquals(main, CameraLenses.selectLensForZoom(lenses, 0.93f, currentLens = main, useHysteresis = true))
        assertEquals(uw, CameraLenses.selectLensForZoom(lenses, 0.85f, currentLens = main, useHysteresis = true))
        assertEquals(uw, CameraLenses.selectLensForZoom(lenses, 0.95f, currentLens = uw, useHysteresis = true))
        assertEquals(main, CameraLenses.selectLensForZoom(lenses, 1.0f, currentLens = uw, useHysteresis = true))
    }

    @Test
    fun rangeBasedQuickZoomStopsIncludeTelephotoStopsOnHighZoomFlagships() {
        assertEquals(listOf(0.5f, 1f, 2f, 5f, 10f), quickZoomStops(0.5f, 30f))
        assertEquals(listOf(1f, 2f, 5f, 10f), quickZoomStops(1f, 20f))
        assertEquals(listOf(0.6f, 1f, 2f), quickZoomStops(0.6f, 6f))
        assertEquals(listOf(1f, 2f), quickZoomStops(1f, 2f))
        assertEquals(listOf(1f), quickZoomStops(1f, 1f))

        // Log-ratio active index tracks exponential stops naturally.
        val stops = listOf(0.5f, 1f, 2f, 5f, 10f)
        assertEquals(0, activeZoomStopIndex(0.5f, stops))
        assertEquals(1, activeZoomStopIndex(0.75f, stops))
        assertEquals(2, activeZoomStopIndex(3.0f, stops))
        assertEquals(3, activeZoomStopIndex(5.0f, stops))
        assertEquals(3, activeZoomStopIndex(7.0f, stops))
        assertEquals(4, activeZoomStopIndex(10.0f, stops))
    }

    @Test
    fun shotInfoOpticalZoomSerializesAndFormatsOpticsAccurately() {
        val tele5x = ShotInfo(
            recipe = Recipe(film = "kodak_portra_400", zoom = 1f),
            takenAt = 1_700_000_000_000L,
            front = false,
            opticalZoom = 5f,
        )
        val decoded = ShotInfo.fromJson(tele5x.toJson())
        assertEquals(5f, decoded.opticalZoom, 0.001f)
        assertEquals(1f, decoded.recipe.zoom, 0.001f)

        // Legacy shot.json without "opticalZoom" defaults safely to 1f.
        val legacyJson = tele5x.toJson().apply { remove("opticalZoom") }
        assertEquals(1f, ShotInfo.fromJson(legacyJson).opticalZoom, 0.001f)

        assertEquals("Front", CameraLenses.formatOpticsSummary(front = true, opticalZoom = 1f, digitalZoom = 1f))
        assertEquals("0.5× ultra-wide", CameraLenses.formatOpticsSummary(front = false, opticalZoom = 0.5f, digitalZoom = 1f))
        assertEquals("Main 1×", CameraLenses.formatOpticsSummary(front = false, opticalZoom = 1f, digitalZoom = 1f))
        assertEquals("2× tele", CameraLenses.formatOpticsSummary(front = false, opticalZoom = 1f, digitalZoom = 2f))
        assertEquals("5× tele", CameraLenses.formatOpticsSummary(front = false, opticalZoom = 5f, digitalZoom = 1f))
        assertEquals("10× tele", CameraLenses.formatOpticsSummary(front = false, opticalZoom = 5f, digitalZoom = 2f))
    }

    @Test
    fun multiResRawGuardRejectsDownscaledMultiResStreamsToPreserveFullPhysicalRawResolution() {
        val downscaled97Mp = 3600L * 2700L // 9.72 MP (< 90% of 12.2–12.5 MP native physical RAW)
        val fullMain125Mp = 4080L * 3072L
        val fullAux122Mp = 4032L * 3024L

        fun probesWithMultiResPixels(mrMap: Map<String, Long>) = listOf(
            CameraProbeInfo(
                id = "0",
                directlyOpenable = true,
                isLogical = true,
                physicalIds = setOf("2", "3", "4"),
                multiResRawPhysicalIds = mrMap.keys,
                multiResRawPixelsByPhysicalId = mrMap,
                focalLengthMm = 6.9f,
                sensorWidthMm = 10.2f,
                sensorHeightMm = 7.7f,
                supportsRaw = true,
                minZoom = 0.5f,
                maxZoom = 30f,
                maxRawPixels = fullMain125Mp,
            ),
            CameraProbeInfo(
                id = "2",
                directlyOpenable = false,
                focalLengthMm = 2.0f,
                sensorWidthMm = 5.6f,
                sensorHeightMm = 4.2f,
                supportsRaw = true,
                maxZoom = 4f,
                maxRawPixels = fullAux122Mp,
            ),
            CameraProbeInfo(
                id = "3",
                directlyOpenable = false,
                focalLengthMm = 6.9f,
                sensorWidthMm = 10.2f,
                sensorHeightMm = 7.7f,
                supportsRaw = true,
                maxZoom = 8f,
                maxRawPixels = fullMain125Mp,
            ),
            CameraProbeInfo(
                id = "4",
                directlyOpenable = false,
                focalLengthMm = 18.0f,
                sensorWidthMm = 5.4f,
                sensorHeightMm = 4.05f,
                supportsRaw = true,
                maxZoom = 6f,
                maxRawPixels = fullAux122Mp,
            ),
        )

        // All 3 downscaled to 9.7 MP -> declines MultiResolutionImageReader so full-res physical RAW is bound.
        val downscaledTopo = CameraLenses.discoverBackCameraTopology(
            probesWithMultiResPixels(mapOf("2" to downscaled97Mp, "3" to downscaled97Mp, "4" to downscaled97Mp)),
        )!!
        assertFalse(downscaledTopo.supportsMultiResRaw)
        assertTrue(downscaledTopo.lenses.none { it.coveredByMultiResRaw })
        assertTrue(downscaledTopo.lenses.all { it.supportsRaw })

        // Full-res multi-res RAW -> keeps seamless Tier 1 MultiResolutionImageReader active.
        val fullResTopo = CameraLenses.discoverBackCameraTopology(
            probesWithMultiResPixels(mapOf("2" to fullAux122Mp, "3" to fullMain125Mp, "4" to fullAux122Mp)),
        )!!
        assertTrue(fullResTopo.supportsMultiResRaw)
        assertTrue(fullResTopo.lenses.all { it.coveredByMultiResRaw })

        // Mixed: UW + main full-res, 5× tele downscaled -> keeps Tier 1 for UW/main, rebinds full-res physical RAW for 5×.
        val mixedTopo = CameraLenses.discoverBackCameraTopology(
            probesWithMultiResPixels(mapOf("2" to fullAux122Mp, "3" to fullMain125Mp, "4" to downscaled97Mp)),
        )!!
        assertTrue(mixedTopo.supportsMultiResRaw)
        assertTrue(mixedTopo.lenses[0].coveredByMultiResRaw) // 0.5× UW
        assertTrue(mixedTopo.lenses[1].coveredByMultiResRaw) // 1× main
        assertFalse(mixedTopo.lenses[2].coveredByMultiResRaw) // 5× tele falls back to full-res physical bind
    }
}
