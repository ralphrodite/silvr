package app.silvr.gl

import android.content.Context
import android.opengl.EGLSurface
import android.util.Log
import app.silvr.camera.TestTelemetry
import java.util.Locale

/**
 * One adb video test recording, owned by the GL thread (`docs/plan-video-test.md`): the EGL
 * surface on the encoder's input, the frame counts and timings, and the once-a-second
 * `video test:` log line (tag `SilvrVideo`) with thermal state and bitrate.
 */
internal class VideoRecording(
    private val context: Context,
    private val egl: EglCore,
    val encoder: VideoEncoder,
    fps: Int,
    /** False for the control run: the camera's own image, no film pass. */
    val film: Boolean,
    private val label: String,
) {
    val surface: EGLSurface = egl.createWindowSurface(encoder.inputSurface)
    val width: Int get() = encoder.width
    val height: Int get() = encoder.height

    private val stats = FrameStats(fps)
    private val timer = GpuTimer.createIfSupported()
    private val telemetry = TestTelemetry(context)
    private val startNs = System.nanoTime()
    private var lastLogNs = startNs
    private var lastBytes = 0L
    private var lastEncoded = 0
    private var maxThermal = 0
    private val batteryStartC = telemetry.batteryCelsius()
    private var skippedNoFilm = 0

    init {
        Log.i(
            TAG,
            "video test $label start: ${width}x$height, film=$film, encoder ${encoder.codecName}, " +
                "recordable EGL=${egl.recordable}, GPU timer=${if (timer != null) "GL_EXT_disjoint_timer_query" else "unavailable (render-thread time only)"}, " +
                "battery ${fmt(batteryStartC)} °C, file ${encoder.file?.path}",
        )
    }

    fun onCameraFrame(timestampNs: Long) = stats.onCameraFrame(timestampNs)

    /** A frame arrived before the film's stock or LUT was ready, so it wasn't recorded. */
    fun onSkipped() {
        skippedNoFilm++
    }

    fun beginGpu() {
        timer?.poll { stats.onGpu(it) }
        timer?.begin()
    }

    fun endGpu() {
        timer?.end()
    }

    fun onRendered(ns: Long) {
        stats.onRendered(ns)
        val now = System.nanoTime()
        if (now - lastLogNs >= LOG_INTERVAL_NS) logWindow(now)
    }

    private fun logWindow(now: Long) {
        val w = stats.takeWindow()
        val seconds = (now - lastLogNs) / 1e9
        val bytes = encoder.bytes
        val encoded = encoder.frames
        val mbps = (bytes - lastBytes) * 8 / seconds / 1e6
        val thermal = telemetry.thermalStatus()
        maxThermal = maxOf(maxThermal, thermal)
        val headroom = telemetry.headroom()
        Log.i(
            TAG,
            "video test $label: t=${(now - startNs) / 1_000_000_000L}s camera ${w.camera} dropped ${w.dropped} " +
                "encoded ${encoded - lastEncoded} | render p50 ${fmt(w.renderP50)} p99 ${fmt(w.renderP99)} ms | " +
                "gpu ${gpuText(w)} | thermal $thermal headroom ${headroom?.let { fmt(it) } ?: "?"} " +
                "battery ${fmt(telemetry.batteryCelsius())} °C | ${fmt(mbps)} Mbps",
        )
        lastLogNs = now
        lastBytes = bytes
        lastEncoded = encoded
    }

    /** The whole run in one line, for the end of the test. */
    fun summary(): String {
        val t = stats.total()
        val seconds = (System.nanoTime() - startNs) / 1e9
        val thermal = telemetry.thermalStatus()
        maxThermal = maxOf(maxThermal, thermal)
        return "video test $label summary: ${fmt(seconds)} s, camera ${t.camera} frames, dropped ${t.dropped} " +
            "(${fmt(t.droppedPercent)}%), encoded ${encoder.frames}, not recorded (film not ready) $skippedNoFilm | " +
            "render p50 ${fmt(t.renderP50)} p99 ${fmt(t.renderP99)} ms | gpu ${gpuText(t)} | " +
            "thermal now $thermal, max $maxThermal | battery ${fmt(batteryStartC)} → ${fmt(telemetry.batteryCelsius())} °C | " +
            "${fmt(encoder.bytes * 8 / seconds / 1e6)} Mbps average, film=$film"
    }

    private fun gpuText(s: FrameStats.Summary): String = when {
        timer == null -> "n/a"
        s.gpuSamples == 0 -> "no samples"
        else -> "p50 ${fmt(s.gpuP50)} p99 ${fmt(s.gpuP99)} ms (${s.gpuSamples} samples, ${timer.skipped} skipped)"
    }

    /** Releases the encoder's EGL surface. Leaves no surface current: the caller makes one current again. */
    fun release() {
        timer?.release()
        egl.releaseSurface(surface)
    }

    private companion object {
        const val TAG = "SilvrVideo"
        const val LOG_INTERVAL_NS = 1_000_000_000L

        fun fmt(v: Float): String = String.format(Locale.US, "%.1f", v)
        fun fmt(v: Double): String = String.format(Locale.US, "%.1f", v)
    }
}
