package app.silvr.capture

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Alignment on quarter-size luma planes the size the POCO's 4096×3072 RAWs give (2048×1536):
 * a textured scene, a hand-shaken copy of it with noise, and the shift [RawMerge.align] finds.
 */
class AlignTest {
    private val width = 2048
    private val height = 1536

    /** Smooth random texture: value noise at two scales plus a gentle gradient, in quad-sum DN. */
    private class Texture(seed: Int) {
        private val random = Random(seed)
        private val coarse = FloatArray(GRID * GRID) { random.nextFloat() }
        private val fine = FloatArray(GRID * GRID) { random.nextFloat() }

        fun at(x: Float, y: Float): Float =
            800f + 1600f * noise(coarse, x / 48f, y / 48f) + 500f * noise(fine, x / 7f, y / 7f) + 0.2f * x + 0.1f * y

        private fun noise(grid: FloatArray, x: Float, y: Float): Float {
            val x0 = floor(x).toInt()
            val y0 = floor(y).toInt()
            val fx = x - x0
            val fy = y - y0
            fun g(i: Int, j: Int) = grid[Math.floorMod(j, GRID) * GRID + Math.floorMod(i, GRID)]
            val top = g(x0, y0) * (1 - fx) + g(x0 + 1, y0) * fx
            val bottom = g(x0, y0 + 1) * (1 - fx) + g(x0 + 1, y0 + 1) * fx
            return top * (1 - fy) + bottom * fy
        }

        companion object { const val GRID = 509 }
    }

    /** The scene seen with the camera moved by ([sx], [sy]) quads, with sensor noise of [sigma]. */
    private fun plane(texture: Texture, sx: Int, sy: Int, sigma: Float, seed: Int): RawMerge.Plane {
        val random = Random(seed)
        val data = FloatArray(width * height) { i ->
            val x = i % width
            val y = i / width
            val noise = sqrt(-2.0 * kotlin.math.ln(1.0 - random.nextDouble())) * kotlin.math.cos(2 * Math.PI * random.nextDouble())
            maxOf(0f, texture.at((x - sx).toFloat(), (y - sy).toFloat()) + (noise * sigma).toFloat())
        }
        return RawMerge.Plane(width, height, data)
    }

    private fun check(sx: Int, sy: Int, sigma: Float) {
        val texture = Texture(7)
        val ref = RawMerge.Plane.pyramid(plane(texture, 0, 0, sigma, 1))
        val frame = RawMerge.Plane.pyramid(plane(texture, sx, sy, sigma, 2))
        val started = System.nanoTime()
        val found = RawMerge.align(ref, frame)
        println("align ($sx, $sy) noise $sigma: ${(System.nanoTime() - started) / 1_000_000} ms")
        // In Bayer pixels: twice the quad shift.
        assertEquals("shift ($sx, $sy) quads, noise $sigma", 2 * sx to 2 * sy, found)
    }

    @Test
    fun stillCamera() = check(0, 0, 40f)

    @Test
    fun tilesFollowARotation() {
        // The phone turned 0.6° between frames: the corners move ~13 quads, the middle not at all.
        val texture = Texture(11)
        val angle = Math.toRadians(0.6)
        val cos = Math.cos(angle).toFloat()
        val sin = Math.sin(angle).toFloat()
        val cx = width / 2f
        val cy = height / 2f
        val turned = RawMerge.Plane(width, height, FloatArray(width * height) { i ->
            // The frame at q shows the scene at R⁻¹(q − c) + c.
            val vx = i % width - cx
            val vy = i / width - cy
            texture.at(cx + vx * cos + vy * sin, cy - vx * sin + vy * cos)
        })
        val ref = RawMerge.Plane.pyramid(plane(texture, 0, 0, 40f, 1))
        val frame = RawMerge.Plane.pyramid(turned)
        val global = RawMerge.align(ref, frame)
        val tiles = runBlocking { RawMerge.alignTiles(ref, frame, global.first / 2, global.second / 2) }
        var good = 0
        for (t in tiles.dx.indices) {
            // Expected shift at the tile's centre p: (R − I)(p − c).
            val px = (t % tiles.tilesX + 0.5f) * RawMerge.TILE - cx
            val py = (t / tiles.tilesX + 0.5f) * RawMerge.TILE - cy
            val ex = (px * cos - py * sin - px).roundToInt()
            val ey = (px * sin + py * cos - py).roundToInt()
            if (abs(tiles.dx[t] - ex) <= 1 && abs(tiles.dy[t] - ey) <= 1) good++
        }
        assertTrue("$good of ${tiles.dx.size} tiles within a quad", good >= tiles.dx.size * 9 / 10)
    }

    @Test
    fun tilesRecoverFromAWrongGlobalShift() {
        // SILVR_20261106_204516_851.jpg: a still camera, but a laptop screen's flicker banded the
        // frames differently and the global search slid two of them 45 quads along the bands. The
        // tiles could only look ±19 quads around that, and the keys came out three times.
        val texture = Texture(13)
        val ref = RawMerge.Plane.pyramid(plane(texture, 0, 0, 40f, 1))
        val frame = RawMerge.Plane.pyramid(plane(texture, 1, -1, 40f, 2))
        val tiles = runBlocking { RawMerge.alignTiles(ref, frame, 2, -45) }
        val good = tiles.dx.indices.count { abs(tiles.dx[it] - 1) <= 1 && abs(tiles.dy[it] + 1) <= 1 }
        assertTrue("$good of ${tiles.dx.size} tiles found the true shift", good >= tiles.dx.size * 9 / 10)
    }

    @Test
    fun handShake() {
        // Shifts seen on the phone: up to 18 px (9 quads); and a larger one.
        check(3, 0, 40f)
        check(-7, 3, 40f)
        check(-9, 2, 40f)
        check(24, -17, 40f)
    }

    @Test
    fun noisyDimFrames() {
        // Dim stacks: noise a fifth of the texture's contrast.
        check(-5, 4, 300f)
    }
}
