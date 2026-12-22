package app.silvr.camera

/** Self-timer and interval shooting modes surfaced in the camera top bar. */
enum class TimerMode(val label: String, val delaySeconds: Int) {
    Off("OFF", 0),
    ThreeSeconds("3s", 3),
    TenSeconds("10s", 10),
    Interval("INT", 0);

    fun next(): TimerMode = entries[(ordinal + 1) % entries.size]
}

/** Multi-frame capture strategy when RAW HDR is enabled. */
enum class CaptureStackMode(val badge: String, val label: String) {
    /** Automatically brackets (-2/0/+2 EV) in good light or stacks 4 frames in dim light. */
    AutoHdr("HDR", "RAW HDR"),
    /** Always takes 4 aligned frames at metered exposure for noise reduction on demand. */
    NightStack("NIGHT", "Night Stack"),
}

/** Pure timer & interval sequence rules shared between UI timers and unit tests. */
object CaptureSequencer {
    val INTERVAL_SECOND_CHOICES = listOf(3, 5, 10)
    val INTERVAL_SHOT_CHOICES = listOf(3, 5, 10, 0)

    fun initialCountdownSeconds(mode: TimerMode, intervalSeconds: Int): Int = when (mode) {
        TimerMode.Off -> 0
        TimerMode.ThreeSeconds, TimerMode.TenSeconds -> mode.delaySeconds
        TimerMode.Interval -> intervalSeconds.coerceAtLeast(1)
    }

    fun hasMoreShots(completedShots: Int, targetShots: Int): Boolean =
        targetShots <= 0 || completedShots < targetShots

    fun isFinalWarningSecond(secondsRemaining: Int): Boolean = secondsRemaining in 1..3

    fun formatIntervalTarget(targetShots: Int): String = if (targetShots <= 0) "∞" else targetShots.toString()
}
