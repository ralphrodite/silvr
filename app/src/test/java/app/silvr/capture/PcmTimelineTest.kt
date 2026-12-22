package app.silvr.capture

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/** A clip's sound read out on the video's clock: copied, trimmed, padded, or resampled for the mic's drift. */
class PcmTimelineTest {
    /** A mono recording whose sample k is [values]`[k]`, read [chunk] frames at a time. */
    private fun source(values: ShortArray, chunk: Int = Int.MAX_VALUE): PcmTimeline.Source {
        var pos = 0
        return PcmTimeline.Source { into, offset, frames ->
            val n = minOf(frames, chunk, values.size - pos)
            if (n <= 0) return@Source 0
            System.arraycopy(values, pos, into, offset, n)
            pos += n
            n
        }
    }

    private fun ramp(n: Int) = ShortArray(n) { it.toShort() }

    /** Every sample [timeline] gives, read up to [chunk] frames at a time. */
    private fun readAll(timeline: PcmTimeline, chunk: Int = 7, channels: Int = 1): ShortArray {
        val out = ArrayList<Short>()
        val buf = ShortArray(chunk * channels)
        while (true) {
            val n = timeline.read(buf, chunk)
            if (n <= 0) break
            for (i in 0 until n * channels) out += buf[i]
        }
        return out.toShortArray()
    }

    @Test
    fun anIntegralStartAndAStepOfOneCopyTheRecordingSampleForSample() {
        val pcm = ramp(100)
        val timeline = PcmTimeline(source(pcm, chunk = 13), 100, start = 0.0, step = 1.0, outputFrames = 100, channels = 1)
        assertArrayEquals(pcm, readAll(timeline))
        assertTrue(timeline.done)
    }

    @Test
    fun soundThatStartedBeforeTheVideoIsTrimmed() {
        val timeline = PcmTimeline(source(ramp(100)), 100, start = 30.0, step = 1.0, outputFrames = 10, channels = 1)
        assertArrayEquals(ShortArray(10) { (30 + it).toShort() }, readAll(timeline))
    }

    @Test
    fun aLongTrimSkipsAheadPastSeveralWindows() {
        val n = PcmTimeline.WINDOW_FRAMES * 3
        val values = ShortArray(n) { (it % 30_000).toShort() }
        val start = PcmTimeline.WINDOW_FRAMES * 2 + 5
        val timeline = PcmTimeline(source(values, chunk = 1000), n.toLong(), start = start.toDouble(), step = 1.0, outputFrames = 4, channels = 1)
        assertArrayEquals(ShortArray(4) { values[start + it] }, readAll(timeline))
    }

    @Test
    fun soundThatStartedAfterTheVideoIsPaddedWithSilence() {
        val timeline = PcmTimeline(source(shortArrayOf(5, 6, 7)), 3, start = -2.0, step = 1.0, outputFrames = 5, channels = 1)
        assertArrayEquals(shortArrayOf(0, 0, 5, 6, 7), readAll(timeline))
    }

    @Test
    fun theTrackEndsWithTheVideoOrWithTheRecordingWhicheverIsFirst() {
        val byVideo = PcmTimeline(source(ramp(50)), 50, start = 0.0, step = 1.0, outputFrames = 20, channels = 1)
        assertEquals(20, readAll(byVideo).size)
        val byRecording = PcmTimeline(source(ramp(50)), 50, start = 0.0, step = 1.0, outputFrames = 80, channels = 1)
        assertEquals(50, readAll(byRecording).size)
    }

    @Test
    fun aRecordingShorterThanItsFileSaidEndsWhereTheDataDoes() {
        // The file claims 40 frames but holds 25 (a recording cut off by the app dying).
        val timeline = PcmTimeline(source(ramp(25)), 40, start = 0.0, step = 1.0, outputFrames = 40, channels = 1)
        assertArrayEquals(ramp(25), readAll(timeline))
        assertTrue(timeline.done)
    }

    @Test
    fun stereoFramesStayInterleaved() {
        val pcm = shortArrayOf(1, -1, 2, -2, 3, -3, 4, -4)
        val timeline = PcmTimeline(source(pcm), 4, start = 1.0, step = 1.0, outputFrames = 3, channels = 2)
        assertArrayEquals(shortArrayOf(2, -2, 3, -3, 4, -4), readAll(timeline, chunk = 2, channels = 2))
    }

    @Test
    fun aDriftingMicIsResampledOntoTheVideosClock() {
        // A mic running 100 ppm fast: a 1 kHz tone recorded at 48004.8 Hz must come out at 1 kHz on 48 kHz.
        val recordedRate = 48_004.8
        val n = 48_000 * 2
        val tone = ShortArray(n) { (10_000 * sin(2 * Math.PI * 1000.0 * it / recordedRate)).roundToInt().toShort() }
        val step = recordedRate / 48_000.0
        val out = readAll(PcmTimeline(source(tone, chunk = 999), n.toLong(), start = 0.0, step = step, outputFrames = 90_000, channels = 1), chunk = 4096)
        assertEquals(90_000, out.size)
        var worst = 0.0
        for (j in out.indices) {
            val expected = 10_000 * sin(2 * Math.PI * 1000.0 * j / 48_000.0)
            worst = maxOf(worst, abs(out[j] - expected))
        }
        assertTrue("Catmull-Rom keeps a 1 kHz tone within 0.2 % after 1.9 s of drift; worst error $worst", worst < 20.0)
    }

    @Test
    fun catmullRomPassesThroughItsPointsAndClampsTo16Bits() {
        assertEquals(100.toShort(), PcmTimeline.catmullRom(0, 100, 200, 300, 0.0))
        assertEquals(150.toShort(), PcmTimeline.catmullRom(0, 100, 200, 300, 0.5))
        assertEquals(Short.MAX_VALUE, PcmTimeline.catmullRom(-32768, 32767, 32767, -32768, 0.5))
    }

    @Test
    fun theStreamSourceReadsLittleEndianFrames() {
        val bytes = byteArrayOf(0x01, 0x00, 0xFF.toByte(), 0xFF.toByte(), 0x00, 0x80.toByte(), 0x34, 0x12)
        val src = PcmTimeline.streamSource(ByteArrayInputStream(bytes), channels = 2)
        val into = ShortArray(4)
        assertEquals(2, src.read(into, 0, 4))
        assertArrayEquals(shortArrayOf(1, -1, Short.MIN_VALUE, 0x1234), into)
        assertEquals(0, src.read(into, 0, 4))
    }
}
