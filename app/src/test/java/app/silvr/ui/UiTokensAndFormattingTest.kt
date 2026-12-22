package app.silvr.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import app.silvr.camera.CameraUi
import app.silvr.camera.FlashMode
import app.silvr.camera.TimerMode
import app.silvr.film.FilmFormat
import app.silvr.film.WhiteBalance
import app.silvr.gl.LumaMeterMode
import app.silvr.settings.Aspect
import app.silvr.settings.SilvrSettings
import app.silvr.ui.expressive.SilvrShutterState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** Film colours, optical geometry bounds, and the readouts' formatters, checked offline. */
class UiTokensAndFormattingTest {

    @Test
    fun calibratedWarmAccentsAvoidCoolPastelPinkShift() {
        val warmStocks = listOf(
            "cinestill_800t",
            "kodak_ektar_100",
            "kodak_portra_400",
            "kodak_portra_160",
            "kodak_kodachrome_25",
            "agfa_agfachrome_50",
            "harman_phoenix_200",
        )
        for (id in warmStocks) {
            val accent = FilmPalette.forId(id).accent
            assertTrue(
                "$id accent green (${accent.green}) must remain >= blue (${accent.blue}) to avoid blue-pink pastel cast",
                accent.green >= accent.blue,
            )
            assertTrue(
                "$id contrast on obsidian must remain >= 4.5",
                FilmPalette.contrast(accent, FilmPalette.ObsidianCanvas) >= 4.5f,
            )
        }
    }

    @Test
    fun viewfinderFitsInsideItsWindowAtEveryAspect() {
        val area = androidx.compose.ui.geometry.Rect(48f, 200f, 1032f, 1600f)
        val inset = 12f
        for (aspect in listOf(3f / 4f, 2f / 3f, 4f / 5f, 1f, 9f / 16f)) {
            val r = fitViewfinder(area, aspect, inset)
            assertTrue("inside the window's inset ($r)", r.left >= area.left + inset - 0.5f && r.right <= area.right - inset + 0.5f)
            assertTrue("inside the window's inset ($r)", r.top >= area.top + inset - 0.5f && r.bottom <= area.bottom - inset + 0.5f)
            assertEquals("keeps the aspect", aspect, r.width / r.height, 0.001f)
            val fillsWidth = abs(r.width - (area.width - 2 * inset)) < 0.5f
            val fillsHeight = abs(r.height - (area.height - 2 * inset)) < 0.5f
            assertTrue("as large as fits ($r)", fillsWidth || fillsHeight)
            assertEquals("centred", area.center.x, r.center.x, 0.5f)
        }
        val empty = fitViewfinder(androidx.compose.ui.geometry.Rect(0f, 0f, 10f, 10f), 0.75f, 12f)
        assertEquals("no room: an empty frame", 0f, empty.width, 0f)
    }

    @Test
    fun captureModesRoundTripThroughSettings() {
        val base = app.silvr.settings.SilvrSettings()
        for (mode in CaptureMode.entries) assertEquals(mode, captureModeOf(base.withCaptureMode(mode)))
        assertEquals(CaptureMode.Jpeg, captureModeOf(base.copy(raw = false, hdr = true)))
    }

    @Test
    fun evStepsInThirdsOfAStopWhateverTheCameraStep() {
        assertEquals(1f / 3f, evThirdStep(1f / 6f), 0.0001f)
        assertEquals(1f / 3f, evThirdStep(1f / 3f), 0.0001f)
        assertEquals("a coarser camera keeps its own step", 0.5f, evThirdStep(0.5f), 0.0001f)
        assertEquals(1f / 3f, evThirdStep(0f), 0.0001f)
    }

    @Test
    fun wbKeyStepsThroughPresetsAndBackToAuto() {
        var k: Int? = null
        val seen = mutableListOf<Int?>()
        repeat(WB_PRESETS.size) { k = nextWbPreset(k); seen += k }
        assertEquals(listOf(3200, 4300, 5500, 6500, null), seen)
        assertEquals("a value set elsewhere goes back to auto", null, nextWbPreset(5100))
    }

    @Test
    fun telemetryFormattingIsTabularAndSignedCorrectly() {
        assertEquals("0.0", formatEv(0f))
        assertEquals("0.0", formatEv(-0.04f))
        assertEquals("+0.3", formatEv(1f / 3f))
        assertEquals("+0.7", formatEv(0.7f))
        assertEquals("+2.0", formatEv(2f))
        assertEquals("−1.3", formatEv(-4f / 3f))

        assertEquals(".6", formatZoom(0.6f))
        assertEquals("1", formatZoom(1.0f))
        assertEquals("1.4", formatZoom(1.4f))
        assertEquals("2", formatZoom(2.0f))

        assertEquals("1/250", formatShutter(4_000_000L))
        assertEquals("1/60", formatShutter(16_666_667L))
        assertEquals("70 ms rounds to nearest 1/15", "1/15", formatShutter(70_016_000L))
        assertEquals("1/8000", formatShutter(100_000L))
        assertEquals("2s", formatShutter(2_000_000_000L))
        assertEquals("1.5s", formatShutter(1_500_000_000L))
        assertEquals("—", formatShutter(0L))

        assertEquals("", formatDevelopCount(0))
        assertEquals("1", formatDevelopCount(1))
        assertEquals("9", formatDevelopCount(9))
        assertEquals("9+", formatDevelopCount(10))
        assertEquals("9+", formatDevelopCount(25))

        assertEquals("0 MB", formatBytes(0L))
        assertEquals("1 MB", formatBytes(50_000L))
        assertEquals("368 MB", formatBytes(368_000_000L))
        assertEquals("2.4 GB", formatBytes(2_400_000_000L))
    }

    @Test
    fun solveNeutralWhiteBalancePreservesGreyAndCorrectsCasts() {
        val tungstenNeutral = solveNeutralWhiteBalance(128.0, 128.0, 128.0, WhiteBalance.Tungsten, 5500f, 1.0f)
        assertEquals(2850f, tungstenNeutral.first, 0.01f)
        assertEquals(1.00f, tungstenNeutral.second, 0.001f)

        val daylightNeutral = solveNeutralWhiteBalance(128.0, 128.0, 128.0, WhiteBalance.Daylight, 5500f, 1.0f)
        assertEquals(6500f, daylightNeutral.first, 0.01f)
        assertEquals(1.00f, daylightNeutral.second, 0.001f)

        val customNeutral = solveNeutralWhiteBalance(128.0, 128.0, 128.0, WhiteBalance.Custom, 4800f, 1.15f)
        assertEquals(4800f, customNeutral.first, 0.01f)
        assertEquals(1.15f, customNeutral.second, 0.001f)

        // Warm/orange cast (R > B) lowers Kelvin to cool the frame
        val warmCast = solveNeutralWhiteBalance(180.0, 140.0, 100.0, WhiteBalance.Custom, 5500f, 1.0f)
        assertTrue("Warm cast should lower Kelvin below 5500 K, got ${warmCast.first}", warmCast.first < 5500f)

        // Cool/blue cast (B > R) raises Kelvin to warm the frame
        val coolCast = solveNeutralWhiteBalance(100.0, 140.0, 180.0, WhiteBalance.Custom, 5500f, 1.0f)
        assertTrue("Cool cast should raise Kelvin above 5500 K, got ${coolCast.first}", coolCast.first > 5500f)

        // Green cast (G > (R+B)/2) lowers tint below 1.0; magenta cast raises tint above 1.0
        val greenCast = solveNeutralWhiteBalance(120.0, 180.0, 120.0, WhiteBalance.Custom, 5500f, 1.0f)
        assertTrue("Green cast should lower tint below 1.0, got ${greenCast.second}", greenCast.second < 1.0f)
        val magentaCast = solveNeutralWhiteBalance(150.0, 100.0, 150.0, WhiteBalance.Custom, 5500f, 1.0f)
        assertTrue("Magenta cast should raise tint above 1.0, got ${magentaCast.second}", magentaCast.second > 1.0f)
    }

    @Test
    fun mapFramedPhotoTapToBitmapAccountsForAspectZoomAndBounds() {
        for (aspect in Aspect.entries) {
            for (zoom in floatArrayOf(1f, 2f)) {
                for (angle in floatArrayOf(0f, 4f, -6f)) {
                    val center = mapFramedPhotoTapToBitmap(0.5f, 0.5f, 4000, 3000, aspect, angle, zoom)
                    assertEquals(2000 to 1500, center)
                }
            }
        }

        // 5:4 crop on 4000x3000 spans [125, 3875] horizontally
        val fiveFourLeft = mapFramedPhotoTapToBitmap(0f, 0.5f, 4000, 3000, Aspect.FiveFour)!!
        val fiveFourRight = mapFramedPhotoTapToBitmap(1f, 0.5f, 4000, 3000, Aspect.FiveFour)!!
        assertTrue(abs(fiveFourLeft.first - 125) <= 1 && fiveFourLeft.second == 1500)
        assertTrue(abs(fiveFourRight.first - 3875) <= 1 && fiveFourRight.second == 1500)

        // Square 1:1 crop on 4000x3000 spans [500, 3500] horizontally
        val sqLeft = mapFramedPhotoTapToBitmap(0f, 0.5f, 4000, 3000, Aspect.Square)!!
        val sqRight = mapFramedPhotoTapToBitmap(1f, 0.5f, 4000, 3000, Aspect.Square)!!
        assertTrue(abs(sqLeft.first - 500) <= 1 && sqLeft.second == 1500)
        assertTrue(abs(sqRight.first - 3500) <= 1 && sqRight.second == 1500)

        // 2x digital zoom on 4:3 spans center [1000..3000] x [750..2250]
        val zoomedTopLeft = mapFramedPhotoTapToBitmap(0f, 0f, 4000, 3000, Aspect.FourThree, zoomCrop = 2f)!!
        assertTrue(abs(zoomedTopLeft.first - 1000) <= 1 && abs(zoomedTopLeft.second - 750) <= 1)

        // Out-of-bounds taps outside the framed image are rejected
        assertNull(mapFramedPhotoTapToBitmap(-0.05f, 0.5f, 4000, 3000, Aspect.FourThree))
        assertNull(mapFramedPhotoTapToBitmap(0.5f, 1.05f, 4000, 3000, Aspect.FourThree))
    }

    @Test
    fun theViewersMeterResamplesAHistogramToItsColumnsAndScalesToThePeak() {
        val flat = resampleBins(FloatArray(256) { 3f }, 20)
        assertEquals(20, flat.size)
        assertTrue(flat.all { abs(it - 1f) < 1e-6f })

        // One spike in the shadows lands in the first column, at full height; the rest are empty.
        val spike = FloatArray(256).also { it[5] = 10f }
        val columns = resampleBins(spike, 20)
        assertEquals(1f, columns[0], 1e-6f)
        assertTrue(columns.drop(1).all { it == 0f })

        assertEquals(0, resampleBins(FloatArray(0), 20).size)
        assertTrue(resampleBins(FloatArray(8), 4).all { it == 0f })
    }

    @Test
    fun cameraShutterPhaseReflectsBusyCountdownAndReadiness() {
        assertEquals(SilvrShutterState.Exposing, cameraShutterPhase(ready = true, rebinding = false, busy = true, countingDown = false))
        assertEquals(SilvrShutterState.Exposing, cameraShutterPhase(ready = true, rebinding = false, busy = true, countingDown = true))
        assertEquals(SilvrShutterState.Unavailable, cameraShutterPhase(ready = false, rebinding = false, busy = false, countingDown = false))
        assertEquals(SilvrShutterState.Unavailable, cameraShutterPhase(ready = true, rebinding = true, busy = false, countingDown = false))
        assertEquals(SilvrShutterState.CountingDown, cameraShutterPhase(ready = true, rebinding = false, busy = false, countingDown = true))
        assertEquals(SilvrShutterState.Ready, cameraShutterPhase(ready = true, rebinding = false, busy = false, countingDown = false))
    }

    @Test
    fun zoomStopsIncludeUltrawideAndStepCleanly() {
        assertEquals(listOf(1f), zoomStops(1f, 1f))
        assertNull(nextZoomStop(1f, 1f, 1f, -1))
        assertNull(nextZoomStop(1f, 1f, 1f, 1))

        assertEquals(listOf(1f, 2f), zoomStops(1f, 2f))
        assertNull(nextZoomStop(1f, 1f, 2f, -1))
        assertEquals(2f, nextZoomStop(1f, 1f, 2f, 1)!!, 0.001f)
        assertEquals(1f, nextZoomStop(2f, 1f, 2f, -1)!!, 0.001f)
        assertNull(nextZoomStop(2f, 1f, 2f, 1))

        assertEquals(listOf(0.6f, 1f, 2f, 3f, 6f), zoomStops(0.6f, 6f))
        assertNull(nextZoomStop(0.6f, 0.6f, 6f, -1))
        assertEquals(1f, nextZoomStop(0.6f, 0.6f, 6f, 1)!!, 0.001f)
        assertEquals(0.6f, nextZoomStop(1f, 0.6f, 6f, -1)!!, 0.001f)
        assertEquals(1f, nextZoomStop(1.4f, 0.6f, 6f, -1)!!, 0.001f)
        assertEquals(2f, nextZoomStop(1.4f, 0.6f, 6f, 1)!!, 0.001f)
        assertEquals(0.6f, nextZoomStop(1.02f, 0.6f, 6f, -1)!!, 0.001f)
        assertEquals(3f, nextZoomStop(6f, 0.6f, 6f, -1)!!, 0.001f)
        assertNull(nextZoomStop(6f, 0.6f, 6f, 1))
    }

    @Test
    fun cameraGestureHintShowsBrieflyAndFitsSingleLine() {
        assertNull(cameraGestureHintText(false))
        val hint = cameraGestureHintText(true)
        assertTrue(hint != null && hint.length <= 28)
    }

    @Test
    fun slowShutterThresholdFlagsHandheldRiskAndMeterLabelsAreShort() {
        val oneFrame = SLOW_SHUTTER_THRESHOLD_NS
        assertFalse(inSlowShutterZone(false, 0L, oneFrame))
        assertFalse(inSlowShutterZone(false, 16_666_667L, oneFrame)) // 1/60 s
        assertTrue(inSlowShutterZone(false, 33_333_333L, oneFrame)) // 1/30 s
        assertTrue(inSlowShutterZone(false, 250_000_000L, oneFrame)) // 1/4 s
    }

    @Test
    fun quickZoomStopsCapAtThreeAndTrackClosestStop() {
        assertEquals(listOf(1f), quickZoomStops(1f, 1f))
        assertEquals(listOf(1f, 2f), quickZoomStops(1f, 2f))
        assertEquals(listOf(1f, 2f, 3f), quickZoomStops(1f, 6f))
        val triple = quickZoomStops(0.6f, 6f)
        assertEquals(listOf(0.6f, 1f, 2f), triple)
        assertEquals(0, activeZoomStopIndex(0.6f, triple))
        assertEquals(1, activeZoomStopIndex(1.05f, triple))
        assertEquals(2, activeZoomStopIndex(4.2f, triple))
    }

    @Test
    fun cameraAlertsPrioritizeRecoveryActionsAndPreserveGestureHint() {
        val failed = resolveCameraAlert(
            failedShotPresent = true, countdownSeconds = 3, intervalActive = false, intervalShotsDone = 0,
            bursting = true, nightStack = false, compare = false, styleFlashLabel = "CineStill 800T",
            hdrSkipped = true, flashOn = true, emptyRollNotice = true,
            showGestureHint = true, cameraReady = true,
        )!!
        assertEquals(CameraAlertKind.SaveFailed, failed.kind)
        assertEquals("Open", failed.actionLabel)
        assertTrue(failed.isDanger)
        assertFalse(shouldCountDownGestureHint(failed))

        val darkHdr = resolveCameraAlert(
            failedShotPresent = false, countdownSeconds = 0, intervalActive = false, intervalShotsDone = 0,
            bursting = false, nightStack = false, compare = false, styleFlashLabel = null,
            hdrSkipped = true, flashOn = false, camRaw = true, frontCamera = false,
            emptyRollNotice = false, showGestureHint = true, cameraReady = true,
        )!!
        assertEquals(CameraAlertKind.TooDarkForHdr, darkHdr.kind)
        assertEquals("RAW", darkHdr.actionLabel)
        assertFalse("Hint must wait until HDR alert clears", shouldCountDownGestureHint(darkHdr))

        val frontDarkHdr = resolveCameraAlert(
            failedShotPresent = false, countdownSeconds = 0, intervalActive = false, intervalShotsDone = 0,
            bursting = false, nightStack = false, compare = false, styleFlashLabel = null,
            hdrSkipped = true, flashOn = false, camRaw = true, frontCamera = true,
            emptyRollNotice = false, showGestureHint = true, cameraReady = true,
        )!!
        assertEquals("1 frame · front ISO limit", frontDarkHdr.message)
        assertEquals("RAW", frontDarkHdr.actionLabel)

        val noRawHdr = resolveCameraAlert(
            failedShotPresent = false, countdownSeconds = 0, intervalActive = false, intervalShotsDone = 0,
            bursting = false, nightStack = false, compare = false, styleFlashLabel = null,
            hdrSkipped = true, flashOn = false, camRaw = false, frontCamera = false,
            emptyRollNotice = false, showGestureHint = true, cameraReady = true,
        )!!
        assertEquals("1 frame · no RAW", noRawHdr.message)
        assertNull(noRawHdr.actionLabel)

        val flashBlock = resolveCameraAlert(
            failedShotPresent = false, countdownSeconds = 0, intervalActive = false, intervalShotsDone = 0,
            bursting = false, nightStack = true, compare = false, styleFlashLabel = null,
            hdrSkipped = true, flashOn = true, emptyRollNotice = false,
            showGestureHint = true, cameraReady = true,
        )!!
        assertEquals(CameraAlertKind.FlashBlocksHdr, flashBlock.kind)
        assertEquals("Flash off", flashBlock.actionLabel)

        val hintAlert = resolveCameraAlert(
            failedShotPresent = false, countdownSeconds = 0, intervalActive = false, intervalShotsDone = 0,
            bursting = false, nightStack = false, compare = false, styleFlashLabel = null,
            hdrSkipped = false, flashOn = false, emptyRollNotice = false,
            showGestureHint = true, cameraReady = true,
        )!!
        assertEquals(CameraAlertKind.GestureHint, hintAlert.kind)
        assertEquals("OK", hintAlert.actionLabel)
        assertTrue(shouldCountDownGestureHint(hintAlert))
    }

    @Test
    fun drawerOverrideLedTracksFlashFrontSafetyAndSettings() {
        val base = SilvrSettings()
        val rearNoFlash = CameraUi(ready = true, front = false, hasFlash = true, ev = 0f)
        assertFalse(hasActiveDrawerOverrides(base, rearNoFlash))
        assertTrue(hasActiveDrawerOverrides(base.copy(flash = FlashMode.Auto), rearNoFlash))
        assertFalse("Front camera hides flash override", hasActiveDrawerOverrides(base.copy(flash = FlashMode.Auto), rearNoFlash.copy(front = true)))
        assertTrue(hasActiveDrawerOverrides(base.copy(timerMode = TimerMode.ThreeSeconds), rearNoFlash))
        assertTrue(hasActiveDrawerOverrides(base.copy(wbKelvin = 3200), rearNoFlash))
        assertTrue(hasActiveDrawerOverrides(base.copy(lumaMeter = LumaMeterMode.Graph), rearNoFlash))
        assertTrue(hasActiveDrawerOverrides(base.copy(filmFormat = FilmFormat.Medium), rearNoFlash))
        assertTrue(hasActiveDrawerOverrides(base, rearNoFlash.copy(ev = 0.33f)))
    }

    @Test
    fun wbShortLabelsAndDescriptionsFitCompactDrawer() {
        assertEquals("AWB", wbShortLabel(null))
        assertEquals("3.2K", wbShortLabel(3200))
        assertEquals("4.3K", wbShortLabel(4300))
        assertEquals("5.5K", wbShortLabel(5500))
        assertEquals("6.5K", wbShortLabel(6500))
        assertEquals("5K", wbShortLabel(5000))

        assertEquals("Auto white balance", wbDescription(null))
        assertEquals("White balance 3200 Kelvin", wbDescription(3200))
    }

    @Test
    fun timerAndMeterChoicesUseOneWordingEverywhere() {
        // Settings and the camera controls both use these (the 2026-12-02 walkthrough found
        // "3s" and "Hist" in Settings against "3 s" and "Graph" in the controls).
        assertEquals(listOf("Off", "3 s", "10 s", "Interval"), TimerMode.entries.map(::timerLabel))
        assertEquals(listOf("Off", "Graph", "Graph + zebra"), LumaMeterMode.entries.map(::meterLabel))
    }

    @Test
    fun captureModeCapAndPopoverReflectNonRawCameraFallback() {
        // Before camera binds, keep the chosen mode label without flickering to JPEG.
        assertEquals("HDR", captureModeCapLabel(CaptureMode.Hdr, rawSupported = false, cameraReady = false, hdrSkipped = false))
        assertNull(captureModePopoverNote(CaptureMode.Hdr, rawSupported = false, cameraReady = false, hdrSkipped = false))

        // Ready camera without RAW capability reports JPEG fallback cleanly for HDR, Night, and RAW.
        for (mode in listOf(CaptureMode.Hdr, CaptureMode.Night, CaptureMode.Raw)) {
            assertEquals("JPEG", captureModeCapLabel(mode, rawSupported = false, cameraReady = true, hdrSkipped = mode != CaptureMode.Raw))
            val desc = captureModeCapDescription(mode, rawSupported = false, cameraReady = true, hdrSkipped = mode != CaptureMode.Raw, popoverOpen = false)
            assertTrue("QA regex prefix preserved: $desc", desc.startsWith("Capture mode: ${mode.label}, JPEG fallback"))
            assertEquals(
                "RAW unavailable on this camera",
                captureModePopoverNote(mode, rawSupported = false, cameraReady = true, hdrSkipped = mode != CaptureMode.Raw),
            )
        }
        assertEquals("JPEG", captureModeCapLabel(CaptureMode.Jpeg, rawSupported = false, cameraReady = true, hdrSkipped = false))
        assertNull(captureModePopoverNote(CaptureMode.Jpeg, rawSupported = false, cameraReady = true, hdrSkipped = false))

        // Ready RAW camera preserves existing 1F RAW fallback and clean mode labels.
        assertEquals("HDR", captureModeCapLabel(CaptureMode.Hdr, rawSupported = true, cameraReady = true, hdrSkipped = false))
        assertEquals("1F RAW", captureModeCapLabel(CaptureMode.Hdr, rawSupported = true, cameraReady = true, hdrSkipped = true))
        assertEquals("1-frame fallback active", captureModePopoverNote(CaptureMode.Hdr, rawSupported = true, cameraReady = true, hdrSkipped = true))
        assertNull(captureModePopoverNote(CaptureMode.Raw, rawSupported = true, cameraReady = true, hdrSkipped = false))
    }

    @Test
    fun evSliderQuantizesCleanlyToCameraThirdStops() {
        assertEquals(11, evSliderSteps(-2f, 2f, 1f / 3f))
        assertEquals(0, evSliderSteps(0f, 0f, 1f / 3f))
        assertEquals(0f, snapEvToCameraStep(0.08f, 1f / 3f, -2f, 2f), 0.001f)
        assertEquals(1f / 3f, snapEvToCameraStep(0.30f, 1f / 3f, -2f, 2f), 0.001f)
        assertEquals(-2f, snapEvToCameraStep(-3.5f, 1f / 3f, -2f, 2f), 0.001f)
        assertEquals(2f, snapEvToCameraStep(3.5f, 1f / 3f, -2f, 2f), 0.001f)
    }

    @Test
    fun oledFilmFormatTagOnlyShowsNonDefaultFormats() {
        assertNull(oledFilmFormatTag(FilmFormat.Small))
        assertNull(oledFilmFormatDescription(FilmFormat.Small))
        assertEquals("16mm", oledFilmFormatTag(FilmFormat.Cine16))
        assertEquals("Half", oledFilmFormatTag(FilmFormat.HalfFrame))
        assertEquals("120", oledFilmFormatTag(FilmFormat.Medium))
        assertEquals("4×5", oledFilmFormatTag(FilmFormat.Large))
        assertEquals("Film format 120 medium", oledFilmFormatDescription(FilmFormat.Medium))
    }
}
