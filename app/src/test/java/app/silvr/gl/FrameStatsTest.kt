package app.silvr.gl

import org.junit.Assert.assertEquals
import org.junit.Test

/** The video test counts dropped frames from sensor timestamps and reports render percentiles. */
class FrameStatsTest {
    private val frame30 = 33_333_333L

    @Test
    fun evenFramesDropNothing() {
        val stats = FrameStats(30)
        repeat(90) { stats.onCameraFrame(1_000_000_000L + it * frame30) }
        val total = stats.total()
        assertEquals(90, total.camera)
        assertEquals(0, total.dropped)
        assertEquals(0f, total.droppedPercent, 0f)
    }

    @Test
    fun aGapCountsTheFramesThatShouldHaveFilledIt() {
        val stats = FrameStats(30)
        stats.onCameraFrame(0L)
        stats.onCameraFrame(frame30)
        stats.onCameraFrame(3 * frame30) // one missing
        stats.onCameraFrame(6 * frame30) // two missing
        stats.onCameraFrame(7 * frame30 + frame30 / 3) // late, but under 1.5 frames: none missing
        val total = stats.total()
        assertEquals(5, total.camera)
        assertEquals(3, total.dropped)
        assertEquals(37.5f, total.droppedPercent, 0.01f)
    }

    @Test
    fun theWindowResetsButTheTotalKeepsCounting() {
        val stats = FrameStats(24)
        repeat(24) { stats.onCameraFrame(it * 41_666_667L) }
        assertEquals(24, stats.takeWindow().camera)
        repeat(12) { stats.onCameraFrame((24 + it) * 41_666_667L) }
        assertEquals(12, stats.takeWindow().camera)
        assertEquals(36, stats.total().camera)
    }

    @Test
    fun percentilesUseTheNearestRank() {
        val values = (1..100).map { it.toFloat() }
        assertEquals(50f, FrameStats.percentile(values, 50f), 0f)
        assertEquals(99f, FrameStats.percentile(values, 99f), 0f)
        assertEquals(7f, FrameStats.percentile(listOf(7f), 99f), 0f)
        assertEquals(0f, FrameStats.percentile(emptyList(), 50f), 0f)
    }

    @Test
    fun renderAndGpuTimesAreReportedInMilliseconds() {
        val stats = FrameStats(30)
        stats.onRendered(9_000_000L)
        stats.onRendered(12_000_000L)
        stats.onGpu(6_500_000L)
        val w = stats.takeWindow()
        assertEquals(9f, w.renderP50, 0.001f)
        assertEquals(12f, w.renderP99, 0.001f)
        assertEquals(6.5f, w.gpuP50, 0.001f)
        assertEquals(1, w.gpuSamples)
    }
}
