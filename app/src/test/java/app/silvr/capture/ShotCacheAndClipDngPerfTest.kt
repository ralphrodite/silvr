package app.silvr.capture

import app.silvr.camera.RawClip
import app.silvr.film.Recipe
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ShotCacheAndClipDngPerfTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun shotReadCacheHitsRefreshesOnWriteUpdateExternalEditAndDelete() {
        Shot.clearCacheForTest()
        val roll = Roll(temp.newFolder("roll-cache"))
        val shot = roll.newShot(1_700_000_000_000L)
        assertNull(shot.read())

        val v1 = ShotInfo(Recipe("kodak_portra_400"), takenAt = 1_700_000_000_000L, front = false, frame = 1)
        shot.write(v1)
        val r1 = shot.read()
        val r2 = shot.read()
        assertEquals(v1, r1)
        assertSame("repeated read with unchanged mtime/len should return cached ShotInfo", r1, r2)

        // Same-millisecond update via Shot.update must never return stale cached ShotInfo.
        shot.update { it.copy(favorite = true, error = "check") }
        val r3 = shot.read()
        assertEquals(true, r3?.favorite)
        assertEquals("check", r3?.error)

        // Equal-length same-mtime update (e.g. rating 0.5 -> 0.8) must never hit stale cache.
        val beforeLen = shot.dir.resolve("shot.json").length()
        shot.update { it.copy(recipe = it.recipe.copy(rating = 0.5f)) }
        val lenAtHalf = shot.dir.resolve("shot.json").length()
        shot.update { it.copy(recipe = it.recipe.copy(rating = 0.8f)) }
        assertEquals(lenAtHalf, shot.dir.resolve("shot.json").length())
        assertEquals(0.8f, shot.read()?.recipe?.rating ?: -1f, 0f)
        assertNotNull(beforeLen)

        // External write to shot.json changing content length/mtime invalidates cache.
        val external = v1.copy(recipe = Recipe("ilford_hp5_plus"), favorite = false, error = "external edit with longer payload")
        val jsonFile = shot.dir.resolve("shot.json")
        jsonFile.writeText(external.toJson().toString(1))
        jsonFile.setLastModified(jsonFile.lastModified() + 5_000L)
        val r4 = shot.read()
        assertEquals("ilford_hp5_plus", r4?.recipe?.film)
        assertEquals("external edit with longer payload", r4?.error)

        // Deleting shot removes it from cache so a subsequent read returns null.
        roll.delete(shot)
        assertNull(shot.read())
    }

    @Test
    fun clipDngWriteWithFactsMatchesReadDngFactsFromDiskBitForBit() {
        val bigDen = 1_000_000_007 // >24-bit denominator exercises Double vs Float precision
        val colour = RawClip.Colour(
            make = "Silvr",
            model = "TestCam",
            orientation = 6,
            illuminant1 = 17, // Standard A (2856 K)
            illuminant2 = 21, // D65 (6504 K)
            colorMatrix1 = intArrayOf(
                850_000_003, bigDen, -210_000_001, bigDen, -80_000_003, bigDen,
                -420_000_007, bigDen, 1_210_000_009, bigDen, 220_000_005, bigDen,
                -60_000_001, bigDen, 180_000_003, bigDen, 610_000_007, bigDen,
            ),
            colorMatrix2 = intArrayOf(
                7200, 10000, -1800, 10000, -600, 10000,
                -3800, 10000, 11800, 10000, 2000, 10000,
                -500, 10000, 1600, 10000, 5800, 10000,
            ),
            calibration1 = IntArray(18),
            calibration2 = IntArray(18),
            forwardMatrix1 = IntArray(18),
            forwardMatrix2 = IntArray(18),
        )
        val header = RawClip.Header(
            width = 16,
            height = 12,
            bin = 2,
            fps = 24,
            cfa = 0,
            black = intArrayOf(64, 64, 64, 64),
            white = 1023,
            isoCeiling = 3200,
            colour = colour,
        )
        val meta = RawClip.FrameMeta(
            exposureNs = 8_333_333L,
            frameDurationNs = 41_666_667L,
            iso = 400,
            boost = 100,
            neutral = floatArrayOf(0.5123456f, 1.0f, 0.6789123f),
            lsmWidth = 0,
            lsmHeight = 0,
            lsm = FloatArray(0),
        )
        val mosaic = ShortArray(16 * 12) { (200 + it).toShort() }
        val written = ClipDng.writeWithFacts(header, meta, mosaic)
        val file = temp.newFile("frame.dng").apply { writeBytes(written.bytes) }

        val fromDisk = readDngFacts(file)
        assertNotNull(fromDisk)
        assertEquals(fromDisk!!.longSide, written.facts.longSide)
        val cDisk = fromDisk.color!!
        val cMem = written.facts.color!!
        assertArrayEquals(cDisk.asShotNeutral, cMem.asShotNeutral, 0f)
        assertEquals(cDisk.calibration.t1, cMem.calibration.t1)
        assertEquals(cDisk.calibration.t2, cMem.calibration.t2)
        assertArrayEquals(cDisk.calibration.cm1, cMem.calibration.cm1, 0f)
        assertArrayEquals(cDisk.calibration.cm2, cMem.calibration.cm2, 0f)
    }
}
