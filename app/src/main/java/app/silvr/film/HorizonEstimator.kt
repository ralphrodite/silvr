package app.silvr.film

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Estimates the clockwise straightening rotation (degrees in `-10f .. +10f`) needed to level a
 * tilted horizon or dominant architectural verticals from an `ARGB_8888` pixel buffer.
 */
internal fun estimateHorizonTilt(pixels: IntArray, width: Int, height: Int): Float {
    if (width < 8 || height < 8 || pixels.size < width * height) return 0f

    // Box-downsample to <= 128 px on the long edge so sub-pixel edge positions integrate cleanly
    // and high-frequency film/sensor grain averages out before gradient calculation.
    val block = max(1, max(width, height) / 128)
    val bw = width / block
    val bh = height / block
    if (bw < 12 || bh < 12) return 0f

    val blockArea = (block * block).toFloat()
    val rawLuma = FloatArray(bw * bh)
    for (by in 0 until bh) {
        val y0 = by * block
        for (bx in 0 until bw) {
            val x0 = bx * block
            var acc = 0f
            for (dy in 0 until block) {
                val row = (y0 + dy) * width + x0
                for (dx in 0 until block) {
                    val p = pixels[row + dx]
                    acc += 0.2126f * ((p ushr 16) and 0xFF) +
                        0.7152f * ((p ushr 8) and 0xFF) +
                        0.0722f * (p and 0xFF)
                }
            }
            rawLuma[by * bw + bx] = acc / blockArea
        }
    }

    // Light separable [1, 2, 1]/4 smooth avoids stair-step aliasing on razor-sharp graphics.
    val horiz = FloatArray(bw * bh)
    for (y in 0 until bh) {
        val row = y * bw
        for (x in 0 until bw) {
            val l = rawLuma[row + max(0, x - 1)]
            val c = rawLuma[row + x]
            val r = rawLuma[row + min(bw - 1, x + 1)]
            horiz[row + x] = (l + 2f * c + r) * 0.25f
        }
    }
    val smooth = FloatArray(bw * bh)
    for (y in 0 until bh) {
        val tRow = max(0, y - 1) * bw
        val cRow = y * bw
        val bRow = min(bh - 1, y + 1) * bw
        for (x in 0 until bw) {
            smooth[cRow + x] = (horiz[tRow + x] + 2f * horiz[cRow + x] + horiz[bRow + x]) * 0.25f
        }
    }

    val mx = max(2, (bw * 0.06f).toInt())
    val my = max(2, (bh * 0.06f).toInt())
    if (bw - mx <= mx || bh - my <= my) return 0f

    var sumSin = 0.0
    var sumCos = 0.0
    var totalWeight = 0.0
    for (y in my until bh - my) {
        val t = (y - 1) * bw
        val c = y * bw
        val b = (y + 1) * bw
        for (x in mx until bw - mx) {
            // 3x3 Sobel normalized by 4 so response scale stays comparable to central differences.
            val gx = ((smooth[t + x + 1] + 2f * smooth[c + x + 1] + smooth[b + x + 1]) -
                (smooth[t + x - 1] + 2f * smooth[c + x - 1] + smooth[b + x - 1])) * 0.25f
            val gy = ((smooth[b + x - 1] + 2f * smooth[b + x] + smooth[b + x + 1]) -
                (smooth[t + x - 1] + 2f * smooth[t + x] + smooth[t + x + 1])) * 0.25f
            val mag2 = (gx * gx + gy * gy).toDouble()
            if (mag2 < 40.0) continue

            // Fold gradient orientations modulo 90 deg into [-45 deg, +45 deg] using 4*angle so
            // all edges weight unbiased across the full [-45 deg, +45 deg] period.
            var angle = atan2(gy.toDouble(), gx.toDouble())
            angle = ((angle % (PI / 2.0)) + PI / 2.0) % (PI / 2.0)
            if (angle > PI / 4.0) angle -= PI / 2.0

            sumSin += mag2 * sin(4.0 * angle)
            sumCos += mag2 * cos(4.0 * angle)
            totalWeight += mag2
        }
    }
    if (totalWeight <= 0.0) return 0f
    // Require clear rectilinear agreement so isotropic textures/foliage stay level at 0 deg.
    if (hypot(sumSin, sumCos) < totalWeight * 0.25) return 0f

    // Folded gradient angle measures -tilt relative to screen axes, whereas clockwise straightening
    // rotates by +tilt to flatten the scene.
    val rad = -0.25 * atan2(sumSin, sumCos)
    return Math.toDegrees(rad).toFloat().coerceIn(-10f, 10f)
}
