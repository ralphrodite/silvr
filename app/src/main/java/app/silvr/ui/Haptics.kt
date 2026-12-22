package app.silvr.ui

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.annotation.RequiresApi
import app.silvr.sound.HapticPattern

/**
 * Haptics in four strengths: a light touch for selection, a tick for detents, a pop for
 * confirmations (Develop, Delete), and a firm click for the shutter. Phones with haptic
 * primitives play those; phones with amplitude control (the POCO: no primitives) play short
 * pulses at set strengths, so the four feel different; others fall back to predefined effects.
 */
class Haptics(context: Context) {
    private val vibrator: Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        }

    var enabled = true

    @SuppressLint("InlinedApi")
    private enum class Kind(val primitive: Int, val scale: Float, val ms: Long, val amplitude: Int, val fallback: Int) {
        Selection(VibrationEffect.Composition.PRIMITIVE_TICK, 0.35f, 6, 60, VibrationEffect.EFFECT_TICK),
        LowTick(VibrationEffect.Composition.PRIMITIVE_TICK, 0.5f, 6, 90, VibrationEffect.EFFECT_TICK),
        Tick(VibrationEffect.Composition.PRIMITIVE_TICK, 0.7f, 8, 140, VibrationEffect.EFFECT_TICK),
        Confirm(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.8f, 14, 200, VibrationEffect.EFFECT_CLICK),
        Shutter(VibrationEffect.Composition.PRIMITIVE_CLICK, 1f, 20, 255, VibrationEffect.EFFECT_HEAVY_CLICK),
    }

    /** Shutter release. */
    fun click() = play(Kind.Shutter)

    /** Dial and picker detents. */
    fun tick() = play(Kind.Tick)

    /** A softer detent, for scrolling through many items. */
    fun lowTick() = play(Kind.LowTick)

    /** Choosing an option or toggling a setting. */
    fun selection() = play(Kind.Selection)

    /** Confirming something that changes the roll: Develop, Delete. */
    fun confirm() = play(Kind.Confirm)

    /**
     * A film camera's shutter or wind ([app.silvr.sound.ShutterFeel]): a waveform on phones with
     * amplitude control (the POCO), primitives spaced the same way on phones that have them, a
     * heavy click otherwise.
     */
    fun play(pattern: HapticPattern) {
        val v = vibrator ?: return
        if (!enabled || !v.hasVibrator()) return
        val effect = when {
            v.hasAmplitudeControl() -> VibrationEffect.createWaveform(pattern.timingsMs, pattern.amplitudes, -1)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                v.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_CLICK, VibrationEffect.Composition.PRIMITIVE_TICK) ->
                composition(pattern)
            else -> VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK)
        }
        v.vibrate(effect)
    }

    /** Stops a vibration under way: a wind cut short by the next shot. */
    fun cancel() {
        vibrator?.cancel()
    }

    /**
     * [pattern] as primitives: a click for each strong pulse, a tick for each light one, and a
     * long low pulse (a motor) as ticks every [MOTOR_TICK_MS]. A primitive's delay counts from the
     * end of the one before, so the hits land a little later than the waveform's.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun composition(pattern: HapticPattern): VibrationEffect {
        val c = VibrationEffect.startComposition()
        var lastStart = 0L
        for ((start, length, amplitude) in pattern.pulses()) {
            val scale = amplitude / 255f
            if (length >= MOTOR_PULSE_MS) {
                var at = start
                while (at < start + length) {
                    c.addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, scale, (at - lastStart).toInt())
                    lastStart = at
                    at += MOTOR_TICK_MS
                }
            } else {
                val primitive = if (amplitude >= 150) VibrationEffect.Composition.PRIMITIVE_CLICK else VibrationEffect.Composition.PRIMITIVE_TICK
                c.addPrimitive(primitive, scale, (start - lastStart).toInt())
                lastStart = start
            }
        }
        return c.compose()
    }

    private fun play(kind: Kind) {
        val v = vibrator ?: return
        if (!enabled || !v.hasVibrator()) return
        val effect = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && v.areAllPrimitivesSupported(kind.primitive) ->
                VibrationEffect.startComposition().addPrimitive(kind.primitive, kind.scale).compose()
            v.hasAmplitudeControl() -> VibrationEffect.createOneShot(kind.ms, kind.amplitude)
            else -> VibrationEffect.createPredefined(kind.fallback)
        }
        v.vibrate(effect)
    }

    private companion object {
        /** A pulse this long or longer is a motor, played as a run of ticks. */
        const val MOTOR_PULSE_MS = 60L
        const val MOTOR_TICK_MS = 30L
    }
}
