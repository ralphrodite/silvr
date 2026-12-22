package app.silvr.sound

import app.silvr.film.FilmFormat

// Film camera shutter mechanics: mapping each film format to a shutter class, deciding when
// exposures split into open/close events, and defining mechanical haptic waveforms.

/** The camera a film format belongs to, by its shutter mechanism. */
enum class ShutterKind {
    /** 16 mm: a subminiature with a small sliding shutter and a small thumbwheel wind. */
    Subminiature,
    /** Half: a half-frame compact, leaf shutter and thumbwheel wind. */
    LeafCompact,
    /** 35 mm: an SLR, mirror and cloth focal-plane curtains, lever wind. */
    FocalPlaneSlr,
    /** 120: a medium-format SLR, a big mirror, crank wind. */
    MediumFormatSlr,
    /** 4×5: a view camera, a leaf shutter in the lens, no wind. */
    LargeFormatLeaf;

    /** Whether the camera winds on after a shot: a sheet camera doesn't. */
    val winds: Boolean get() = this != LargeFormatLeaf
}

fun shutterKindFor(format: FilmFormat): ShutterKind = when (format) {
    FilmFormat.Cine16 -> ShutterKind.Subminiature
    FilmFormat.HalfFrame -> ShutterKind.LeafCompact
    FilmFormat.Small -> ShutterKind.FocalPlaneSlr
    FilmFormat.Medium -> ShutterKind.MediumFormatSlr
    FilmFormat.Large -> ShutterKind.LargeFormatLeaf
}

/** The parts of a shutter voice: the whole release, its opening and closing halves, the wind. */
enum class ShutterClip { Whole, Open, Close, Wind }

object ShutterTiming {
    /**
     * At this exposure and longer the shutter is heard opening and closing apart, as a film
     * camera's is at slow speeds; faster, it's one sound at the press.
     */
    const val SPLIT_EXPOSURE_NS: Long = 1_000_000_000L / 15

    /** How long after the shutter closes the wind starts. */
    const val WIND_DELAY_MS: Long = 90L

    /**
     * Whether a capture opens and closes apart: every HDR or Night burst (the pause is the "hold
     * still"), and single shots of [SPLIT_EXPOSURE_NS] or longer.
     */
    fun splits(exposureNs: Long, burst: Boolean): Boolean = burst || exposureNs >= SPLIT_EXPOSURE_NS

    /** Milliseconds from the start of an exposure of [exposureNs] to its end. */
    fun exposureMs(exposureNs: Long): Long = (exposureNs.coerceAtLeast(0L) + 500_000L) / 1_000_000L
}

/**
 * A vibration as segments held in turn: [timingsMs] long each, at [amplitudes] (0 is a gap,
 * 1–255 the strength). Plays as `VibrationEffect.createWaveform`, which needs only amplitude
 * control for broad Android vibrator compatibility.
 */
class HapticPattern(val timingsMs: LongArray, val amplitudes: IntArray) {
    init {
        require(timingsMs.size == amplitudes.size && timingsMs.isNotEmpty())
        require(timingsMs.all { it > 0 } && amplitudes.all { it in 0..255 })
    }

    val durationMs: Long get() = timingsMs.sum()

    /** The pulses, as (start ms, length ms, amplitude), gaps left out. */
    fun pulses(): List<Triple<Long, Long, Int>> {
        var at = 0L
        return timingsMs.indices.mapNotNull { i ->
            val start = at
            at += timingsMs[i]
            if (amplitudes[i] > 0) Triple(start, timingsMs[i], amplitudes[i]) else null
        }
    }

    companion object {
        /** Pulses and gaps as alternating (ms, amplitude) pairs. */
        fun of(vararg segments: Pair<Int, Int>) = HapticPattern(
            LongArray(segments.size) { segments[it].first.toLong() },
            IntArray(segments.size) { segments[it].second },
        )

        /**
         * Pulses at set times, as (start ms, length ms, amplitude) like [pulses], in order and
         * not overlapping: for following a recording's hits.
         */
        fun at(vararg pulses: Triple<Int, Int, Int>): HapticPattern {
            val timings = mutableListOf<Long>()
            val amplitudes = mutableListOf<Int>()
            var end = 0
            for ((start, length, amplitude) in pulses) {
                require(start >= end) { "pulses overlap or are out of order at $start ms" }
                if (start > end) {
                    timings += (start - end).toLong()
                    amplitudes += 0
                }
                timings += length.toLong()
                amplitudes += amplitude
                end = start + length
            }
            return HapticPattern(timings.toLongArray(), amplitudes.toIntArray())
        }

        /** Equal [lengthMs] ticks at [amplitude], starting at [startsMs]. */
        fun ticks(lengthMs: Int, amplitude: Int, vararg startsMs: Int): HapticPattern =
            at(*Array(startsMs.size) { Triple(startsMs[it], lengthMs, amplitude) })
    }
}

/**
 * Tactile haptic waveforms for each camera mechanism, timed in milliseconds from clip start.
 */
object ShutterFeel {
    fun pattern(kind: ShutterKind, clip: ShutterClip): HapticPattern? = when (clip) {
        ShutterClip.Whole -> whole(kind)
        ShutterClip.Open -> open(kind)
        ShutterClip.Close -> close(kind)
        ShutterClip.Wind -> wind(kind)
    }

    private fun whole(kind: ShutterKind) = when (kind) {
        // A faint tick at 9 ms, the click at 76-82 ms.
        ShutterKind.Subminiature -> HapticPattern.at(Triple(8, 6, 100), Triple(74, 10, 190))
        // The leaf opens at 8 ms and closes at 41 ms.
        ShutterKind.LeafCompact -> HapticPattern.at(Triple(8, 8, 140), Triple(38, 12, 220))
        // Mirror up at 8 ms, first curtain at 46-62 ms, second curtain and mirror return at
        // 109 ms.
        ShutterKind.FocalPlaneSlr ->
            HapticPattern.at(Triple(8, 12, 230), Triple(46, 18, 190), Triple(108, 14, 255))
        // The heavier mirror at 41 ms, then 71 ms, the closing at 102 ms.
        ShutterKind.MediumFormatSlr ->
            HapticPattern.at(Triple(39, 18, 255), Triple(70, 10, 170), Triple(100, 16, 230))
        // Three clicks rising: 5, 30 and 57 ms.
        ShutterKind.LargeFormatLeaf ->
            HapticPattern.at(Triple(5, 6, 120), Triple(29, 7, 160), Triple(55, 10, 210))
    }

    private fun open(kind: ShutterKind) = when (kind) {
        // The faint tick at 9 ms.
        ShutterKind.Subminiature -> HapticPattern.at(Triple(8, 6, 100))
        // The leaf's opening tick at 8 ms.
        ShutterKind.LeafCompact -> HapticPattern.at(Triple(7, 8, 150))
        // Mirror up at 8 ms, first curtain at 46-62 ms.
        ShutterKind.FocalPlaneSlr -> HapticPattern.at(Triple(8, 12, 230), Triple(46, 18, 190))
        // The mirror at 41 ms, then 71 ms.
        ShutterKind.MediumFormatSlr -> HapticPattern.at(Triple(39, 18, 255), Triple(70, 10, 170))
        // The first two clicks, 5 and 28 ms.
        ShutterKind.LargeFormatLeaf -> HapticPattern.at(Triple(5, 6, 130), Triple(27, 8, 170))
    }

    private fun close(kind: ShutterKind) = when (kind) {
        // The click at 10-16 ms.
        ShutterKind.Subminiature -> HapticPattern.at(Triple(9, 10, 190))
        // The leaf's closing click at 13 ms.
        ShutterKind.LeafCompact -> HapticPattern.at(Triple(11, 12, 220))
        // Second curtain and mirror return at 32-41 ms.
        ShutterKind.FocalPlaneSlr -> HapticPattern.at(Triple(30, 14, 255))
        // The closing at 12-25 ms.
        ShutterKind.MediumFormatSlr -> HapticPattern.at(Triple(10, 18, 230))
        // The loud click at 6 ms.
        ShutterKind.LargeFormatLeaf -> HapticPattern.at(Triple(5, 10, 210))
    }

    private fun wind(kind: ShutterKind): HapticPattern? = when (kind) {
        // A small thumbwheel's five firm detents.
        ShutterKind.Subminiature -> HapticPattern.ticks(6, 100, 11, 106, 147, 199, 272)
        // A thumbwheel's eight detents.
        ShutterKind.LeafCompact -> HapticPattern.ticks(6, 100, 10, 85, 132, 224, 308, 370, 427, 489)
        // A lever's ratchet, 23 clicks about 21 ms apart; a tick on every other one, as the motor
        // can't follow them all.
        ShutterKind.FocalPlaneSlr ->
            HapticPattern.ticks(5, 80, 14, 66, 113, 154, 206, 257, 308, 347, 383, 414, 448, 483)
        // A crank's seven slower, heavier clicks.
        ShutterKind.MediumFormatSlr -> HapticPattern.ticks(8, 110, 6, 64, 114, 145, 190, 267, 358)
        // A sheet camera doesn't wind.
        ShutterKind.LargeFormatLeaf -> null
    }
}

/**
 * One press of the shutter, start to wind. A short exposure plays [ShutterClip.Whole] at the
 * press; a split one ([ShutterTiming.splits]) plays [ShutterClip.Open] at the press and
 * [ShutterClip.Close] when the exposure ends. The wind follows the end of the exposure, never
 * during it, so its vibration can't shake the frame. Each part plays at most once, whichever
 * order the camera's callbacks arrive in. Not thread-safe: call it from the main thread.
 */
class ShutterSequence(
    private val split: Boolean,
    private val play: (ShutterClip) -> Unit,
) {
    private var pressed = false
    private var closed = false
    private var exposed = false
    private var abandoned = false
    private var wound = false

    /** The shutter button: the release, or its opening half. */
    fun press() {
        if (pressed) return
        pressed = true
        if (split) {
            play(ShutterClip.Open)
        } else {
            play(ShutterClip.Whole)
            closed = true
        }
    }

    /** The exposure ended: closes a split shutter. True if it closed now. */
    fun exposureEnded(): Boolean {
        if (!pressed || exposed || abandoned) return false
        exposed = true
        return close()
    }

    /** True once the exposure has ended and the wind hasn't played yet. */
    val readyToWind: Boolean get() = exposed && !wound

    /** Winds on, once, after the exposure. */
    fun wind() {
        if (!readyToWind) return
        wound = true
        play(ShutterClip.Wind)
    }

    /**
     * The capture is over. A split shutter still open (its exposure-end never came: the capture
     * failed or timed out) closes now, and nothing winds past a frame that wasn't exposed. True if
     * it closed now.
     */
    fun finish(): Boolean {
        if (!pressed) return false
        if (!exposed) abandoned = true
        return close()
    }

    private fun close(): Boolean {
        if (closed) return false
        closed = true
        play(ShutterClip.Close)
        return true
    }
}
