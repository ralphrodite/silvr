package app.silvr.capture

import app.silvr.film.Border
import app.silvr.film.FilmFormat
import app.silvr.film.Recipe
import app.silvr.film.UserRecipe
import app.silvr.film.WhiteBalance
import app.silvr.settings.Aspect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RollBrowserAndContactSheetTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun createEntry(
        name: String,
        takenAt: Long,
        recipe: Recipe,
        favorite: Boolean = false,
        rawGainEv: Float = 0f,
    ): RollEntry {
        val shot = Shot(temp.newFolder(name))
        shot.cameraJpeg.writeBytes(byteArrayOf(1, 2, 3))
        val info = ShotInfo(
            recipe = recipe,
            takenAt = takenAt,
            front = false,
            favorite = favorite,
            rawGainEv = rawGainEv,
        )
        shot.write(info)
        return RollEntry(shot, info)
    }

    @Test
    fun filtersRollEntriesByFavoritesRawHdrAndFilmStock() {
        val e1 = createEntry("s1", 1000L, Recipe("kodak_portra_400"), favorite = true, rawGainEv = 0f)
        val e2 = createEntry("s2", 2000L, Recipe("kodak_ektar_100"), favorite = false, rawGainEv = 2f)
        val e3 = createEntry("s3", 3000L, Recipe("kodak_portra_400"), favorite = false, rawGainEv = 0f)
        val entries = listOf(e3, e2, e1)

        assertEquals(listOf(e3, e2, e1), RollBrowser.filterEntries(entries, RollFilter.All))
        assertEquals(listOf(e1), RollBrowser.filterEntries(entries, RollFilter.Favorites))
        assertEquals(listOf(e2), RollBrowser.filterEntries(entries, RollFilter.RawHdr))
        assertEquals(listOf(e3, e1), RollBrowser.filterEntries(entries, RollFilter.Film, "kodak_portra_400"))
        assertEquals(listOf("kodak_portra_400", "kodak_ektar_100"), RollBrowser.distinctFilmIds(entries))
    }

    @Test
    fun batchApplyLookPreservesIndividualFramingAndUpdatesFilmLook() {
        val shotA = createEntry(
            "a",
            10_000L,
            Recipe(
                film = "kodak_gold_200",
                aspect = Aspect.ThreeTwo,
                straighten = -2.4f,
                zoom = 1.5f,
                fromCameraJpeg = true,
                border = Border.White,
            ),
        ).shot
        val shotB = createEntry(
            "b",
            20_000L,
            Recipe(
                film = "ilford_hp5_plus",
                aspect = Aspect.Square,
                straighten = 3.1f,
                zoom = 2.0f,
                fromCameraJpeg = false,
                border = Border.None,
            ),
        ).shot

        val look = UserRecipe(
            id = "warm",
            name = "Warm Cinematic",
            recipe = Recipe(
                film = "kodak_portra_400",
                rating = 0.6f,
                grain = 0.7f,
                halation = 1.2f,
                whiteBalance = WhiteBalance.Custom,
                temperature = 6100f,
                printWarmth = 3f,
                aspect = Aspect.FourThree,
                straighten = 0f,
                zoom = 1f,
                border = Border.Film35,
                format = FilmFormat.Small,
            ),
        )

        val updated = RollBrowser.applyLookToShots(listOf(shotA.also { s -> s.update { it.copy(error = "old error") } }, shotB), look)
        assertEquals(2, updated.size)

        val infoA = shotA.read()!!
        assertEquals("kodak_portra_400", infoA.recipe.film)
        assertEquals(0.6f, infoA.recipe.rating, 0f)
        assertEquals(3f, infoA.recipe.printWarmth, 0f)
        assertEquals(Aspect.ThreeTwo, infoA.recipe.aspect)
        assertEquals(-2.4f, infoA.recipe.straighten, 0f)
        assertEquals(1.5f, infoA.recipe.zoom, 0f)
        assertTrue(infoA.recipe.fromCameraJpeg)
        assertTrue(infoA.needsDevelop)
        assertNull(infoA.error)

        val infoB = shotB.read()!!
        assertEquals("kodak_portra_400", infoB.recipe.film)
        assertEquals(Aspect.Square, infoB.recipe.aspect)
        assertEquals(3.1f, infoB.recipe.straighten, 0f)
        assertEquals(2.0f, infoB.recipe.zoom, 0f)
        // Border.Film35 does not fit Square, so Border falls back cleanly.
        assertEquals(Border.None, infoB.recipe.border)
        assertTrue(infoB.needsDevelop)
    }

    @Test
    fun contactSheetLayoutComputesOrderedGridAndOptionalNotes() {
        val layout3 = ContactSheet.computeLayout(itemCount = 7, columns = 3, showNotes = true, canvasWidth = 1800)
        assertEquals(1800, layout3.width)
        assertEquals(7, layout3.cells.size)
        assertEquals("01A", layout3.cells[0].frameLabel)
        assertEquals("07A", layout3.cells[6].frameLabel)
        assertTrue(layout3.cells[1].left > layout3.cells[0].left)
        assertTrue(layout3.cells[3].top > layout3.cells[0].top)
        assertTrue(layout3.cells[0].imageTop > layout3.cells[0].top)

        val noNotes = ContactSheet.computeLayout(itemCount = 7, columns = 3, showNotes = false, canvasWidth = 1800)
        assertEquals(noNotes.cells[0].top, noNotes.cells[0].imageTop, 0f)
        assertTrue(layout3.height > noNotes.height)
    }

    @Test
    fun contactSheetLayoutCapsHeightAndPixelsForHugeRolls() {
        val huge = ContactSheet.computeLayout(itemCount = 300, columns = 3, showNotes = true)
        assertEquals(300, huge.cells.size)
        assertTrue("height ${huge.height} <= ${ContactSheet.MAX_CANVAS_HEIGHT}", huge.height <= ContactSheet.MAX_CANVAS_HEIGHT)
        assertTrue(
            "pixels ${huge.width.toLong() * huge.height} <= ${ContactSheet.MAX_CANVAS_PIXELS}",
            huge.width.toLong() * huge.height <= ContactSheet.MAX_CANVAS_PIXELS,
        )
        for (cell in huge.cells) {
            assertTrue(cell.left >= 0f && cell.left + cell.width <= huge.width)
            assertTrue(cell.top >= 0f && cell.top + cell.height <= huge.height)
        }
    }

    @Test
    fun loadEntriesPopulatesModifiedAtAndHasRaw() {
        val roll = Roll(temp.newFolder("roll-entries"))
        val rawShot = roll.newShot(10_000L).apply {
            raw.writeBytes(byteArrayOf(1, 2, 3))
            cameraJpeg.writeBytes(byteArrayOf(4, 5))
            write(ShotInfo(Recipe("kodak_portra_400"), takenAt = 10_000L, front = false))
        }
        val jpegShot = roll.newShot(20_000L).apply {
            cameraJpeg.writeBytes(byteArrayOf(6, 7))
            write(ShotInfo(Recipe("kodak_gold_200"), takenAt = 20_000L, front = true))
        }

        val entries = RollBrowser.loadEntries(roll).associateBy { it.shot.id }
        assertEquals(2, entries.size)
        val loadedRaw = entries.getValue(rawShot.id)
        assertTrue(loadedRaw.hasRaw)
        assertTrue(loadedRaw.modifiedAt > 0L)
        val loadedJpeg = entries.getValue(jpegShot.id)
        assertFalse(loadedJpeg.hasRaw)
        assertTrue(loadedJpeg.modifiedAt > 0L)
    }

    @Test
    fun findLastEditedPicksMostRecentlyModifiedShotAndFallsBack() {
        val shot1 = Shot(temp.newFolder("e1"))
        val shot2 = Shot(temp.newFolder("e2"))
        val shot3 = Shot(temp.newFolder("e3"))
        val unedited = listOf(
            RollEntry(shot1, ShotInfo(Recipe("kodak_portra_400"), takenAt = 10_000L, front = false), modifiedAt = 10_500L),
            RollEntry(shot2, ShotInfo(Recipe("kodak_gold_200"), takenAt = 20_000L, front = false), modifiedAt = 21_500L),
            RollEntry(shot3, ShotInfo(Recipe("ilford_hp5_plus"), takenAt = 30_000L, front = false), modifiedAt = 30_100L),
        )
        // None modified >2 s after capture -> falls back to currentShotId, or first if missing.
        assertEquals(shot2.id, RollBrowser.findLastEdited(unedited, shot2.id)?.shot?.id)
        assertEquals(shot1.id, RollBrowser.findLastEdited(unedited, "missing")?.shot?.id)

        // Once shot1 is modified >2 s after capture, it wins over newer unedited shots.
        val withEdit = unedited.map {
            if (it.shot.id == shot1.id) it.copy(modifiedAt = 40_000L) else it
        }
        assertEquals(shot1.id, RollBrowser.findLastEdited(withEdit, shot3.id)?.shot?.id)
    }

    @Test
    fun findLastEditedFallsBackToPhotosOnlyNeverAClip() {
        val photo = Shot(temp.newFolder("p1"))
        val clip = Shot(temp.newFolder("c1"))
        val clipEntry = RollEntry(
            clip,
            ShotInfo(Recipe("kodak_vision3_500t"), takenAt = 20_000L, front = false, clip = ClipMeta(fps = 24, width = 2048, height = 1536)),
            modifiedAt = 60_000L,
        )
        val photoEntry = RollEntry(photo, ShotInfo(Recipe("kodak_portra_400"), takenAt = 10_000L, front = false), modifiedAt = 10_500L)
        // The clip is newest, the one on screen, and its record changed long after it was taken.
        val entries = listOf(clipEntry, photoEntry)
        assertEquals(photo.id, RollBrowser.findLastEdited(entries, clip.id)?.shot?.id)
        assertEquals(photo.id, RollBrowser.findLastEdited(entries, "missing")?.shot?.id)
        assertNull("a roll of clips has no look to copy", RollBrowser.findLastEdited(listOf(clipEntry), clip.id))
    }

    @Test
    fun readShotExposureFallsBackToRawDngIfd0WhenNoCameraJpegExists() {
        val emptyShot = Shot(temp.newFolder("empty-exif"))
        val empty = readShotExposure(emptyShot)
        assertNull(empty.exposureSec)
        assertNull(empty.iso)

        val sampleUrl = javaClass.classLoader!!.getResource("burst-sample/frame-0.dng")
        assertNotNull("Expected checked-in burst-sample/frame-0.dng test resource", sampleUrl)
        val rawOnlyShot = Shot(temp.newFolder("raw-only-exif"))
        File(sampleUrl!!.toURI()).copyTo(rawOnlyShot.raw, overwrite = true)

        val exposure = readShotExposure(rawOnlyShot)
        assertNotNull("Expected shutter time from raw.dng IFD0", exposure.exposureSec)
        assertNotNull("Expected ISO from raw.dng IFD0", exposure.iso)
        assertTrue("Expected positive DNG exposure time, got ${exposure.exposureSec}", exposure.exposureSec!! > 0.0)
        assertEquals(5196, exposure.iso)
    }
}
