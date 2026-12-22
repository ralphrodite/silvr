package app.silvr.camera

import android.view.OrientationEventListener
import android.view.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OrientationPolicyTest {
    @Test
    fun portraitRemainsStableAcrossSmallTiltsAndWrapAround() {
        val tracker = OrientationTracker(hysteresisDeg = 15, dwellMs = 200L)

        val u1 = tracker.onSample(12, nowMs = 100L)
        assertEquals(0, u1.rotationDegrees)
        assertFalse(u1.changed)
        assertEquals(12f, u1.tiltDegrees!!, 0.01f)

        val u2 = tracker.onSample(348, nowMs = 300L)
        assertEquals(0, u2.rotationDegrees)
        assertFalse(u2.changed)
        assertEquals(-12f, u2.tiltDegrees!!, 0.01f)
    }

    @Test
    fun fiftyDegreeWristWobbleDoesNotFlipPortraitEvenWhenSustained() {
        val tracker = OrientationTracker(hysteresisDeg = 15, dwellMs = 200L)

        // 50° is past the raw 45° boundary, but within the 60° hysteresis keep-zone around portrait.
        val u1 = tracker.onSample(50, nowMs = 0L)
        val u2 = tracker.onSample(55, nowMs = 500L)

        assertEquals(0, u1.rotationDegrees)
        assertEquals(0, u2.rotationDegrees)
        assertFalse(u2.changed)
    }

    @Test
    fun sustainedLandscapeSwitchCommitsAfterDwellPeriod() {
        val tracker = OrientationTracker(hysteresisDeg = 15, dwellMs = 200L)

        val first = tracker.onSample(88, nowMs = 1_000L)
        assertEquals(0, first.rotationDegrees)
        assertFalse(first.changed)

        val beforeDwell = tracker.onSample(91, nowMs = 1_199L)
        assertEquals(0, beforeDwell.rotationDegrees)
        assertFalse(beforeDwell.changed)

        val atDwell = tracker.onSample(92, nowMs = 1_200L)
        assertEquals(90, atDwell.rotationDegrees)
        assertTrue(atDwell.changed)
        assertEquals(2f, atDwell.tiltDegrees!!, 0.01f)
    }

    @Test
    fun quickWristTipBeforeFlatDeskDoesNotLatchLandscape() {
        val tracker = OrientationTracker(hysteresisDeg = 15, dwellMs = 200L)

        // Simulate laying the phone onto a desk: momentary 78° spike right before ORIENTATION_UNKNOWN.
        val tip = tracker.onSample(78, nowMs = 2_000L)
        assertEquals(0, tip.rotationDegrees)
        assertFalse(tip.changed)

        val flat = tracker.onSample(OrientationEventListener.ORIENTATION_UNKNOWN, nowMs = 2_120L)
        assertEquals(0, flat.rotationDegrees)
        assertFalse(flat.changed)
        assertNull(flat.tiltDegrees)

        // Following wobble back within threshold stays portrait and cannot resurrect old pending state.
        val next = tracker.onSample(80, nowMs = 2_300L)
        assertEquals(0, next.rotationDegrees)
        assertFalse(next.changed)
    }

    @Test
    fun sustainedLandscapeRetainedWhenLaidFlat() {
        val tracker = OrientationTracker(hysteresisDeg = 15, dwellMs = 200L)

        tracker.onSample(270, nowMs = 0L)
        val committed = tracker.onSample(268, nowMs = 250L)
        assertEquals(270, committed.rotationDegrees)
        assertTrue(committed.changed)

        val flat = tracker.onSample(OrientationEventListener.ORIENTATION_UNKNOWN, nowMs = 400L)
        assertEquals(270, flat.rotationDegrees)
        assertFalse(flat.changed)
        assertNull(flat.tiltDegrees)
    }

    @Test
    fun toSurfaceRotationMapsClockwiseDeviceDegreesCorrectly() {
        assertEquals(Surface.ROTATION_0, toSurfaceRotation(0))
        assertEquals(Surface.ROTATION_270, toSurfaceRotation(90))
        assertEquals(Surface.ROTATION_180, toSurfaceRotation(180))
        assertEquals(Surface.ROTATION_90, toSurfaceRotation(270))
        assertEquals(Surface.ROTATION_0, toSurfaceRotation(45))
    }

    @Test
    fun fromSurfaceRotationRoundTripsAllCardinals() {
        for (deg in listOf(0, 90, 180, 270)) {
            assertEquals(deg, fromSurfaceRotation(toSurfaceRotation(deg)))
        }
        assertEquals(0, fromSurfaceRotation(-1))
    }
}
