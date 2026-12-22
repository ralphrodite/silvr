package app.silvr.camera

import android.hardware.camera2.CameraCharacteristics
import android.media.AudioTimestamp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioSyncTest {

    @Test
    fun mapsCameraTimestampSourceToMatchingAudioTimebase() {
        assertEquals(
            AudioTimestamp.TIMEBASE_BOOTTIME,
            AudioSync.timebaseForCameraTimestampSource(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME),
        )
        assertEquals(
            AudioTimestamp.TIMEBASE_MONOTONIC,
            AudioSync.timebaseForCameraTimestampSource(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN),
        )
        assertEquals(AudioTimestamp.TIMEBASE_MONOTONIC, AudioSync.timebaseForCameraTimestampSource(null))
    }

    @Test
    fun extrapolatesSampleZeroWithoutOverflowOnMultiHourRecordings() {
        // 1 second (48,000 frames) at t = 10_000_000_000 ns -> sample 0 at 9_000_000_000 ns.
        assertEquals(
            9_000_000_000L,
            AudioSync.extrapolateSampleZeroNs(framePosition = 48_000L, frameTimeNs = 10_000_000_000L),
        )
        // 10 hours (1,728,000,000 frames) would overflow naive framePosition * 1e9 if > ~9.2e9 frames;
        // verify 100 hours stays exact without overflow.
        val hundredHoursFrames = 48_000L * 3600L * 100L
        val hundredHoursNs = 3600L * 100L * 1_000_000_000L
        val baseNs = 5_000_000_000_000L
        assertEquals(
            baseNs,
            AudioSync.extrapolateSampleZeroNs(hundredHoursFrames, baseNs + hundredHoursNs),
        )
    }

    @Test
    fun computesFrameAlignedLeadingTrimAndSilencePadding() {
        // Audio started 50 ms BEFORE video frame 0 -> trim 2400 frames = 9600 bytes.
        val early = AudioSync.alignmentFor(audioStartNs = 1_000_000_000L, firstVideoFrameNs = 1_050_000_000L)
        assertEquals(2400L * AudioSync.FRAME_BYTES, early.trimLeadingBytes)
        assertEquals(0L, early.prependSilenceBytes)

        // Audio started 25 ms AFTER video frame 0 -> prepend 1200 frames = 4800 bytes of silence.
        val late = AudioSync.alignmentFor(audioStartNs = 1_025_000_000L, firstVideoFrameNs = 1_000_000_000L)
        assertEquals(0L, late.trimLeadingBytes)
        assertEquals(1200L * AudioSync.FRAME_BYTES, late.prependSilenceBytes)

        // Exact sync -> zero trim and zero pad.
        val exact = AudioSync.alignmentFor(1_000_000_000L, 1_000_000_000L)
        assertEquals(AudioSync.Alignment(0L, 0L), exact)

        // Missing or implausible (>5 s) clock offset falls back safely to zero alignment.
        assertEquals(AudioSync.Alignment(0L, 0L), AudioSync.alignmentFor(null, 1_000_000_000L))
        assertEquals(AudioSync.Alignment(0L, 0L), AudioSync.alignmentFor(1_000_000_000L, 20_000_000_000L))
    }

    @Test
    fun bytesForDurationAlignsToStereoFrameSize() {
        assertEquals(AudioSync.BYTES_PER_SECOND.toLong(), AudioSync.bytesForDurationNs(1_000_000_000L))
        val odd = AudioSync.bytesForDurationNs(41_666_667L) // 1 frame at 24 fps -> 2000 samples = 8000 bytes
        assertEquals(0L, odd % AudioSync.FRAME_BYTES)
        assertEquals(8000L, odd)
        assertEquals(0L, AudioSync.bytesForDurationNs(-10L))
    }

    @Test
    fun theMicsRateOnTheCameraClockComesFromTwoTimestampsFarApart() {
        // 100 ppm fast: 480_048 frames in 10 s of camera time.
        val rate = AudioSync.measuredRateHz(48_000L, 1_000_000_000L, 48_000L + 480_048L, 11_000_000_000L)
        assertEquals(48_004.8, rate!!, 1e-6)
        // Too close together to tell drift from jitter.
        assertNull(AudioSync.measuredRateHz(0L, 0L, 48_000L, 1_000_000_000L))
        // Out of order, or no frames between them.
        assertNull(AudioSync.measuredRateHz(48_000L, 11_000_000_000L, 0L, 1_000_000_000L))
        assertNull(AudioSync.measuredRateHz(48_000L, 0L, 48_000L, 20_000_000_000L))
        // 2 % off is a bad timestamp, not a crystal's drift.
        assertNull(AudioSync.measuredRateHz(0L, 0L, 489_600L, 10_000_000_000L))
    }

    @Test
    fun shortClipsCopyTheRecordingAndLongDriftingOnesAreResampled() {
        val start = 1_000_000_000L
        val video = 1_050_000_000L // sound began 50 ms before frame 0: 2400 frames to trim
        // Unknown rate, or drift under 5 ms over the clip: an exact copy after alignmentFor's trim.
        assertEquals(AudioSync.Timeline(2400.0, 1.0), AudioSync.timelineFor(start, video, null, 600_000_000_000L))
        val tenSeconds = 10_000_000_000L
        assertEquals(AudioSync.Timeline(2400.0, 1.0), AudioSync.timelineFor(start, video, 48_004.8, tenSeconds))
        // Sound that began after frame 0 starts with silence (a negative start).
        assertEquals(AudioSync.Timeline(-1200.0, 1.0), AudioSync.timelineFor(1_025_000_000L, 1_000_000_000L, null, tenSeconds))

        // 100 ppm over 10 minutes moves the sound 60 ms: resample from the mic's real rate.
        val tenMinutes = 600_000_000_000L
        val drifting = AudioSync.timelineFor(start, video, 48_004.8, tenMinutes)
        assertEquals(48_004.8 / 48_000.0, drifting.step, 1e-12)
        assertEquals("50 ms of the mic's own frames", 0.05 * 48_004.8, drifting.startFrame, 1e-6)
        // An implausible rate is ignored rather than trusted.
        assertEquals(AudioSync.Timeline(2400.0, 1.0), AudioSync.timelineFor(start, video, 60_000.0, tenMinutes))
        // Without both clocks the drift is still corrected, from sample 0.
        assertEquals(AudioSync.Timeline(0.0, 48_004.8 / 48_000.0), AudioSync.timelineFor(null, video, 48_004.8, tenMinutes))
    }
}
