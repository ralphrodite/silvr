package app.silvr.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Pure timestamp and PCM alignment math shared between [AudioClipRecorder] (capture time) and
 * [app.silvr.capture.ClipDeveloper] (develop/mux time).
 */
object AudioSync {
    const val SAMPLE_RATE = 48_000
    const val CHANNEL_COUNT = 2
    const val BYTES_PER_SAMPLE = 2
    const val FRAME_BYTES = CHANNEL_COUNT * BYTES_PER_SAMPLE
    const val BYTES_PER_SECOND = SAMPLE_RATE * FRAME_BYTES

    /**
     * Rejects implausible clock-domain mismatches (e.g. a HAL reporting a broken epoch) rather
     * than trimming the whole track or allocating gigabytes of silence.
     */
    const val MAX_PLAUSIBLE_OFFSET_NS = 5_000_000_000L

    /**
     * Maps Camera2's `SENSOR_INFO_TIMESTAMP_SOURCE` to the matching [AudioTimestamp] timebase so
     * audio sample 0 and video frame 0 live on the exact same monotonic clock.
     */
    fun timebaseForCameraTimestampSource(timestampSource: Int?): Int =
        if (timestampSource == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME) {
            AudioTimestamp.TIMEBASE_BOOTTIME
        } else {
            AudioTimestamp.TIMEBASE_MONOTONIC
        }

    /**
     * Extrapolates the timestamp of PCM sample 0 from an [AudioRecord.getTimestamp] anchor
     * `(framePosition, frameTimeNs)` without 64-bit multiplication overflow on long recordings.
     */
    fun extrapolateSampleZeroNs(
        framePosition: Long,
        frameTimeNs: Long,
        sampleRate: Int = SAMPLE_RATE,
    ): Long {
        val safeRate = sampleRate.coerceAtLeast(1).toLong()
        val safePos = framePosition.coerceAtLeast(0L)
        val wholeSecondsNs = (safePos / safeRate) * 1_000_000_000L
        val remSamplesNs = ((safePos % safeRate) * 1_000_000_000L) / safeRate
        return frameTimeNs - (wholeSecondsNs + remSamplesNs)
    }

    /**
     * How to align raw PCM bytes to video frame 0 (`firstVideoFrameNs`):
     * - [trimLeadingBytes] > 0: audio started before frame 0; skip this many leading PCM bytes.
     * - [prependSilenceBytes] > 0: audio started after frame 0; prepend this many zero PCM bytes.
     * Both values are always exact multiples of [FRAME_BYTES] (4 bytes for 16-bit stereo).
     */
    data class Alignment(
        val trimLeadingBytes: Long = 0L,
        val prependSilenceBytes: Long = 0L,
    )

    fun alignmentFor(
        audioStartNs: Long?,
        firstVideoFrameNs: Long?,
        sampleRate: Int = SAMPLE_RATE,
        frameBytes: Int = FRAME_BYTES,
    ): Alignment {
        if (audioStartNs == null || firstVideoFrameNs == null) return Alignment()
        val offsetNs = audioStartNs - firstVideoFrameNs
        if (abs(offsetNs) > MAX_PLAUSIBLE_OFFSET_NS) return Alignment()
        val safeRate = sampleRate.coerceAtLeast(1)
        val safeFrameBytes = frameBytes.coerceAtLeast(1)
        val samples = (abs(offsetNs).toDouble() * safeRate / 1_000_000_000.0).roundToLong()
        val bytes = samples * safeFrameBytes
        return if (offsetNs < 0L) {
            Alignment(trimLeadingBytes = bytes)
        } else {
            Alignment(prependSilenceBytes = bytes)
        }
    }

    /** Frame-aligned PCM byte count for [durationNs] at [sampleRate]. */
    fun bytesForDurationNs(
        durationNs: Long,
        sampleRate: Int = SAMPLE_RATE,
        frameBytes: Int = FRAME_BYTES,
    ): Long {
        if (durationNs <= 0L) return 0L
        val samples = (durationNs.toDouble() * sampleRate.coerceAtLeast(1) / 1_000_000_000.0).roundToLong()
        return samples * frameBytes.coerceAtLeast(1)
    }

    /**
     * Furthest a measured microphone rate may sit from [SAMPLE_RATE] and still be believed: real
     * crystals are within ~100 ppm, so anything past this is a bad timestamp, not drift.
     */
    const val MAX_DRIFT_PPM = 1_000.0

    /** Shortest span between two timestamps that measures the rate: shorter spans are all jitter. */
    const val MIN_RATE_SPAN_NS = 10_000_000_000L

    /**
     * The microphone's sample rate on the camera's clock, from two [AudioRecord.getTimestamp]
     * anchors `(framePosition, nanoTime)` at least [minSpanNs] apart: 48 kHz nominal, off by the
     * mic crystal's drift against the clock the sensor stamps frames with. Null when the anchors
     * are too close, out of order, or give an implausible rate (past [MAX_DRIFT_PPM]).
     */
    fun measuredRateHz(
        firstPosition: Long,
        firstNs: Long,
        lastPosition: Long,
        lastNs: Long,
        minSpanNs: Long = MIN_RATE_SPAN_NS,
        sampleRate: Int = SAMPLE_RATE,
    ): Double? {
        val spanNs = lastNs - firstNs
        val frames = lastPosition - firstPosition
        if (spanNs < minSpanNs || spanNs <= 0L || frames <= 0L) return null
        val rate = frames.toDouble() * 1_000_000_000.0 / spanNs.toDouble()
        return rate.takeIf { usableRate(it, sampleRate) }
    }

    private fun usableRate(rate: Double, sampleRate: Int): Boolean =
        rate.isFinite() && abs(rate - sampleRate) <= sampleRate * MAX_DRIFT_PPM / 1_000_000.0

    /**
     * Drift is left alone while it moves the sound less than this over the whole clip: under a
     * hundredth of a second, so short clips mux the recorded samples untouched.
     */
    const val MIN_DRIFT_CORRECTION_NS = 5_000_000L

    /**
     * Where the clip's sound starts and how fast it runs through the recorded PCM:
     * output sample `j` (sample 0 at video frame 0) is recorded frame `startFrame + j * step`.
     * Integral [startFrame] and a [step] of 1 copy the recording sample for sample.
     */
    data class Timeline(val startFrame: Double, val step: Double)

    /**
     * The [Timeline] that puts sound on the video's clock: [alignmentFor]'s trim or pad, and,
     * when [measuredRateHz] is known and its drift would move the sound by
     * [MIN_DRIFT_CORRECTION_NS] or more over [clipDurationNs], the recording resampled from the
     * mic's real rate to [sampleRate] so a 30-minute clip ends in sync as well as starting in it.
     */
    fun timelineFor(
        audioStartNs: Long?,
        firstVideoFrameNs: Long?,
        measuredRateHz: Double?,
        clipDurationNs: Long,
        sampleRate: Int = SAMPLE_RATE,
    ): Timeline {
        val rate = measuredRateHz?.takeIf { usableRate(it, sampleRate) }
        val driftNs = rate?.let { abs(it - sampleRate) / sampleRate * clipDurationNs.coerceAtLeast(0L) } ?: 0.0
        if (rate == null || driftNs < MIN_DRIFT_CORRECTION_NS) {
            val a = alignmentFor(audioStartNs, firstVideoFrameNs, sampleRate)
            return Timeline((a.trimLeadingBytes - a.prependSilenceBytes).toDouble() / FRAME_BYTES, 1.0)
        }
        val step = rate / sampleRate
        if (audioStartNs == null || firstVideoFrameNs == null) return Timeline(0.0, step)
        val offsetNs = firstVideoFrameNs - audioStartNs
        if (abs(offsetNs) > MAX_PLAUSIBLE_OFFSET_NS) return Timeline(0.0, step)
        return Timeline(offsetNs.toDouble() * rate / 1_000_000_000.0, step)
    }
}

/**
 * Records raw 48 kHz stereo 16-bit PCM (`AudioSource.CAMCORDER`) to [file] alongside `.slvraw`,
 * anchoring sample 0 to the camera's clock domain via [AudioRecord.getTimestamp]
 * (`docs/plan-video-mode.md`). Gracefully stays inactive if `RECORD_AUDIO` is denied or the
 * microphone is unavailable.
 */
internal class AudioClipRecorder(
    private val context: Context,
    val file: File,
    private val timebase: Int,
) {
    data class Result(
        val hasAudio: Boolean,
        val bytesWritten: Long,
        val audioStartNs: Long?,
        val anchoredFromHardware: Boolean,
        /** The mic's sample rate on the camera's clock ([AudioSync.measuredRateHz]); null if unmeasured. */
        val measuredRateHz: Double? = null,
    )

    @Volatile private var recording = false
    @Volatile private var audioStartNs: Long? = null
    @Volatile private var anchoredFromHardware = false
    @Volatile private var bytesWritten = 0L
    // The first and latest hardware timestamps, for the mic's drift (reader thread; read after join).
    private var firstAnchorPosition = 0L
    private var firstAnchorNs = 0L
    private var lastAnchorPosition = 0L
    private var lastAnchorNs = 0L
    private var audioRecord: AudioRecord? = null
    private var readerThread: Thread? = null

    /** Starts capturing PCM into [file]. Returns false without throwing if permission or mic is unavailable. */
    fun start(): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "RECORD_AUDIO not granted; recording video silently")
            return false
        }
        val channelMask = AudioFormat.CHANNEL_IN_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuffer = AudioRecord.getMinBufferSize(AudioSync.SAMPLE_RATE, channelMask, encoding)
        if (minBuffer <= 0) {
            Log.w(TAG, "AudioRecord.getMinBufferSize returned $minBuffer; recording video silently")
            return false
        }
        val bufferSize = max(minBuffer * 4, 32 * 1024)
        val recorder = try {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(AudioSync.SAMPLE_RATE)
                        .setChannelMask(channelMask)
                        .setEncoding(encoding)
                        .build(),
                )
                .setBufferSizeInBytes(bufferSize)
                .build()
        } catch (e: SecurityException) {
            Log.w(TAG, "AudioRecord SecurityException; recording video silently", e)
            return false
        } catch (e: Exception) {
            Log.w(TAG, "AudioRecord setup failed; recording video silently", e)
            return false
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder.release() }
            Log.w(TAG, "AudioRecord failed to initialize; recording video silently")
            return false
        }
        try {
            recorder.startRecording()
        } catch (e: Exception) {
            runCatching { recorder.release() }
            Log.w(TAG, "AudioRecord.startRecording failed; recording video silently", e)
            return false
        }
        audioRecord = recorder
        recording = true
        readerThread = Thread({ readLoop(recorder, max(minBuffer, 8 * 1024)) }, "SilvrAudioRec").apply {
            isDaemon = true
            start()
        }
        return true
    }

    private fun readLoop(recorder: AudioRecord, chunkSize: Int) {
        val chunk = ByteArray(chunkSize)
        val ts = AudioTimestamp()
        var fallbackStartNs: Long? = null
        var written = 0L
        var lastQueryNs = 0L
        try {
            file.parentFile?.mkdirs()
            BufferedOutputStream(FileOutputStream(file), 64 * 1024).use { out ->
                while (recording) {
                    val read = recorder.read(chunk, 0, chunk.size, AudioRecord.READ_BLOCKING)
                    if (read > 0) {
                        if (fallbackStartNs == null) {
                            val now = nowInTimebase()
                            val chunkFrames = read.toLong() / AudioSync.FRAME_BYTES
                            fallbackStartNs = AudioSync.extrapolateSampleZeroNs(chunkFrames, now)
                        }
                        // Sample 0's anchor once, then a fresh timestamp about once a second: the
                        // first and the last measure the mic's drift against the camera's clock.
                        val queryNs = System.nanoTime()
                        if ((!anchoredFromHardware || queryNs - lastQueryNs >= ANCHOR_INTERVAL_NS) &&
                            recorder.getTimestamp(ts, timebase) == AudioRecord.SUCCESS && ts.framePosition > 0L && ts.nanoTime > 0L
                        ) {
                            lastQueryNs = queryNs
                            if (!anchoredFromHardware) {
                                audioStartNs = AudioSync.extrapolateSampleZeroNs(ts.framePosition, ts.nanoTime)
                                anchoredFromHardware = true
                                firstAnchorPosition = ts.framePosition
                                firstAnchorNs = ts.nanoTime
                            }
                            lastAnchorPosition = ts.framePosition
                            lastAnchorNs = ts.nanoTime
                        }
                        out.write(chunk, 0, read)
                        written += read
                        bytesWritten = written
                    } else if (read < 0) {
                        Log.w(TAG, "AudioRecord.read returned $read; ending audio capture")
                        break
                    }
                }
                out.flush()
            }
        } catch (e: Exception) {
            Log.w(TAG, "audio capture failed", e)
        } finally {
            if (audioStartNs == null) audioStartNs = fallbackStartNs
        }
    }

    private fun nowInTimebase(): Long =
        if (timebase == AudioTimestamp.TIMEBASE_BOOTTIME) SystemClock.elapsedRealtimeNanos() else System.nanoTime()

    /** Stops recording, waits for the reader thread to flush, and releases [AudioRecord]. */
    fun stop(): Result {
        recording = false
        val rec = audioRecord
        audioRecord = null
        if (rec != null) {
            runCatching { rec.stop() }
        }
        readerThread?.let { t ->
            runCatching { t.join(3_000L) }
        }
        readerThread = null
        if (rec != null) {
            runCatching { rec.release() }
        }
        val total = bytesWritten
        if (total <= 0L) {
            file.delete()
            return Result(hasAudio = false, bytesWritten = 0L, audioStartNs = null, anchoredFromHardware = false)
        }
        val rate = if (anchoredFromHardware) {
            AudioSync.measuredRateHz(firstAnchorPosition, firstAnchorNs, lastAnchorPosition, lastAnchorNs)
        } else {
            null
        }
        rate?.let { Log.i(TAG, "mic rate on the camera's clock: %.3f Hz (%+.1f ppm)".format(java.util.Locale.US, it, (it / AudioSync.SAMPLE_RATE - 1.0) * 1e6)) }
        return Result(
            hasAudio = true,
            bytesWritten = total,
            audioStartNs = audioStartNs,
            anchoredFromHardware = anchoredFromHardware,
            measuredRateHz = rate,
        )
    }

    private companion object {
        const val TAG = "SilvrAudio"
        /** How often the reader takes a fresh hardware timestamp for the drift measurement. */
        const val ANCHOR_INTERVAL_NS = 1_000_000_000L
    }
}
