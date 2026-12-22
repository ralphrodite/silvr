package app.silvr.camera

import android.view.OrientationEventListener
import android.view.Surface
import kotlin.math.abs

/** Result of evaluating one raw accelerometer orientation reading. */
data class OrientationUpdate(
    val rotationDegrees: Int,
    val changed: Boolean,
    val tiltDegrees: Float?,
)

/** Maps UI-locked clockwise device rotation degrees (0, 90, 180, 270) to CameraX [Surface] rotation. */
fun toSurfaceRotation(snappedDegrees: Int): Int = when (snappedDegrees) {
    90 -> Surface.ROTATION_270
    180 -> Surface.ROTATION_180
    270 -> Surface.ROTATION_90
    else -> Surface.ROTATION_0
}

/** Inverse of [toSurfaceRotation]: maps CameraX/Camera2 [Surface] rotation back to clockwise device degrees. */
fun fromSurfaceRotation(surfaceRotation: Int): Int = when (surfaceRotation) {
    Surface.ROTATION_270 -> 90
    Surface.ROTATION_180 -> 180
    Surface.ROTATION_90 -> 270
    else -> 0
}

/**
 * Stabilizes raw accelerometer orientation samples so brief wrist tilts right before placing
 * the phone flat ([OrientationEventListener.ORIENTATION_UNKNOWN]) cannot latch a wrong
 * landscape rotation onto a portrait shot.
 *
 * Requires both angular hysteresis ([hysteresisDeg] beyond the 45° cardinal midpoint) and
 * continuous [dwellMs] hold in the new zone before switching away from [confirmedDegrees].
 */
class OrientationTracker(
    private val hysteresisDeg: Int = DEFAULT_HYSTERESIS_DEG,
    private val dwellMs: Long = DEFAULT_DWELL_MS,
) {
    var confirmedDegrees: Int = 0
        private set

    private var pendingDegrees: Int? = null
    private var pendingSinceMs: Long = 0L

    fun onSample(degrees: Int, nowMs: Long): OrientationUpdate {
        if (degrees == OrientationEventListener.ORIENTATION_UNKNOWN) {
            pendingDegrees = null
            return OrientationUpdate(confirmedDegrees, changed = false, tiltDegrees = null)
        }

        val normalized = ((degrees % 360) + 360) % 360
        val stayThreshold = 45 + hysteresisDeg

        val changed = if (angularDistanceDeg(normalized, confirmedDegrees) <= stayThreshold) {
            pendingDegrees = null
            false
        } else {
            val candidate = nearestCardinal(normalized)
            if (candidate != pendingDegrees) {
                pendingDegrees = candidate
                pendingSinceMs = nowMs
                false
            } else if (nowMs - pendingSinceMs >= dwellMs) {
                confirmedDegrees = candidate
                pendingDegrees = null
                true
            } else {
                false
            }
        }

        val tilt = (((normalized - confirmedDegrees + 540) % 360) - 180).toFloat()
        return OrientationUpdate(confirmedDegrees, changed = changed, tiltDegrees = tilt)
    }

    fun reset(degrees: Int = 0) {
        confirmedDegrees = nearestCardinal(((degrees % 360) + 360) % 360)
        pendingDegrees = null
        pendingSinceMs = 0L
    }

    companion object {
        const val DEFAULT_HYSTERESIS_DEG = 15
        const val DEFAULT_DWELL_MS = 200L

        fun nearestCardinal(degrees: Int): Int = when (((degrees % 360) + 360) % 360) {
            in 45 until 135 -> 90
            in 135 until 225 -> 180
            in 225 until 315 -> 270
            else -> 0
        }

        fun angularDistanceDeg(a: Int, b: Int): Int = abs(((a - b + 540) % 360) - 180)
    }
}
