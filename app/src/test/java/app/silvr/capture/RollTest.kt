package app.silvr.capture

import app.silvr.film.Recipe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RollTest {
    @get:Rule val temp = TemporaryFolder()

    private val day = 24L * 60 * 60 * 1000
    private val now = 1_800_000_000_000L

    private fun shot(roll: Roll, takenAt: Long, raw: Int = 1000, jpeg: Int = 300, brackets: List<String> = emptyList()): Shot {
        val shot = roll.newShot(takenAt)
        shot.write(ShotInfo(Recipe("kodak_portra_400"), takenAt = takenAt, front = false, frame = 1, brackets = brackets))
        shot.raw.writeBytes(ByteArray(raw))
        if (jpeg > 0) shot.cameraJpeg.writeBytes(ByteArray(jpeg))
        brackets.forEach { shot.dir.resolve(it).writeBytes(ByteArray(raw)) }
        return shot
    }

    @Test
    fun usageCountsEverything() {
        val roll = Roll(temp.newFolder("roll"))
        shot(roll, now - 40 * day)
        shot(roll, now - 31 * day, jpeg = 0) // RAW HDR shot: no camera JPEG
        shot(roll, now - 2 * day)
        val usage = roll.usage(now)
        assertEquals(3, usage.shots)
        assertTrue(usage.bytes >= 3 * 1000 + 2 * 300)
    }

    @Test
    fun usageCountsOnlyTheShotsTheRollShows() {
        // A purged RAW HDR shot keeps its shot.json but has no image left, so the roll hides it:
        // Settings' count must agree with the roll's (the 2026-12-02 walkthrough found 220 against 203).
        val roll = Roll(temp.newFolder("roll"))
        shot(roll, now - 3 * day)
        val purged = shot(roll, now - 2 * day, jpeg = 0)
        purged.removeRaw()
        val usage = roll.usage(now)
        assertEquals(1, usage.shots)
        assertEquals(1, RollBrowser.loadEntries(roll).size)
        assertTrue(usage.bytes >= 1000 + 300)
    }

    @Test
    fun oldShotsThatNeverDevelopedKeepTheirRaws() {
        // These shots have no gallery photo (a failed develop): the RAW is all there is of them.
        val roll = Roll(temp.newFolder("roll"))
        val old = shot(roll, now - 40 * day)
        val oldHdr = shot(roll, now - 31 * day, jpeg = 0)
        assertEquals(0, roll.usage(now).oldRawShots)
        assertEquals(0L, roll.removeOldRaws(now))
        assertTrue(old.raw.exists() && oldHdr.raw.exists())
    }

    @Test
    fun aRawIsOldOnlyWhenItsPhotoIsInTheGallery() {
        val month = 30 * day
        assertTrue(rawIsOld(hasPhoto = true, waitingToMerge = false, takenAt = now - 40 * day, now = now, olderThanMs = month))
        assertFalse("never developed", rawIsOld(hasPhoto = false, waitingToMerge = false, takenAt = now - 40 * day, now = now, olderThanMs = month))
        assertFalse("waiting to merge", rawIsOld(hasPhoto = true, waitingToMerge = true, takenAt = now - 40 * day, now = now, olderThanMs = month))
        assertFalse("recent", rawIsOld(hasPhoto = true, waitingToMerge = false, takenAt = now - 2 * day, now = now, olderThanMs = month))
    }

    @Test
    fun aShotWaitingToMergeIsNeverOffered() {
        val roll = Roll(temp.newFolder("roll"))
        val pending = shot(roll, now - 40 * day, brackets = listOf("bracket-m2.dng"))
        assertEquals(0, roll.usage(now).oldRawShots)
        assertEquals(0L, roll.removeOldRaws(now))
        assertTrue(pending.raw.exists())
    }

    @Test
    fun rawFilesListsShotsWithARawButNotOnesStillDeveloping() {
        val roll = Roll(temp.newFolder("roll"))
        val old = shot(roll, now - 3 * day)
        val merging = shot(roll, now - 2 * day, brackets = listOf("stack-2.dng"))
        val developing = shot(roll, now - 60_000) // a minute ago, no photo yet
        val jpegOnly = shot(roll, now - day, raw = 0)
        val listed = roll.rawEntries(now)
        assertEquals(listOf(old.id), listed.map { it.shot.id })
        assertEquals(1000L, listed.single().rawBytes)
        val usage = roll.usage(now)
        assertEquals(listed.size, usage.rawShots)
        assertEquals(listed.sumOf { it.rawBytes }, usage.rawBytes)
        assertTrue(merging.raw.exists() && developing.raw.exists() && jpegOnly.cameraJpeg.exists())
    }

    @Test
    fun usageReportsZeroRawsForJpegOnlyRoll() {
        val roll = Roll(temp.newFolder("roll"))
        shot(roll, now - 3 * day, raw = 0, jpeg = 500)
        shot(roll, now - 2 * day, raw = 0, jpeg = 600)
        shot(roll, now - 1 * day, raw = 0, jpeg = 700)
        val usage = roll.usage(now)
        assertEquals(3, usage.shots)
        assertEquals(0, usage.rawShots)
        assertEquals(0L, usage.rawBytes)
        assertEquals(0, usage.oldRawShots)
        assertTrue(usage.bytes >= 1800L)
        assertTrue(roll.rawEntries(now).isEmpty())
    }

    @Test
    fun deletingSelectedRawsKeepsTheShots() {
        val roll = Roll(temp.newFolder("roll"))
        val a = shot(roll, now - 3 * day)
        val b = shot(roll, now - 2 * day)
        val c = shot(roll, now - 1 * day)
        assertEquals(2000L, roll.removeRaws(listOf(a, c)))
        assertEquals(listOf(b.id), roll.rawEntries(now).map { it.shot.id })
        // The shots stay on the roll, with their settings and camera JPEG.
        assertEquals(3, roll.shots().size)
        assertTrue(a.read() != null && a.cameraJpeg.exists() && !a.raw.exists())
    }

    @Test
    fun deletingAShotRemovesItFromTheRoll() {
        val roll = Roll(temp.newFolder("roll"))
        val a = shot(roll, now - 2 * day)
        val b = shot(roll, now - 1 * day)
        assertEquals(listOf(b.id, a.id), roll.shots().map { it.id }) // newest first
        assertTrue(roll.delete(a))
        assertEquals(listOf(b.id), roll.shots().map { it.id })
    }

    @Test
    fun removeRawTakesBracketsToo() {
        val roll = Roll(temp.newFolder("roll"))
        val s = roll.newShot(now)
        s.raw.writeBytes(ByteArray(10))
        s.dir.resolve("stack-2.dng").writeBytes(ByteArray(20))
        s.cameraJpeg.writeBytes(ByteArray(5))
        assertEquals(30L, s.rawBytes)
        assertEquals(30L, s.removeRaw())
        assertEquals(5L, s.sizeBytes)
    }

    @Test
    fun writeOverwritesExistingShotJsonAndPreservesAllFields() {
        val dir = temp.newFolder("roll-overwrite")
        val shot = Roll(dir).newShot(1_700_000_000_000L)
        val initial = ShotInfo(Recipe("kodak_portra_400"), takenAt = 1_700_000_000_000L, front = false, frame = 1)
        shot.write(initial)

        val updated = ShotInfo(
            recipe = Recipe("kodak_verita_200d", printWarmth = 0.5f, printTint = -0.25f, rating = 0.5f, fromCameraJpeg = true),
            takenAt = 1_700_000_000_000L,
            front = true,
            frame = 7,
            error = "transient error",
            brackets = listOf("stack-0.dng", "stack-1.dng"),
            rawGainEv = 2.0f,
            baselineExposureEv = 0.25f,
            favorite = true,
            tilt = -1.5f,
        )
        shot.write(updated)

        val loaded = shot.read()
        assertNotNull(loaded)
        assertEquals(updated.recipe, loaded!!.recipe)
        assertEquals(true, loaded.front)
        assertEquals(7, loaded.frame)
        assertEquals("transient error", loaded.error)
        assertEquals(listOf("stack-0.dng", "stack-1.dng"), loaded.brackets)
        assertEquals(2.0f, loaded.rawGainEv, 1e-6f)
        assertEquals(0.25f, loaded.baselineExposureEv!!, 1e-6f)
        assertEquals(true, loaded.favorite)
        assertEquals(-1.5f, loaded.tilt!!, 1e-6f)
    }

    @Test
    fun rawBaselineExposureEvUsesCachedValueOnlyWhenRawExists() {
        val roll = Roll(temp.newFolder("roll-baseline"))
        val shot = roll.newShot(now)
        val cached = ShotInfo(Recipe("kodak_portra_400"), takenAt = now, front = false, baselineExposureEv = 0.25f)
        shot.write(cached)

        assertEquals(0f, shot.rawBaselineExposureEv(cached), 1e-6f)
        shot.raw.writeBytes(byteArrayOf(1, 2, 3, 4))
        assertEquals(0.25f, shot.rawBaselineExposureEv(cached), 1e-6f)
    }

    @Test
    fun sensorGainSurvivesJsonAndAddsToTheRawBaseline() {
        val roll = Roll(temp.newFolder("roll-sensor-gain"))
        val shot = roll.newShot(now)
        shot.write(ShotInfo(Recipe("kodak_portra_400"), takenAt = now, front = true, baselineExposureEv = 0.25f, sensorGainEv = 1.94f))
        val loaded = shot.read()!!
        assertEquals(1.94f, loaded.sensorGainEv, 1e-6f)
        assertEquals(0f, shot.rawBaselineExposureEv(loaded), 1e-6f) // no RAW: nothing to add to
        shot.raw.writeBytes(byteArrayOf(1, 2, 3, 4))
        assertEquals(2.19f, shot.rawBaselineExposureEv(loaded), 1e-6f)
    }

    @Test
    fun unfinishedListsShotsTheAppDiedDevelopingOldestFirst() {
        val roll = Roll(temp.newFolder("roll-unfinished"))
        val older = shot(roll, now - 2 * day)
        val newer = shot(roll, now - day)
        val failed = shot(roll, now - 4 * day).also { it.write(it.read()!!.copy(error = "engine")) }
        val empty = shot(roll, now - 5 * day, raw = 0, jpeg = 0)
        assertEquals(listOf(older.id, newer.id), roll.unfinished().map { it.id })
        assertTrue(failed.read() != null && empty.read() != null)
    }

    @Test
    fun inputRespectsFromCameraJpegAndSourceFallbacks() {
        val dir = temp.newFolder("roll-input")
        val shot = Roll(dir).newShot(1_700_000_001_000L)
        val rawRecipe = Recipe("kodak_portra_400", fromCameraJpeg = false)
        val jpegRecipe = Recipe("kodak_portra_400", fromCameraJpeg = true)

        assertNull(shot.input(rawRecipe))

        shot.raw.writeBytes(byteArrayOf(1, 2, 3))
        assertEquals(shot.raw, shot.input(rawRecipe))
        assertEquals(shot.raw, shot.input(jpegRecipe))

        shot.cameraJpeg.writeBytes(byteArrayOf(4, 5, 6))
        assertEquals(shot.raw, shot.input(rawRecipe))
        assertEquals(shot.cameraJpeg, shot.input(jpegRecipe))

        shot.removeRaw()
        assertEquals(shot.cameraJpeg, shot.input(rawRecipe))
    }

    @Test
    fun needsDevelopRoundTripsThroughJsonAndDefaultsFalse() {
        val roll = Roll(temp.newFolder("roll-needs-develop"))
        val shot = roll.newShot(now)
        shot.write(ShotInfo(Recipe("kodak_portra_400"), takenAt = now, front = false, needsDevelop = true))
        assertTrue(shot.read()!!.needsDevelop)

        // Legacy JSON without "needsDevelop" must default to false.
        val legacyFile = shot.dir.resolve("shot.json")
        val legacyJson = org.json.JSONObject(legacyFile.readText()).apply { remove("needsDevelop") }
        legacyFile.writeText(legacyJson.toString(1))
        assertFalse(shot.read()!!.needsDevelop)
    }

    @Test
    fun shotNeedsResumeIncludesPendingRedevelopsAndSkipsErrorsOrMissingSources() {
        assertFalse(shotNeedsResume(hasPhoto = true, needsDevelop = false, hasError = false, hasSource = true))
        assertTrue(shotNeedsResume(hasPhoto = true, needsDevelop = true, hasError = false, hasSource = true))
        assertFalse(shotNeedsResume(hasPhoto = true, needsDevelop = true, hasError = true, hasSource = true))
        assertTrue(shotNeedsResume(hasPhoto = false, needsDevelop = false, hasError = false, hasSource = true))
        assertFalse(shotNeedsResume(hasPhoto = true, needsDevelop = true, hasError = false, hasSource = false))
    }

    @Test
    fun rawEntriesHidesOldShotWaitingToRedevelop() {
        val roll = Roll(temp.newFolder("roll-redevelop-busy"))
        val old = shot(roll, now - 3 * day)
        old.update { it.copy(needsDevelop = true, error = null) }

        assertEquals(emptyList<String>(), roll.rawEntries(now).map { it.shot.id })
        assertEquals(listOf(old.id), roll.unfinished().map { it.id })

        // On JVM android.net.Uri.parse returns null, so developed stays null here; rawEntries still
        // drops the busy flag once needsDevelop clears because takenAt is past BUSY_MS.
        old.update { it.copy(needsDevelop = false) }
        assertEquals(listOf(old.id), roll.rawEntries(now).map { it.shot.id })

        old.update { it.copy(needsDevelop = true, error = "engine") }
        assertEquals(listOf(old.id), roll.rawEntries(now).map { it.shot.id })
        assertEquals(emptyList<String>(), roll.unfinished().map { it.id })
    }

    @Test
    fun shotSceneRoundTripsThroughJsonAndDefaultsNullOnLegacyShot() {
        val roll = Roll(temp.newFolder("roll-scene"))
        val shot = roll.newShot(now)
        val scene = ShotScene(
            ev100 = 3.2f,
            ambientKelvin = 3050,
            offPlanckianTint = 0.18f,
            kelvinJitter = 95f,
            faceCount = 2,
            focusDiopters = 1.25f,
            dynamicRangeEv = 6.4f,
            highlightFraction = 0.03f,
            shadowFraction = 0.35f,
            meanChroma = 0.21f,
            wbLocked = true,
            toneMeasured = false,
        )
        shot.write(ShotInfo(Recipe("cinestill_800t"), takenAt = now, front = false, scene = scene))
        val loaded = shot.read()!!.scene
        assertNotNull(loaded)
        assertEquals(scene.ev100, loaded!!.ev100, 1e-4f)
        assertEquals(scene.ambientKelvin, loaded.ambientKelvin)
        assertEquals(scene.offPlanckianTint, loaded.offPlanckianTint, 1e-4f)
        assertEquals(scene.kelvinJitter, loaded.kelvinJitter, 1e-4f)
        assertEquals(scene.faceCount, loaded.faceCount)
        assertEquals(scene.focusDiopters!!, loaded.focusDiopters!!, 1e-4f)
        assertEquals(scene.dynamicRangeEv, loaded.dynamicRangeEv, 1e-4f)
        assertEquals(scene.highlightFraction, loaded.highlightFraction, 1e-4f)
        assertEquals(scene.shadowFraction, loaded.shadowFraction, 1e-4f)
        assertEquals(scene.meanChroma, loaded.meanChroma, 1e-4f)
        assertTrue(loaded.wbLocked)
        assertFalse(loaded.toneMeasured)

        // Nullable fields omit cleanly and restore as null.
        val sparse = scene.copy(ambientKelvin = null, focusDiopters = null, toneMeasured = true)
        shot.write(ShotInfo(Recipe("kodak_portra_400"), takenAt = now, front = false, scene = sparse))
        val loadedSparse = shot.read()!!.scene!!
        assertNull(loadedSparse.ambientKelvin)
        assertNull(loadedSparse.focusDiopters)
        assertTrue(loadedSparse.toneMeasured)

        // Legacy shot.json without "scene" reads cleanly as null.
        val file = shot.dir.resolve("shot.json")
        val legacy = org.json.JSONObject(file.readText()).apply { remove("scene") }
        file.writeText(legacy.toString(1))
        assertNull(shot.read()!!.scene)
    }
}
