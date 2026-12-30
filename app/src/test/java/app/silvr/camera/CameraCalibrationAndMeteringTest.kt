package app.silvr.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

class CameraCalibrationAndMeteringTest {

    // Typical mobile Sony IMX/LYT sensor matrices (D65 vs StdA).
    private val cmA = floatArrayOf(
        1.18f, -0.45f, -0.10f,
        -0.32f, 1.15f, 0.20f,
        0.04f, -0.25f, 0.92f,
    )
    private val cmD65 = floatArrayOf(
        0.82f, -0.24f, -0.07f,
        -0.46f, 1.28f, 0.22f,
        -0.06f, 0.14f, 0.68f,
    )
    private val calibration = CameraController.Calibration(2856f, cmA, 6504f, cmD65)

    @Test
    fun calibrationInterpolatesMatrixByMiredsAndClampsEndpoints() {
        val atA = calibration.matrix(2856)
        val atD65 = calibration.matrix(6504)
        for (i in 0 until 9) {
            assertEquals(cmA[i], atA[i], 1e-4f)
            assertEquals(cmD65[i], atD65[i], 1e-4f)
        }
        // Outside [2856, 6504] saturates at the endpoint illuminant matrices.
        val belowA = calibration.matrix(2000)
        val aboveD65 = calibration.matrix(10000)
        for (i in 0 until 9) {
            assertEquals(cmA[i], belowA[i], 1e-4f)
            assertEquals(cmD65[i], aboveD65[i], 1e-4f)
        }
        // Mired midpoint should average cmA and cmD65 equally.
        val midKelvin = (2f / (1f / 2856f + 1f / 6504f)).roundToInt()
        val atMid = calibration.matrix(midKelvin)
        for (i in 0 until 9) {
            assertEquals((cmA[i] + cmD65[i]) * 0.5f, atMid[i], 2e-3f)
        }
    }

    @Test
    fun calibrationCcmPreservesNeutralWhiteAcrossTemperatures() {
        for (kelvin in intArrayOf(2856, 3600, 4800, 5500, 6504)) {
            val ccm = calibration.ccm(kelvin)
            for (r in 0 until 3) {
                val rowSum = ccm[3 * r] + ccm[3 * r + 1] + ccm[3 * r + 2]
                assertEquals("CCM row $r sum at ${kelvin}K", 1f, rowSum, 1e-3f)
            }
        }
        val warmGains = calibration.gains(2856)
        val coolGains = calibration.gains(6504)
        assertEquals(1f, warmGains[1], 1e-6f)
        assertEquals(1f, coolGains[1], 1e-6f)
        // Warm illuminants require stronger blue gain and weaker red gain than daylight.
        assertTrue("warm R ${warmGains[0]} < cool R ${coolGains[0]}", warmGains[0] < coolGains[0])
        assertTrue("warm B ${warmGains[2]} > cool B ${coolGains[2]}", warmGains[2] > coolGains[2])
    }

    @Test
    fun mapViewfinderToSensorMatchesAspectCropAndFrontMirror() {
        // Uncropped 4:3 back camera: portrait (x, y) -> sensor (y, 1 - x).
        val (u0, v0) = CameraController.mapViewfinderToSensor(0.2f, 0.3f, aspectPortrait = 3f / 4f, front = false)
        assertEquals(0.3f, u0, 1e-5f)
        assertEquals(0.8f, v0, 1e-5f)

        // Center always maps to sensor center regardless of aspect or lens facing.
        for (aspect in floatArrayOf(2f / 3f, 3f / 4f, 4f / 5f, 1f, 4f / 3f)) {
            for (front in booleanArrayOf(false, true)) {
                val (cu, cv) = CameraController.mapViewfinderToSensor(0.5f, 0.5f, aspectPortrait = aspect, front = front)
                assertEquals(0.5f, cu, 1e-5f)
                assertEquals(0.5f, cv, 1e-5f)
            }
        }

        // 3:2 portrait centers horizontally inside the 4:3 sensor: left edge sits at x = 1/18.
        val (u32, v32) = CameraController.mapViewfinderToSensor(0f, 0.5f, aspectPortrait = 2f / 3f, front = false)
        assertEquals(0.5f, u32, 1e-5f)
        assertEquals(17f / 18f, v32, 1e-4f)

        // 5:4 portrait crops top & bottom of 4:3 symmetrically: top edge sits at y = 1/32 (0.03125).
        val (u54, v54) = CameraController.mapViewfinderToSensor(0.5f, 0f, aspectPortrait = 4f / 5f, front = false)
        assertEquals(0.03125f, u54, 1e-5f)
        assertEquals(0.5f, v54, 1e-5f)

        // 1:1 square crops top & bottom of 4:3 symmetrically: top edge sits at y = 0.125.
        val (u11, v11) = CameraController.mapViewfinderToSensor(0.5f, 0f, aspectPortrait = 1f, front = false)
        assertEquals(0.125f, u11, 1e-5f)
        assertEquals(0.5f, v11, 1e-5f)

        // Front camera (270 deg + horizontal mirror): u = 1 - uy, v = 1 - ux.
        val (fu, fv) = CameraController.mapViewfinderToSensor(0.2f, 0.3f, aspectPortrait = 3f / 4f, front = true)
        assertEquals(0.7f, fu, 1e-5f)
        assertEquals(0.8f, fv, 1e-5f)

        // Non-standard back sensor orientation (270 deg, e.g. upside-down mounted sensor): (1 - uy, ux).
        val (u270, v270) = CameraController.mapViewfinderToSensor(0.2f, 0.3f, aspectPortrait = 3f / 4f, front = false, sensorOrientation = 270)
        assertEquals(0.7f, u270, 1e-5f)
        assertEquals(0.2f, v270, 1e-5f)

        // Landscape-mounted 0 deg back sensor: identity (ux, uy).
        val (u0deg, v0deg) = CameraController.mapViewfinderToSensor(0.2f, 0.3f, aspectPortrait = 3f / 4f, front = false, sensorOrientation = 0)
        assertEquals(0.2f, u0deg, 1e-5f)
        assertEquals(0.3f, v0deg, 1e-5f)

        // 180 deg back sensor: (1 - ux, 1 - uy).
        val (u180, v180) = CameraController.mapViewfinderToSensor(0.2f, 0.3f, aspectPortrait = 3f / 4f, front = false, sensorOrientation = 180)
        assertEquals(0.8f, u180, 1e-5f)
        assertEquals(0.7f, v180, 1e-5f)

        // 90 deg front sensor (horizontal mirror + 90 deg): (uy, ux).
        val (f90u, f90v) = CameraController.mapViewfinderToSensor(0.2f, 0.3f, aspectPortrait = 3f / 4f, front = true, sensorOrientation = 90)
        assertEquals(0.3f, f90u, 1e-5f)
        assertEquals(0.2f, f90v, 1e-5f)
    }

    @Test
    fun bracketExposureCompensatesWithIsoAtShutterLimits() {
        // Mid-range daylight: shutter absorbs the full ±2 EV without moving ISO.
        assertEquals(1_000_000L to 100, CameraController.bracketExposure(4_000_000L, 100, -2, minIso = 72, maxHdrIso = 6400))
        assertEquals(16_000_000L to 100, CameraController.bracketExposure(4_000_000L, 100, 2, minIso = 72, maxHdrIso = 6400))

        // Bright sun hitting MIN_EXPOSURE_NS (60_000 ns): ISO drops toward minIso to preserve -2 EV.
        val (brightTime, brightIso) = CameraController.bracketExposure(
            t0 = 120_000L,
            iso0 = 144,
            ev = -2,
            minIso = 72,
            maxHdrIso = 6400,
        )
        assertEquals(60_000L, brightTime)
        assertEquals(72, brightIso)

        // Dim handheld hitting MAX_HANDHELD_NS (66_666_667 ns): ISO rises to preserve +2 EV.
        val (dimTime, dimIso) = CameraController.bracketExposure(
            t0 = 33_333_333L,
            iso0 = 400,
            ev = 2,
            minIso = 72,
            maxHdrIso = 6400,
        )
        assertEquals(66_666_667L, dimTime)
        assertEquals(800, dimIso)
    }

    @Test
    fun bracketExposureStaysInsideTheBoundCamerasIsoRange() {
        // A sensor rated ISO 100–3200 (not Silvr's generic 72–6400): a dim +2 EV bracket past the
        // handheld limit stops at the sensor's own top ISO, and a bright −2 EV one at its floor.
        val (_, dimIso) = CameraController.bracketExposure(t0 = 50_000_000L, iso0 = 2400, ev = 2, minIso = 100, maxHdrIso = 3200)
        assertEquals(3200, dimIso)
        val (_, brightIso) = CameraController.bracketExposure(t0 = 100_000L, iso0 = 150, ev = -2, minIso = 100, maxHdrIso = 3200)
        assertEquals(100, brightIso)
    }

    @Test
    fun bracketExposureHonorsSensorExposureTimeRange() {
        // Sensor with a higher exposure floor (200 us) than MIN_EXPOSURE_NS (60 us):
        // -2 EV from 400 us clamps shutter at 200 us and halves ISO to keep the exposure target.
        val (fastTime, fastIso) = CameraController.bracketExposure(
            t0 = 400_000L,
            iso0 = 400,
            ev = -2,
            minIso = 50,
            maxHdrIso = 3200,
            minExposureNs = 200_000L,
            maxExposureNs = 50_000_000L,
        )
        assertEquals(200_000L, fastTime)
        assertEquals(200, fastIso)

        // Sensor capped at 50 ms max exposure: +2 EV from 30 ms caps shutter at 50 ms and raises ISO.
        val (slowTime, slowIso) = CameraController.bracketExposure(
            t0 = 30_000_000L,
            iso0 = 200,
            ev = 2,
            minIso = 50,
            maxHdrIso = 3200,
            minExposureNs = 200_000L,
            maxExposureNs = 50_000_000L,
        )
        assertEquals(50_000_000L, slowTime)
        assertEquals(480, slowIso)
    }

    @Test
    fun focusRegionWithZoomRatioUsesPostZoomCoordinates() {
        val w = 4000
        val h = 3000
        // At 1× both zoom paths put a centre tap in the middle, 12% of the array wide.
        val centre = CameraController.focusRegion(0.5f, 0.5f, 0, 0, w, h, zoom = 1f, zoomRatio = true)
        assertEquals(listOf(1760, 1320, 480, 360), centre.toList())

        // CONTROL_ZOOM_RATIO (API 30+): the active array already stands for the zoomed view, so a
        // tap at 2× lands where it does at 1×, with the same size: zoom isn't applied twice.
        for ((su, sv) in listOf(0.5f to 0.5f, 0.1f to 0.2f, 0.9f to 0.75f)) {
            assertEquals(
                CameraController.focusRegion(su, sv, 0, 0, w, h, zoom = 1f, zoomRatio = true).toList(),
                CameraController.focusRegion(su, sv, 0, 0, w, h, zoom = 2f, zoomRatio = true).toList(),
            )
        }

        // Crop-region zoom (API 29): the view is the centred half of the array, so the left edge
        // of the view is a quarter of the way into the array, and the region is half the size.
        val cropped = CameraController.focusRegion(0f, 0.5f, 0, 0, w, h, zoom = 2f, zoomRatio = false)
        assertEquals(1000, cropped[0] + cropped[2] / 2)
        assertEquals(240, cropped[2])
        assertEquals(180, cropped[3])
    }

    @Test
    fun precaptureIgnoresResultsFromBeforeTheTrigger() {
        val converged = android.hardware.camera2.CaptureResult.CONTROL_AE_STATE_CONVERGED
        val precapture = android.hardware.camera2.CaptureResult.CONTROL_AE_STATE_PRECAPTURE
        val flash = android.hardware.camera2.CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED
        val seq = CameraController.PrecaptureSequence()
        // Preview frames already in flight still say CONVERGED: not done.
        repeat(6) { assertFalse(seq.onResult(converged, fromTrigger = false)) }
        // The trigger's frame enters PRECAPTURE; done once AE settles after it.
        assertFalse(seq.onResult(precapture, fromTrigger = true))
        assertFalse(seq.onResult(precapture, fromTrigger = false))
        assertTrue(seq.onResult(flash, fromTrigger = false))
    }

    @Test
    fun precaptureFinishesOnDevicesThatSkipThePrecaptureState() {
        val converged = android.hardware.camera2.CaptureResult.CONTROL_AE_STATE_CONVERGED
        val searching = android.hardware.camera2.CaptureResult.CONTROL_AE_STATE_SEARCHING
        val runs = CameraController.PrecaptureSequence.SKIPPED_PRECAPTURE_RESULTS
        val seq = CameraController.PrecaptureSequence()
        assertFalse(seq.onResult(converged, fromTrigger = true))
        // A non-settled state restarts the count.
        assertFalse(seq.onResult(searching, fromTrigger = false))
        repeat(runs - 1) { assertFalse(seq.onResult(converged, fromTrigger = false)) }
        assertTrue(seq.onResult(converged, fromTrigger = false))

        // No AE state at all (LEGACY devices): nothing to wait for after the trigger.
        assertFalse(CameraController.PrecaptureSequence().onResult(null, fromTrigger = false))
        assertTrue(CameraController.PrecaptureSequence().onResult(null, fromTrigger = true))
    }

    @Test
    fun precaptureWaitsOutStaleStatesForThePipelineDepthAndAPrecaptureThatComesLate() {
        val converged = android.hardware.camera2.CaptureResult.CONTROL_AE_STATE_CONVERGED
        val precapture = android.hardware.camera2.CaptureResult.CONTROL_AE_STATE_PRECAPTURE
        val searching = android.hardware.camera2.CaptureResult.CONTROL_AE_STATE_SEARCHING
        // A camera 7 requests deep may report the old state for 7 frames after the trigger's.
        val skipAfter = CameraController.PrecaptureSequence.skipAfterFor(pipelineDepth = 7)
        assertEquals(8, skipAfter)
        assertEquals(CameraController.PrecaptureSequence.SKIPPED_PRECAPTURE_RESULTS, CameraController.PrecaptureSequence.skipAfterFor(0))

        val seq = CameraController.PrecaptureSequence(skipAfter)
        assertFalse(seq.onResult(converged, fromTrigger = true))
        repeat(5) { assertFalse(seq.onResult(converged, fromTrigger = false)) }
        // PRECAPTURE shows up late: from now on only AE settling after it finishes the sequence.
        assertFalse(seq.onResult(precapture, fromTrigger = false))
        assertFalse(seq.onResult(searching, fromTrigger = false))
        assertTrue(seq.onResult(converged, fromTrigger = false))
    }

    @Test
    fun precaptureNeverFinishesOnInactiveAeAndFollowsAeAfterAFailedTriggerFrame() {
        val inactive = android.hardware.camera2.CaptureResult.CONTROL_AE_STATE_INACTIVE
        val precapture = android.hardware.camera2.CaptureResult.CONTROL_AE_STATE_PRECAPTURE
        val flash = android.hardware.camera2.CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED
        // AE off: only the timeout ends the wait.
        val off = CameraController.PrecaptureSequence()
        assertFalse(off.onResult(inactive, fromTrigger = true))
        repeat(20) { assertFalse(off.onResult(inactive, fromTrigger = false)) }

        // The trigger frame's result is lost: the results after it still count.
        val lost = CameraController.PrecaptureSequence()
        lost.onTriggerFailed()
        assertFalse(lost.onResult(precapture, fromTrigger = false))
        assertTrue(lost.onResult(flash, fromTrigger = false))
    }

    @Test
    fun hdrIsoBoundsUseTheSensorsRangeCappedForHdr() {
        assertEquals(100 to 3200, CameraController.hdrIsoBounds(100, 3200))
        assertEquals(50 to 6400, CameraController.hdrIsoBounds(50, 12800))
        assertEquals(72 to 6400, CameraController.hdrIsoBounds(null, null))
        // A broken range never comes out upside down (bracketExposure's coerceIn would throw).
        assertEquals(8000 to 8000, CameraController.hdrIsoBounds(8000, 3200))
    }

    @Test
    fun gainBeyondRangeEvCountsOnlyIsoPastTheAdvertisedTop() {
        // The POCO's front camera: ISO 3072 reported against an advertised 50–800.
        assertEquals(1.94f, CameraController.gainBeyondRangeEv(3072, 800), 0.01f)
        assertEquals(0f, CameraController.gainBeyondRangeEv(800, 800), 1e-6f)
        assertEquals(0f, CameraController.gainBeyondRangeEv(5967, 6400), 1e-6f)
        assertEquals(0f, CameraController.gainBeyondRangeEv(3072, 0), 1e-6f) // range unknown
    }

    @Test
    fun postRawGainTakesTheLargerOfRangeGainAndReportedBoost() {
        // A documented boost within the range: all of it is after the RAW.
        assertEquals(1f, CameraController.postRawGainEv(3200, 6400, 200), 1e-6f)
        // A camera that folds the boost into an ISO past its range isn't corrected twice.
        assertEquals(1f, CameraController.postRawGainEv(12800, 6400, 200), 1e-6f)
        assertEquals(1.94f, CameraController.postRawGainEv(3072, 800, 100), 0.01f)
        // No boost, or none reported (0), within the range: nothing to add.
        assertEquals(0f, CameraController.postRawGainEv(3200, 6400, 100), 1e-6f)
        assertEquals(0f, CameraController.postRawGainEv(3200, 6400, 0), 1e-6f)
    }

    @Test
    fun estimateKelvinAndTintRecoversPlanckianIlluminantsAndFlagsOffLocusTint() {
        for (targetK in intArrayOf(2856, 3500, 4800, 6504)) {
            val g = calibration.gains(targetK)
            val est = calibration.estimateKelvinAndTint(g[0], g[1], g[2])
            assertNotNull("Estimate at ${targetK}K", est)
            assertTrue("Expected ~${targetK}K, got ${est!!.first}K", abs(est.first - targetK) <= 120)
            assertTrue("Planckian tint should stay low, got ${est.second}", est.second <= 0.05f)
        }
        val d55 = calibration.gains(5500)
        // Heavy green shift relative to R/B gains (e.g., fluorescent spike).
        val tinted = calibration.estimateKelvinAndTint(d55[0] * 1.45f, 1.0f, d55[2] * 1.45f)
        assertNotNull(tinted)
        assertTrue("Expected off-Planckian tint flag >= 0.4, got ${tinted!!.second}", tinted.second >= 0.4f)
    }

    @Test
    fun zoomCropRegionUsesZeroBasedActiveArrayCoordinatesAndStaysInBounds() {
        val w = 4000
        val h = 3000
        assertEquals(listOf(0, 0, 4000, 3000), CameraController.zoomCropRegion(w, h, 1f).toList())
        assertEquals(listOf(1000, 750, 3000, 2250), CameraController.zoomCropRegion(w, h, 2f).toList())
        val extreme = CameraController.zoomCropRegion(w, h, 10_000f)
        assertTrue(extreme[0] >= 0 && extreme[1] >= 0)
        assertTrue(extreme[2] <= w && extreme[3] <= h)
        assertTrue(extreme[2] > extreme[0] && extreme[3] > extreme[1])
    }

    @Test
    fun resolveViewfinderNeutralFallsBackToColorGainsWhenMissingOrPlaceholder() {
        val out = FloatArray(3)

        // Valid SENSOR_NEUTRAL_COLOR_POINT wins over gains.
        val s1 = CameraController.resolveViewfinderNeutral(0.55f, 1.0f, 0.72f, 2.0f, 1.0f, 1.0f, 1.5f, out)
        assertEquals(CameraController.NeutralSource.SensorNeutral, s1)
        assertEquals(0.55f, out[0], 1e-5f)
        assertEquals(1.0f, out[1], 1e-5f)
        assertEquals(0.72f, out[2], 1e-5f)

        // Missing SENSOR_NEUTRAL_COLOR_POINT falls back to COLOR_CORRECTION_GAINS ([g/r, 1, g/b]).
        val s2 = CameraController.resolveViewfinderNeutral(null, null, null, 2.0f, 1.0f, 1.0f, 1.25f, out)
        assertEquals(CameraController.NeutralSource.ColorGains, s2)
        assertEquals(0.5f, out[0], 1e-5f)
        assertEquals(1.0f, out[1], 1e-5f)
        assertEquals(0.8f, out[2], 1e-5f)

        // Stubbed [1, 1, 1] neutral point while COLOR_CORRECTION_GAINS carries real WB falls back to gains.
        val s3 = CameraController.resolveViewfinderNeutral(1.0f, 1.0f, 1.0f, 1.6f, 1.0f, 1.0f, 2.5f, out)
        assertEquals(CameraController.NeutralSource.ColorGains, s3)
        assertEquals(1f / 1.6f, out[0], 1e-5f)
        assertEquals(1.0f, out[1], 1e-5f)
        assertEquals(1f / 2.5f, out[2], 1e-5f)

        // Both [1, 1, 1] stays SensorNeutral (pre-balanced sensor).
        val s4 = CameraController.resolveViewfinderNeutral(1.0f, 1.0f, 1.0f, 1.0f, 1.0f, 1.0f, 1.0f, out)
        assertEquals(CameraController.NeutralSource.SensorNeutral, s4)

        // Neither available -> None.
        val s5 = CameraController.resolveViewfinderNeutral(0f, 0f, 0f, null, null, null, null, out)
        assertEquals(CameraController.NeutralSource.None, s5)
    }
}
