package app.silvr.film

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LutCubeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun parsesRedFastestAndClamps() {
        val cube = temp.newFile("look.cube")
        val rows = buildList {
            for (b in 0..1) for (g in 0..1) for (r in 0..1) add("$r.0 $g.0 ${b * 0.5}")
        }
        cube.writeText("# negs\nTITLE \"look\"\nLUT_3D_SIZE 2\nDOMAIN_MIN 0 0 0\nDOMAIN_MAX 1 1 1\n" + rows.joinToString("\n") + "\n")
        val volume = LutCache.parseCube(cube)
        assertEquals(2 * 2 * 2 * 3, volume.remaining())
        val bytes = ByteArray(volume.remaining()).also { volume.get(it) }.map { it.toInt() and 0xFF }
        // Entry 1 is r=1, g=0, b=0 (red fastest); the last is r=1, g=1, b=1 → blue 0.5 → 128.
        assertEquals(listOf(255, 0, 0), bytes.subList(3, 6))
        assertEquals(listOf(255, 255, 128), bytes.subList(21, 24))
    }

    @Test
    fun outOfRangeValuesAreClamped() {
        val cube = temp.newFile("wide.cube")
        cube.writeText("LUT_3D_SIZE 1\n1.7 -0.2 0.5\n")
        val bytes = ByteArray(3).also { LutCache.parseCube(cube).get(it) }.map { it.toInt() and 0xFF }
        assertEquals(listOf(255, 0, 128), bytes)
    }

    @Test
    fun aShortTableIsAnError() {
        val cube = temp.newFile("short.cube")
        cube.writeText("LUT_3D_SIZE 2\n0 0 0\n1 1 1\n")
        assertThrows(IllegalStateException::class.java) { LutCache.parseCube(cube) }
    }

    @Test
    fun malformedRowOrTooManyEntriesIsAnError() {
        val malformed = temp.newFile("malformed.cube")
        malformed.writeText("LUT_3D_SIZE 1\n0.5 0.5\n")
        assertThrows(IllegalStateException::class.java) { LutCache.parseCube(malformed) }

        val extra = temp.newFile("extra.cube")
        extra.writeText("LUT_3D_SIZE 1\n0 0 0\n1 1 1\n")
        assertThrows(IllegalStateException::class.java) { LutCache.parseCube(extra) }
    }

    @Test
    fun headroomPutsWhiteFourStopsOverGrey() {
        // Baked LUTs take linear light with 1.0 at 0.18 × 2⁴; negs' export is exposed up to match.
        assertEquals(Math.log(0.18 * 16) / Math.log(2.0), LutCache.HEADROOM_EV.toDouble(), 1e-6)
    }
}
