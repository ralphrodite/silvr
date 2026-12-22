package app.silvr.gl

import kotlin.math.ceil

/**
 * One recording's frame counts and times, per window (for the once-a-second log line) and for the
 * whole run. Dropped frames are read from the sensor timestamps: a gap of more than 1.5 frame
 * times counts the frames that should have filled it. Fed from one thread only.
 */
internal class FrameStats(fps: Int) {
    private val frameNs = 1_000_000_000L / fps.coerceAtLeast(1)
    private var lastTimestampNs = -1L

    private val total = Bucket()
    private var window = Bucket()

    /** A camera frame with sensor timestamp [timestampNs] arrived. */
    fun onCameraFrame(timestampNs: Long) {
        if (lastTimestampNs >= 0) {
            val gap = timestampNs - lastTimestampNs
            if (gap > frameNs * 3 / 2) {
                val missed = ((gap + frameNs / 2) / frameNs - 1).toInt()
                total.dropped += missed
                window.dropped += missed
            }
        }
        lastTimestampNs = timestampNs
        total.camera++
        window.camera++
    }

    /** The render thread spent [ns] on a frame (latch, film pass, encoder swap). */
    fun onRendered(ns: Long) {
        val ms = ns / 1e6f
        total.renderMs += ms
        window.renderMs += ms
    }

    /** The GPU spent [ns] on a frame's film pass. */
    fun onGpu(ns: Long) {
        val ms = ns / 1e6f
        total.gpuMs += ms
        window.gpuMs += ms
    }

    /** The window since the last call, then a fresh one. */
    fun takeWindow(): Summary = window.summary().also { window = Bucket() }

    /** The whole run so far. */
    fun total(): Summary = total.summary()

    data class Summary(
        val camera: Int,
        val dropped: Int,
        val renderP50: Float,
        val renderP99: Float,
        val gpuP50: Float,
        val gpuP99: Float,
        val gpuSamples: Int,
    ) {
        /** Dropped frames as a percentage of the frames the camera should have delivered. */
        val droppedPercent: Float get() = if (camera + dropped == 0) 0f else 100f * dropped / (camera + dropped)
    }

    private class Bucket {
        var camera = 0
        var dropped = 0
        val renderMs = ArrayList<Float>()
        val gpuMs = ArrayList<Float>()

        fun summary() = Summary(
            camera, dropped,
            percentile(renderMs, 50f), percentile(renderMs, 99f),
            percentile(gpuMs, 50f), percentile(gpuMs, 99f), gpuMs.size,
        )
    }

    companion object {
        /** The nearest-rank [p]th percentile of [values]; 0 when empty. */
        fun percentile(values: List<Float>, p: Float): Float {
            if (values.isEmpty()) return 0f
            val sorted = values.sorted()
            val rank = ceil(p / 100f * sorted.size).toInt().coerceIn(1, sorted.size)
            return sorted[rank - 1]
        }
    }
}
