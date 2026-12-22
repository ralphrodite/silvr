package app.silvr.capture

import app.silvr.camera.AudioSync
import java.io.InputStream
import kotlin.math.floor

/**
 * A clip's recorded PCM read out on the video's clock ([AudioSync.Timeline]): output frame `j` is
 * recorded frame `start + j * step`, silence before the recording began, and the end once the
 * recording (or [outputFrames], the video's length) runs out. Frames are interleaved 16-bit
 * samples, [channels] to a frame.
 *
 * With an integral start and a step of 1 it copies the recording sample for sample (the trim or
 * pad of [AudioSync.alignmentFor]); otherwise each sample is a 4-point Catmull-Rom interpolation,
 * which resamples the mic's drift away without the treble flutter linear interpolation would give
 * as its position drifts between samples.
 */
internal class PcmTimeline(
    private val source: Source,
    sourceFrames: Long,
    private val start: Double,
    private val step: Double,
    private val outputFrames: Long,
    private val channels: Int = AudioSync.CHANNEL_COUNT,
) {
    /** Sequential reads of the recording: up to [frames] frames into [into] at [offset] (in samples); returns frames read, ≤ 0 at the end. */
    fun interface Source {
        fun read(into: ShortArray, offset: Int, frames: Int): Int
    }

    init {
        require(channels > 0) { "channels must be positive" }
        require(step.isFinite() && step > 0.0) { "step must be positive: $step" }
        require(start.isFinite()) { "start must be finite: $start" }
    }

    /** Recorded frames there are; lowered if the source ends sooner than its size said. */
    private var available = sourceFrames.coerceAtLeast(0L)
    private val window = ShortArray(channels * WINDOW_FRAMES)
    /** Recorded frame index of the window's first frame, and how many frames it holds. */
    private var windowStart = 0L
    private var windowFrames = 0
    private val skipBuffer by lazy { ShortArray(channels * WINDOW_FRAMES) }

    /** Output frames produced so far. */
    var produced = 0L
        private set

    /** Whether there is nothing more to read. */
    val done: Boolean get() = produced >= outputFrames || floor(start + produced * step).toLong() >= available

    /** Fills [out] with up to [maxFrames] frames; returns how many (0 once [done]). */
    fun read(out: ShortArray, maxFrames: Int): Int {
        val limit = minOf(maxFrames, out.size / channels)
        var n = 0
        while (n < limit && produced < outputFrames) {
            val pos = start + produced * step
            val i0 = floor(pos).toLong()
            if (i0 >= available) break
            val t = pos - i0
            fill(i0 - 1, i0 + 2)
            if (i0 >= available) break
            val at = n * channels
            for (c in 0 until channels) {
                val s0 = sample(i0, c)
                out[at + c] = if (t == 0.0) {
                    s0.toShort()
                } else {
                    catmullRom(sample(i0 - 1, c), s0, sample(i0 + 1, c), sample(i0 + 2, c), t)
                }
            }
            n++
            produced++
        }
        return n
    }

    /** Recorded sample [frame], [channel]: silence before the recording, its last frame held after. */
    private fun sample(frame: Long, channel: Int): Int {
        if (frame < 0L || available == 0L) return 0
        val f = minOf(frame, available - 1)
        val k = (f - windowStart).toInt()
        return window[k * channels + channel].toInt()
    }

    /**
     * Makes the window hold recorded frames [from]..[to] (clamped to what exists), reading
     * forward. Positions only grow, so the window's start never passes `from`; it moves up only
     * when the window is full, keeping each frame's copy to about once.
     */
    private fun fill(from: Long, to: Long) {
        val lo = from.coerceAtLeast(0L)
        if (windowStart + windowFrames <= lo) {
            // Nothing in the window is needed: skip ahead (a long leading trim, or a big step).
            windowStart += windowFrames
            windowFrames = 0
            while (windowStart < lo && windowStart < available) {
                val want = minOf(lo - windowStart, WINDOW_FRAMES.toLong()).toInt()
                val got = source.read(skipBuffer, 0, want)
                if (got <= 0) {
                    available = windowStart
                    return
                }
                windowStart += got
            }
        }
        val hi = minOf(to, available - 1)
        while (windowStart + windowFrames <= hi) {
            if (windowFrames == WINDOW_FRAMES) {
                val drop = (lo - windowStart).toInt()
                check(drop > 0) { "PCM window too small" }
                System.arraycopy(window, drop * channels, window, 0, (windowFrames - drop) * channels)
                windowFrames -= drop
                windowStart += drop
            }
            val room = WINDOW_FRAMES - windowFrames
            val got = source.read(window, windowFrames * channels, room)
            if (got <= 0) {
                available = windowStart + windowFrames
                return
            }
            windowFrames += got
        }
    }

    companion object {
        /** Frames read from the recording at a time. */
        const val WINDOW_FRAMES = 4096

        /** Catmull-Rom between [p1] and [p2] at [t] in 0..1, clamped to 16 bits. */
        fun catmullRom(p0: Int, p1: Int, p2: Int, p3: Int, t: Double): Short {
            val v = p1 + 0.5 * t * (p2 - p0 + t * (2.0 * p0 - 5.0 * p1 + 4.0 * p2 - p3 + t * (3.0 * (p1 - p2) + p3 - p0)))
            return Math.round(v).coerceIn(Short.MIN_VALUE.toLong(), Short.MAX_VALUE.toLong()).toInt().toShort()
        }

        /** A [Source] reading little-endian 16-bit PCM from [input], [channels] samples to a frame. */
        fun streamSource(input: InputStream, channels: Int = AudioSync.CHANNEL_COUNT): Source {
            val bytes = ByteArray(WINDOW_FRAMES * channels * 2)
            return Source { into, offset, frames ->
                val want = minOf(frames * channels * 2, bytes.size)
                var got = 0
                while (got < want) {
                    val r = input.read(bytes, got, want - got)
                    if (r <= 0) break
                    got += r
                }
                val whole = got / (channels * 2)
                for (i in 0 until whole * channels) {
                    into[offset + i] = ((bytes[2 * i].toInt() and 0xFF) or (bytes[2 * i + 1].toInt() shl 8)).toShort()
                }
                whole
            }
        }
    }
}
