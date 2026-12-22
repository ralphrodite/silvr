package app.silvr.ui

import kotlin.math.abs
import kotlin.math.roundToInt

// The editor's tool model: its tabs, and the tools each tab holds (a value on the jog wheel, or a
// few options on the LCD).

/** The editor's tabs, as their keys read: FILM ADJ FX CROP. */
internal enum class EditTab(val label: String, val key: String) {
    Style("Film", "Film"),
    Adjust("Adjust", "Adj"),
    Effects("Effects", "FX"),
    Crop("Crop", "Crop"),
}

internal sealed class Tool(val key: String, val label: String, val icon: Int) {
    /** A value set with the jog wheel, one [step] per notch; [text] is its readout ("+0.7 EV"). */
    class Slide(
        key: String,
        label: String,
        icon: Int,
        val value: Float,
        val text: String,
        val range: ClosedFloatingPointRange<Float>,
        val default: Float,
        val step: Float = 0.05f,
        val actionLabel: String? = null,
        val actionActive: Boolean = false,
        val onAction: (() -> Unit)? = null,
        val onChange: (Float) -> Unit,
        val onDone: () -> Unit,
    ) : Tool(key, label, icon)

    /** One of a few [options], chosen on the LCD or stepped through with the jog wheel. */
    class Choice(
        key: String,
        label: String,
        icon: Int,
        val options: List<String>,
        val selected: Int,
        val defaultIndex: Int = 0,
        val detail: String? = null,
        val onPick: (Int) -> Unit,
    ) : Tool(key, label, icon)
}

internal fun Tool.isEdited(): Boolean = when (this) {
    is Tool.Slide -> abs(value - default) >= 0.005f
    is Tool.Choice -> selected != defaultIndex
}

/** A tool's word on the LCD: short enough for a row of them ("Exp", "WB", "Halo"). */
internal fun Tool.word(): String = when (key) {
    "source" -> "Source"
    "exposure" -> "Exp"
    "wb" -> "WB"
    "temperature" -> "Temp"
    "tint" -> "Tint"
    "warmth" -> "Warm"
    "magenta" -> "Mag"
    "preflash" -> "Flash"
    "callier" -> "Condens"
    "dev_time" -> "Time"
    "exhaustion" -> "Chem"
    "reciprocity" -> "Recip"
    "color_filter" -> "Filter"
    "grain" -> "Grain"
    "halation" -> "Halo"
    "halo_boost" -> "Boost"
    "oblique_halo" -> "Glow"
    "diffusion" -> "Mist"
    "falloff" -> "Falloff"
    "sharpen" -> "Sharp"
    "frame" -> "Frame"
    "format" -> "Format"
    "straighten" -> "Tilt"
    "border" -> "Border"
    else -> label
}

/** A whole number with its sign: "+3", "-2", "0" (ASCII minus, so the LCD's segments can show it). */
internal fun signed(v: Float): String {
    val n = v.roundToInt()
    return when {
        n > 0 -> "+$n"
        n < 0 -> "-${-n}"
        else -> "0"
    }
}

/**
 * Splits a tool's readout into the part seven segments can show and the unit after it:
 * "+0.7 EV" is ("+0.7", "EV"), "35%" is ("35", "%"), and "Daylight", with no number, is
 * ("", "Daylight"). A true minus sign becomes the ASCII one the segments draw.
 */
internal fun splitReadout(text: String): Pair<String, String> {
    val t = text.trim().replace('−', '-')
    val number = t.takeWhile { it.isDigit() || it == '.' || it == '+' || it == '-' }
    if (number.none { it.isDigit() }) return "" to t
    return number to t.drop(number.length).trim()
}
