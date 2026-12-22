package app.silvr.camera

import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.roundToInt

/**
 * Shutter priority's speeds (docs/plan-film-exposure.md, section 2): Auto, or a full stop as film
 * cameras mark them, slowest first so the speeds that matter in dim light lead the list. [ns] is
 * the exposure time (0 for Auto); [label] reads as [app.silvr.ui.formatShutter] does. Stored by name.
 */
enum class ShutterSpeed(val label: String, val ns: Long) {
    Auto("Auto", 0L),
    S1("1s", 1_000_000_000L),
    S2("1/2", 500_000_000L),
    S4("1/4", 250_000_000L),
    S8("1/8", 125_000_000L),
    S15("1/15", 66_666_667L),
    S30("1/30", 33_333_333L),
    S60("1/60", 16_666_667L),
    S125("1/125", 8_000_000L),
    S250("1/250", 4_000_000L),
    S500("1/500", 2_000_000L),
    S1000("1/1000", 1_000_000L),
}

/**
 * A shutter-priority frame: the chosen [timeNs], the [iso] that keeps the meter's light, and how
 * many stops the RAW lands off the meter when the camera's ISO range can't ([errorEv]; positive
 * is over, too bright for the speed).
 */
data class ShutterPriorityExposure(val timeNs: Long, val iso: Int, val errorEv: Float)

/**
 * Shutter priority: you choose the speed, Silvr sets the sensor's gain from the meter. The
 * viewfinder keeps metering on auto exposure; only the still is taken at the chosen speed.
 */
internal object ShutterPriority {
    /** The meter's warning shows half a stop off the meter... */
    const val METER_ENTER_EV = 0.5f

    /** ...and goes a third of a stop closer, so a reading hovering on the line doesn't flicker. */
    const val METER_EXIT_EV = METER_ENTER_EV - 1f / 3f

    /**
     * The frame for [timeNs] from the meter's [t0] at [iso0]: the gain that keeps the same light,
     * `iso0 × t0 / timeNs`, within [minIso]..[maxIso]. Where the range cuts it, the RAW is
     * [ShutterPriorityExposure.errorEv] stops off the meter, and the film takes that, as a film
     * camera's pinned meter needle would (the plan's decision 2). With no meter reading yet, the
     * frame keeps the range's lowest ISO and reports no error.
     */
    fun exposure(t0: Long, iso0: Int, timeNs: Long, minIso: Int, maxIso: Int): ShutterPriorityExposure {
        val lo = minIso.coerceAtLeast(1)
        val hi = maxIso.coerceAtLeast(lo)
        if (t0 <= 0L || iso0 <= 0 || timeNs <= 0L) return ShutterPriorityExposure(timeNs, lo, 0f)
        val needed = iso0.toDouble() * t0 / timeNs
        val iso = needed.roundToInt().coerceIn(lo, hi)
        return ShutterPriorityExposure(timeNs, iso, log2(iso / needed).toFloat())
    }

    /** Whether the meter's warning shows, given whether it showed already ([wasShowing]). */
    fun inMeterZone(wasShowing: Boolean, errorEv: Float): Boolean =
        abs(errorEv) >= if (wasShowing) METER_EXIT_EV else METER_ENTER_EV

    /**
     * The speeds the camera can expose: SENSOR_INFO_EXPOSURE_TIME_RANGE's [minNs]..[maxNs], or
     * every speed when the camera doesn't say ([maxNs] 0). Auto is always there.
     */
    fun available(minNs: Long, maxNs: Long): List<ShutterSpeed> =
        ShutterSpeed.entries.filter { it == ShutterSpeed.Auto || maxNs <= 0L || it.ns in minNs..maxNs }

    /** [speed]'s exposure time, kept within the camera's range when it gives one. */
    fun timeFor(speed: ShutterSpeed, minNs: Long, maxNs: Long): Long =
        if (maxNs > 0L) speed.ns.coerceIn(minNs, maxNs) else speed.ns

    /**
     * A RAW HDR or Night burst in shutter priority: only the frames at the chosen speed (the plan's
     * decision 3). Every frame then blurs alike; the −2 EV frame is a quarter as long, and the merge
     * takes clipped highlights from it, so a light trail's bright core would come from a trail a
     * quarter as long.
     */
    fun burstPlan(plan: List<Pair<Int, String>>): List<Pair<Int, String>> = plan.filter { (ev, _) -> ev == 0 }
}
