package app.silvr.camera

import app.silvr.ui.formatShutter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShutterPriorityTest {

    @Test
    fun theGainKeepsTheMetersLightAtTheChosenSpeed() {
        // A dim room metered at 1/60 s, ISO 800; at 1/8 s the same light needs about ISO 107.
        val e = ShutterPriority.exposure(t0 = 16_666_667L, iso0 = 800, timeNs = 125_000_000L, minIso = 50, maxIso = 6400)
        assertEquals(125_000_000L, e.timeNs)
        assertEquals(107, e.iso)
        assertEquals(0f, e.errorEv, 0.01f)
    }

    @Test
    fun tooBrightForTheSpeedOverexposesByWhatTheLowestIsoCantTake() {
        // Daylight at 1/4000 s, ISO 50: 1/30 s needs ISO 0.375, so the RAW is about 7 stops over.
        val e = ShutterPriority.exposure(t0 = 250_000L, iso0 = 50, timeNs = 33_333_333L, minIso = 50, maxIso = 6400)
        assertEquals(50, e.iso)
        assertEquals(7.06f, e.errorEv, 0.02f)
    }

    @Test
    fun tooDarkForTheSpeedUnderexposesByWhatTheTopIsoCantGive() {
        // A dim room at 1/15 s, ISO 6400, shot at 1/1000 s: about 6 stops under.
        val e = ShutterPriority.exposure(t0 = 66_666_667L, iso0 = 6400, timeNs = 1_000_000L, minIso = 50, maxIso = 6400)
        assertEquals(6400, e.iso)
        assertEquals(-6.06f, e.errorEv, 0.02f)
    }

    @Test
    fun withoutAMeterReadingTheFrameTakesTheLowestIsoAndNoError() {
        val e = ShutterPriority.exposure(t0 = 0L, iso0 = 0, timeNs = 125_000_000L, minIso = 50, maxIso = 6400)
        assertEquals(ShutterPriorityExposure(125_000_000L, 50, 0f), e)
    }

    @Test
    fun theMetersWarningHasAThirdOfAStopOfHysteresis() {
        assertFalse(ShutterPriority.inMeterZone(false, 0.4f))
        assertTrue(ShutterPriority.inMeterZone(false, 0.5f))
        assertTrue(ShutterPriority.inMeterZone(false, -0.5f))
        assertTrue(ShutterPriority.inMeterZone(true, 0.2f)) // hovering just inside
        assertFalse(ShutterPriority.inMeterZone(true, 0.1f)) // a third of a stop closer
        assertFalse(ShutterPriority.inMeterZone(true, -0.1f))
    }

    @Test
    fun onlyTheSpeedsTheCameraCanExposeAreOffered() {
        // A camera that exposes up to 0.3 s: no 1 s or 1/2, but 1/4 and faster, and Auto.
        val speeds = ShutterPriority.available(minNs = 10_000L, maxNs = 300_000_000L)
        assertEquals(ShutterSpeed.Auto, speeds.first())
        assertFalse(ShutterSpeed.S1 in speeds)
        assertFalse(ShutterSpeed.S2 in speeds)
        assertTrue(ShutterSpeed.S4 in speeds)
        assertTrue(ShutterSpeed.S1000 in speeds)
        // A camera that doesn't say gets every speed.
        assertEquals(ShutterSpeed.entries, ShutterPriority.available(0L, 0L))
        // And a speed outside the range is held at its edge.
        assertEquals(300_000_000L, ShutterPriority.timeFor(ShutterSpeed.S1, 10_000L, 300_000_000L))
        assertEquals(125_000_000L, ShutterPriority.timeFor(ShutterSpeed.S8, 10_000L, 300_000_000L))
        assertEquals(1_000_000_000L, ShutterPriority.timeFor(ShutterSpeed.S1, 0L, 0L))
    }

    @Test
    fun speedsAreFullStopsSlowestFirstLabelledAsTheCameraReadsThem() {
        val speeds = ShutterSpeed.entries.drop(1)
        for ((slower, faster) in speeds.zipWithNext()) {
            val ratio = slower.ns.toDouble() / faster.ns
            assertTrue("${slower.label} to ${faster.label}: $ratio", ratio in 1.8..2.2)
        }
        for (s in speeds) assertEquals(s.label, formatShutter(s.ns))
    }

    @Test
    fun burstsInShutterPriorityKeepOnlyTheFramesAtTheChosenSpeed() {
        val goodLight = CameraController.hdrBurstPlan(t0 = 4_000_000L, iso0 = 100)
        assertEquals(listOf(0, 0), ShutterPriority.burstPlan(goodLight).map { it.first })
        val dim = CameraController.hdrBurstPlan(t0 = 66_666_667L, iso0 = 3200)
        assertEquals(listOf(0, 0, 0), ShutterPriority.burstPlan(dim).map { it.first })
        // The frames keep their file names, so the first is still the shot's raw.dng.
        assertEquals(listOf("", "stack-2", "stack-3"), ShutterPriority.burstPlan(dim).map { it.second })
    }
}
