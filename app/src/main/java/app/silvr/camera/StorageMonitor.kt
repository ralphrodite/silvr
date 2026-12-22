package app.silvr.camera

import android.os.StatFs
import java.io.File
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Fast, non-blocking storage checks and dynamic reserve math for RAW video capture
 * (`docs/plan-video-mode.md`).
 *
 * Uses [StatFs.availableBytes] rather than `StorageManager.getAllocatableBytes`, which stalled
 * recording start by 6+ seconds and 1 Hz polls by 1–2.5 seconds on the POCO X7 Pro.
 */
object StorageMonitor {
    /** Minimum storage reserve kept free at all times (2 GiB). */
    const val MIN_RESERVE_BYTES: Long = 2L * 1024L * 1024L * 1024L

    /** Extra headroom above the estimated MP4 size during publish (512 MiB). */
    const val PUBLISH_HEADROOM_BYTES: Long = 512L * 1024L * 1024L

    /** AAC-LC stereo audio bitrate assumed when estimating final MP4 size (192 kbps). */
    const val AUDIO_BITRATE_BPS: Long = 192_000L

    /** Approximate per-frame header + 17×17 LSM metadata overhead in a `.slvraw` v3 file. */
    const val RAW_FRAME_OVERHEAD_BYTES: Long =
        RawClip.FRAME_HEADER_BYTES.toLong() + RawClip.META_CORE_BYTES.toLong() + 17L * 17L * 4L * 4L

    /** Thresholds for low/critical storage indicators in the recording HUD. */
    const val LOW_REMAINING_SECONDS: Long = 120L
    const val CRITICAL_REMAINING_SECONDS: Long = 60L

    /** Available bytes on the filesystem containing [dir], without blocking on StorageManager. */
    fun availableBytes(dir: File): Long {
        val target = if (dir.exists()) dir else (dir.parentFile ?: dir)
        return runCatching { StatFs(target.path).availableBytes }.getOrDefault(0L).coerceAtLeast(0L)
    }

    /** Estimated raw + optional PCM bytes written per second for binned [binnedWidth] × [binnedHeight] at [fps]. */
    fun bytesPerSecond(
        binnedWidth: Int,
        binnedHeight: Int,
        fps: Int,
        includeAudio: Boolean = true,
    ): Long {
        val w = binnedWidth.coerceAtLeast(4)
        val h = binnedHeight.coerceAtLeast(4)
        val safeFps = fps.coerceIn(1, 120).toLong()
        val rawFrameBytes = RawBin.packedBytes(w) * h.toLong() + RAW_FRAME_OVERHEAD_BYTES
        val audioBytes = if (includeAudio) AudioSync.BYTES_PER_SECOND.toLong() else 0L
        return rawFrameBytes * safeFps + audioBytes
    }

    /** Estimated final MP4 bytes for a clip of [recordedMs] at [videoBitrateBps] (+ optional audio). */
    fun estimatedMp4Bytes(recordedMs: Long, videoBitrateBps: Int, includeAudio: Boolean = true): Long {
        val ms = recordedMs.coerceAtLeast(0L)
        val totalBps = videoBitrateBps.coerceAtLeast(0).toLong() + if (includeAudio) AUDIO_BITRATE_BPS else 0L
        return (totalBps * ms) / 8_000L
    }

    /**
     * Dynamic storage reserve: `max(2 GiB, (estimatedMp4 + pendingMp4) * 1.5 + 512 MiB)`.
     *
     * Because `MediaMuxer` streams directly to a MediaStore file descriptor, publishing needs ~1×
     * the MP4 size while the `.slvraw` still exists; 1.5× + 512 MiB covers VBR spikes and temp
     * per-frame scratch files so developing a long clip never hits `ENOSPC`. [pendingMp4Bytes] is
     * what the clips still waiting to develop (or developing) will write as well
     * ([app.silvr.capture.ClipDevelopQueue.pendingMp4Bytes]): their RAW frames are already on disk,
     * and each MP4 is written before its RAW is deleted.
     */
    fun reserveBytes(recordedMs: Long, videoBitrateBps: Int, includeAudio: Boolean = true, pendingMp4Bytes: Long = 0L): Long {
        val mp4 = estimatedMp4Bytes(recordedMs, videoBitrateBps, includeAudio) + pendingMp4Bytes.coerceAtLeast(0L)
        val scaled = mp4 + (mp4 / 2L) + PUBLISH_HEADROOM_BYTES
        return max(MIN_RESERVE_BYTES, scaled)
    }

    /** Whether recording must stop now because [availableBytes] has reached [reserveBytes]. */
    fun shouldAutoStop(
        availableBytes: Long,
        recordedMs: Long,
        videoBitrateBps: Int,
        includeAudio: Boolean = true,
        pendingMp4Bytes: Long = 0L,
    ): Boolean = availableBytes <= reserveBytes(recordedMs, videoBitrateBps, includeAudio, pendingMp4Bytes)

    /**
     * Whole seconds of recording remaining before [availableBytes] meets the growing dynamic
     * reserve. Accounts for both RAW consumption and the reserve growing as the clip gets longer,
     * on top of [pendingMp4Bytes] for the clips still to develop.
     */
    fun remainingSeconds(
        availableBytes: Long,
        rawBytesPerSec: Long,
        recordedMs: Long,
        videoBitrateBps: Int,
        includeAudio: Boolean = true,
        pendingMp4Bytes: Long = 0L,
    ): Long {
        if (rawBytesPerSec <= 0L) return 0L
        if (shouldAutoStop(availableBytes, recordedMs, videoBitrateBps, includeAudio, pendingMp4Bytes)) return 0L

        val avail = availableBytes.toDouble()
        val rawRate = rawBytesPerSec.toDouble()
        // Constraint 1: avail - rawRate * dt >= MIN_RESERVE_BYTES
        val dtFloor = (avail - MIN_RESERVE_BYTES.toDouble()) / rawRate
        // Constraint 2: avail - rawRate * dt >= PUBLISH_HEADROOM_BYTES + 1.5 * (pending + mp4Rate * (t0 + dt))
        val mp4Rate = (videoBitrateBps.coerceAtLeast(0).toDouble() + if (includeAudio) AUDIO_BITRATE_BPS.toDouble() else 0.0) / 8.0
        val reserveSlope = 1.5 * mp4Rate
        val t0Sec = recordedMs.coerceAtLeast(0L) / 1000.0
        val pending = 1.5 * pendingMp4Bytes.coerceAtLeast(0L).toDouble()
        val dtDynamic = (avail - PUBLISH_HEADROOM_BYTES.toDouble() - pending - reserveSlope * t0Sec) / (rawRate + reserveSlope)

        return floor(min(dtFloor, dtDynamic)).toLong().coerceAtLeast(0L)
    }
}
