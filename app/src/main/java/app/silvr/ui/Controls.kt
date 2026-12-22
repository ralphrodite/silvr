package app.silvr.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Dp
import app.silvr.film.FilmStock
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** A symbol, tinted with the current content colour unless [tint] is given. */
@Composable
fun Glyph(@DrawableRes icon: Int, modifier: Modifier = Modifier, size: Dp = Space.x6, tint: Color = Color.Unspecified, description: String? = null) {
    val color = if (tint == Color.Unspecified) LocalContentColor.current else tint
    Image(
        painterResource(icon), contentDescription = description, modifier = modifier.size(size),
        colorFilter = ColorFilter.tint(color),
    )
}

/** ".6", "1", "1.4", "2": the leading zero and trailing ".0" dropped. */
fun formatZoom(z: Float): String {
    val tenths = (z * 10f).roundToInt()
    val text = if (tenths % 10 == 0) "${tenths / 10}" else "${tenths / 10}.${tenths % 10}"
    return if (text.startsWith("0.")) text.removePrefix("0") else text
}

/** Signed exposure value: "+0.7", "−1.3", "0.0", with a true minus sign for typography. */
fun formatEv(ev: Float): String {
    val tenths = (ev * 10f).roundToInt()
    if (tenths == 0) return "0.0"
    val sign = if (tenths > 0) "+" else "−"
    return sign + (abs(tenths) / 10) + "." + (abs(tenths) % 10)
}

private val SHUTTER_DENOMINATORS = intArrayOf(8000, 4000, 2000, 1000, 500, 250, 125, 60, 30, 15, 8, 4, 2)

/** Exposure time as cameras display it: "1/250" below a second, "2s" or "1.5s" above. */
fun formatShutter(exposureNs: Long): String {
    if (exposureNs <= 0L) return "—"
    val seconds = exposureNs / 1e9
    if (seconds >= 0.75) {
        val tenths = (seconds * 10).roundToLong()
        return if (tenths % 10 == 0L) "${tenths / 10}s" else "${tenths / 10}.${tenths % 10}s"
    }
    val wanted = 1.0 / seconds
    val nearest = SHUTTER_DENOMINATORS.minByOrNull { abs(Math.log(it / wanted)) } ?: 1
    return "1/$nearest"
}

/** Compact count for developing queue badge (`1..9+`). */
fun formatDevelopCount(count: Int): String = when {
    count <= 0 -> ""
    count > 9 -> "9+"
    else -> count.toString()
}

/** Recording timer in tabular `MM:SS` (or `H:MM:SS` at an hour and up). */
fun formatRecordingDuration(elapsedMs: Long): String {
    val totalSec = elapsedMs.coerceAtLeast(0L) / 1000L
    val hours = totalSec / 3600L
    val minutes = (totalSec % 3600L) / 60L
    val seconds = totalSec % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}

/** Remaining RAW video recording capacity: `"5 min left"`, or `"45 s left"` under a minute. */
fun formatRemainingTime(remainingSeconds: Long): String {
    val safe = remainingSeconds.coerceAtLeast(0L)
    return if (safe < 60L) "$safe s left" else "${safe / 60L} min left"
}

/**
 * Splits a film stock display name onto at most two balanced lines at a word boundary when compact
 * surfaces need wrapping without breaking words.
 */
fun splitFilmName(name: String): String {
    val words = name.trim().split(' ').filter { it.isNotEmpty() }
    if (words.size < 2 || name.length <= 7) return name.trim()
    val split = (1 until words.size).minBy { i ->
        maxOf(words.take(i).joinToString(" ").length, words.drop(i).joinToString(" ").length)
    }
    return words.take(split).joinToString(" ") + "\n" + words.drop(split).joinToString(" ")
}

enum class FilmType(val label: String, @DrawableRes val icon: Int) {
    Negative("Color", Symbol.Style.res),
    Slide("Slide", Symbol.Frame.res),
    Cinema("Cinema", Symbol.Cinema.res),
    BlackAndWhite("B&W", Symbol.Bw.res),
}

fun filmType(bw: Boolean, positive: Boolean, cine: Boolean) = when {
    bw -> FilmType.BlackAndWhite
    positive -> FilmType.Slide
    cine -> FilmType.Cinema
    else -> FilmType.Negative
}

val FilmStock.type: FilmType get() = filmType(bw, reversal, cine)

/** Short label: "Portra 800 +1", "Vision3 500T", "Infrared Color". */
val FilmStock.label: String
    get() = model
        .replace(" Push ", " +")
        .replace(" creative", "")
        .replace(" experimental", " exp.")
        .replace(" infrared", " IR")
        .trim()

private fun shortMaker(brand: String): String = when (brand.lowercase()) {
    "fujifilm" -> "Fuji"
    "lomography" -> "Lomo"
    else -> brand
}

/**
 * Label for 76 dp film cards and the film grid (the user, 2026-12-01): drops catalogue numbers and
 * redundant words so names wrap cleanly onto at most two lines, and puts the maker on line 1 for
 * bare codes ("CineStill\n800T", "Fuji\nC200") and generic names ("Lomo\nColor 100").
 */
internal fun filmCardLabel(stock: FilmStock): String {
    val cleaned = stock.label
        .replace(" Negative Film", "")
        .replace(" Reversal Film", "")
        .replace(" Professional", "")
        .replace(" exp.", "")
        .replace("Color Negative ", "Color ")
        .replace("Superia Reala ", "Reala ")
        .replace("Neopan 100 Acros", "Acros 100")
        .replace(" III 1443 IR", " IR")
        .replace(" IV 2460", " IV")
        .trim()
    val bareCode = ' ' !in cleaned && cleaned.any { it.isDigit() }
    val genericColor = cleaned.startsWith("Color ")
    return if ((bareCode || genericColor) && stock.brand.isNotEmpty()) {
        "${shortMaker(stock.brand)}\n$cleaned"
    } else {
        cleaned
    }
}
