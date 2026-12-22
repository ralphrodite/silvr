package app.silvr.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Handheld long exposures (docs/plan-handheld-long-exposure.md): how a held speed is taken. */
class LongExposureTest {
    /** The POCO X7 Pro's shortest full-size RAW frame, 1/20 s. */
    private val poco = 50_000_000L

    @Test
    fun thePlansTableOnThePoco() {
        assertEquals(LongExposurePlan(1, ShutterSpeed.S15.ns), LongExposure.plan(ShutterSpeed.S15.ns, poco))
        assertEquals(LongExposurePlan(2, 62_500_000L), LongExposure.plan(ShutterSpeed.S8.ns, poco))
        assertEquals(LongExposurePlan(5, 50_000_000L), LongExposure.plan(ShutterSpeed.S4.ns, poco))
        assertEquals(LongExposurePlan(10, 50_000_000L), LongExposure.plan(ShutterSpeed.S2.ns, poco))
        assertEquals(LongExposurePlan(16, 62_500_000L), LongExposure.plan(ShutterSpeed.S1.ns, poco))
    }

    @Test
    fun fasterSpeedsStayOneFrame() {
        for (speed in listOf(ShutterSpeed.S30, ShutterSpeed.S60, ShutterSpeed.S1000)) {
            val plan = LongExposure.plan(speed.ns, poco)
            assertEquals(LongExposurePlan(1, speed.ns), plan)
            assertFalse(plan.stacked)
        }
        // Even on a camera that reads RAW out faster than the POCO: 1/15 s is sharp enough handheld.
        assertEquals(1, LongExposure.plan(ShutterSpeed.S15.ns, 20_000_000L).frames)
    }

    @Test
    fun noFrameIsShorterThanTheCamerasShortest() {
        // A camera that reads out a full RAW in 1/30 s takes 1/2 s as 15 frames of 1/30 s.
        assertEquals(LongExposurePlan(15, 33_333_333L), LongExposure.plan(ShutterSpeed.S2.ns, 33_333_333L))
        // A slow one, 1/8 s a RAW: 1/4 s is two frames of 1/8 s, and 1/8 s itself one frame.
        assertEquals(LongExposurePlan(2, 125_000_000L), LongExposure.plan(ShutterSpeed.S4.ns, 125_000_000L))
        assertEquals(1, LongExposure.plan(ShutterSpeed.S8.ns, 125_000_000L).frames)
        // A camera that doesn't say is taken to be as fast as the POCO.
        assertEquals(LongExposure.plan(ShutterSpeed.S2.ns, poco), LongExposure.plan(ShutterSpeed.S2.ns, 0L))
    }

    @Test
    fun framesAreNamedAndKnownByTheirNames() {
        assertEquals("", LongExposure.frameName(0))
        assertEquals("long-2", LongExposure.frameName(1))
        assertEquals("long-16", LongExposure.frameName(15))
        assertTrue(LongExposure.isLongExposure(listOf("long-2.dng", "long-3.dng")))
        assertFalse(LongExposure.isLongExposure(listOf("stack-2.dng", "stack-highlight-m2.dng")))
        assertFalse(LongExposure.isLongExposure(emptyList()))
    }
}
