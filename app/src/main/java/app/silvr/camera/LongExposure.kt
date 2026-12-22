package app.silvr.camera

/**
 * A held shutter speed taken as [frames] frames of [frameNs] each, back to back
 * (docs/plan-handheld-long-exposure.md). One frame is the held speed itself.
 */
data class LongExposurePlan(val frames: Int, val frameNs: Long) {
    /** Whether the speed is taken as a run of short frames, lined up and added in negs. */
    val stacked: Boolean get() = frames > 1
}

/**
 * Handheld long exposures (docs/plan-handheld-long-exposure.md): a slow held speed is taken as a
 * run of short frames that together last the chosen time. negs lines each up with the first by
 * one shift, the hand's movement, and adds them all, so whatever stood still is sharp and whatever
 * moved blurs over the whole time.
 */
internal object LongExposure {
    /** Most frames in one long exposure: 1 s on the POCO is 16 frames of 1/16 s. */
    const val MAX_FRAMES = 16

    /**
     * When the camera doesn't say how soon one full-size RAW can follow another: 1/20 s, the
     * POCO X7 Pro's (`availableMinFrameDurations`).
     */
    const val FALLBACK_SHORTEST_FRAME_NS = 50_000_000L

    /** The burst's frames after the first are `long-2.dng`, `long-3.dng`…, beside raw.dng. */
    const val FRAME_PREFIX = "long-"

    /** Frames of a long exposure kept in `cache/last-burst` for replaying merges: 100 MB, not 400. */
    const val KEPT_FRAMES = 4

    /**
     * How [timeNs] is taken with RAW bound, given [shortestFrameNs], the camera's shortest
     * full-size RAW frame (0 when it doesn't say). A held speed up to 1/15 s stays one frame, as
     * sharp handheld as a frame gets ([ShutterSpeed.S15]; the slow-shutter warning for bursts
     * starts past it). A slower one becomes `min(16, floor(T / shortest))` frames of `T / frames`:
     * no frame is shorter than the camera's shortest, so each follows the one before with no gap
     * and a light trail stays unbroken.
     */
    fun plan(timeNs: Long, shortestFrameNs: Long): LongExposurePlan {
        if (timeNs <= ShutterSpeed.S15.ns) return LongExposurePlan(1, timeNs)
        val shortest = if (shortestFrameNs > 0L) shortestFrameNs else FALLBACK_SHORTEST_FRAME_NS
        val frames = (timeNs / shortest).coerceIn(1L, MAX_FRAMES.toLong()).toInt()
        return LongExposurePlan(frames, timeNs / frames)
    }

    /** The name of frame [index] (from 0) of a long exposure's burst: "" for raw.dng, then long-2…. */
    fun frameName(index: Int): String = if (index == 0) "" else "$FRAME_PREFIX${index + 1}"

    /** Whether a shot's [brackets] (file names, as in shot.json) are a long exposure's frames. */
    fun isLongExposure(brackets: List<String>): Boolean =
        brackets.isNotEmpty() && brackets.all { it.startsWith(FRAME_PREFIX) }
}
