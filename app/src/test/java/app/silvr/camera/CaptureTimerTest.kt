package app.silvr.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureTimerTest {

    @Test
    fun timerModesCycleDeterministically() {
        assertEquals(TimerMode.ThreeSeconds, TimerMode.Off.next())
        assertEquals(TimerMode.TenSeconds, TimerMode.ThreeSeconds.next())
        assertEquals(TimerMode.Interval, TimerMode.TenSeconds.next())
        assertEquals(TimerMode.Off, TimerMode.Interval.next())
    }

    @Test
    fun sequencerComputesInitialCountdownAndIntervalLimits() {
        assertEquals(0, CaptureSequencer.initialCountdownSeconds(TimerMode.Off, intervalSeconds = 5))
        assertEquals(3, CaptureSequencer.initialCountdownSeconds(TimerMode.ThreeSeconds, intervalSeconds = 10))
        assertEquals(10, CaptureSequencer.initialCountdownSeconds(TimerMode.TenSeconds, intervalSeconds = 3))
        assertEquals(5, CaptureSequencer.initialCountdownSeconds(TimerMode.Interval, intervalSeconds = 5))
        assertEquals(1, CaptureSequencer.initialCountdownSeconds(TimerMode.Interval, intervalSeconds = 0))

        assertTrue(CaptureSequencer.hasMoreShots(completedShots = 0, targetShots = 3))
        assertTrue(CaptureSequencer.hasMoreShots(completedShots = 2, targetShots = 3))
        assertFalse(CaptureSequencer.hasMoreShots(completedShots = 3, targetShots = 3))

        // Unlimited target (0) continues indefinitely until cancelled.
        assertTrue(CaptureSequencer.hasMoreShots(completedShots = 999, targetShots = 0))
        assertEquals("∞", CaptureSequencer.formatIntervalTarget(0))
        assertEquals("5", CaptureSequencer.formatIntervalTarget(5))
    }

    @Test
    fun warningSecondsMatchFinalThreeSeconds() {
        assertFalse(CaptureSequencer.isFinalWarningSecond(0))
        assertTrue(CaptureSequencer.isFinalWarningSecond(1))
        assertTrue(CaptureSequencer.isFinalWarningSecond(2))
        assertTrue(CaptureSequencer.isFinalWarningSecond(3))
        assertFalse(CaptureSequencer.isFinalWarningSecond(4))
    }
}
