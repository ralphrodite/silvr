package app.silvr.capture

import app.silvr.film.Recipe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The last RAW HDR burst kept for replay, and putting the reference back after an unfinished native merge. */
class DeveloperBurstTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun burstShot(name: String, reference: String, vararg brackets: String): Pair<Shot, List<File>> {
        val shot = Shot(temp.newFolder(name))
        shot.raw.writeText(reference)
        return shot to brackets.mapIndexed { i, text -> File(shot.dir, "bracket-$i.dng").apply { writeText(text) } }
    }

    @Test
    fun keepBurstReplacesThePreviousBurstsReferenceWhenNothingWasMerged() {
        val lastBurst = temp.newFolder("last-burst")
        File(lastBurst, Developer.FRAME_0).writeText("previous burst's reference")
        File(lastBurst, "frame-2.dng").writeText("previous burst's second bracket")
        val (shot, brackets) = burstShot("shot", "this shot's reference", "this shot's bracket")

        Developer.keepBurst(lastBurst, shot, brackets, report = null)

        assertEquals("this shot's reference", File(lastBurst, Developer.FRAME_0).readText())
        assertEquals("this shot's bracket", File(lastBurst, "frame-1.dng").readText())
        assertFalse(File(lastBurst, "frame-2.dng").exists())
        assertFalse(brackets.single().exists())
        assertEquals("${shot.id}\nnot merged\n", File(lastBurst, "notes.txt").readText())
    }

    @Test
    fun keepBurstMovesInTheFrameNegsKeptAsCaptured() {
        val lastBurst = temp.newFolder("last-burst")
        File(lastBurst, Developer.FRAME_0).writeText("previous burst's reference")
        File(lastBurst, "frame-3.dng").writeText("an older burst's leftover")
        // raw.dng is the merge by now: it must not become frame-0.
        val (shot, brackets) = burstShot("shot", "merged", "bracket a", "bracket b")
        shot.unmergedRaw.writeText("reference as captured, from negs")

        Developer.keepBurst(lastBurst, shot, brackets, report = null, reportText = "merged 3 frames", capturedReference = shot.unmergedRaw)

        assertEquals("reference as captured, from negs", File(lastBurst, Developer.FRAME_0).readText())
        assertFalse(shot.unmergedRaw.exists())
        assertEquals("merged", shot.raw.readText())
        assertEquals("bracket a", File(lastBurst, "frame-1.dng").readText())
        assertEquals("bracket b", File(lastBurst, "frame-2.dng").readText())
        assertFalse(File(lastBurst, "frame-3.dng").exists())
        assertEquals("${shot.id}\nmerged 3 frames\n", File(lastBurst, "notes.txt").readText())
    }

    @Test
    fun keepBurstKeepsALongExposuresFirstFourFrames() {
        val lastBurst = temp.newFolder("last-burst")
        val (shot, brackets) = burstShot("shot", "first frame", *Array(9) { "frame ${it + 2}" })

        Developer.keepBurst(lastBurst, shot, brackets, report = null, reportText = Developer.LONG_EXPOSURE_UNMERGED, keep = 3)

        assertEquals("first frame", File(lastBurst, Developer.FRAME_0).readText())
        assertEquals("frame 4", File(lastBurst, "frame-3.dng").readText())
        assertFalse(File(lastBurst, "frame-4.dng").exists())
        // The frames left out are deleted, not left in the shot's folder.
        assertTrue(brackets.none { it.exists() })
        assertEquals(
            "${shot.id}\n${Developer.LONG_EXPOSURE_UNMERGED}\nkept the first 4 of 10 frames\n",
            File(lastBurst, "notes.txt").readText(),
        )
    }

    @Test
    fun keepBurstWithoutBracketsLeavesTheLastBurstAlone() {
        val lastBurst = temp.newFolder("last-burst")
        File(lastBurst, Developer.FRAME_0).writeText("previous burst")
        File(lastBurst, "frame-1.dng").writeText("previous bracket")
        File(lastBurst, "notes.txt").writeText("previous notes")
        val (shot, _) = burstShot("shot", "single frame")

        Developer.keepBurst(lastBurst, shot, emptyList(), report = null)

        assertEquals("previous burst", File(lastBurst, Developer.FRAME_0).readText())
        assertEquals("previous bracket", File(lastBurst, "frame-1.dng").readText())
        assertEquals("previous notes", File(lastBurst, "notes.txt").readText())
    }

    @Test
    fun restoreUnmergedReferencePutsTheFrameAsCapturedBack() {
        // negs wrote the frame as captured, replaced raw.dng with its merge, then the merge went unrecorded.
        val (shot, _) = burstShot("shot", "merged")
        shot.unmergedRaw.writeText("as captured")

        assertTrue(Developer.restoreUnmergedReference(shot))
        assertEquals("as captured", shot.raw.readText())
        assertFalse(shot.unmergedRaw.exists())
        // Nothing left to put back: a second develop merges this raw.dng, not the merge.
        assertFalse(Developer.restoreUnmergedReference(shot))
        assertEquals("as captured", shot.raw.readText())
    }

    @Test
    fun restoreUnmergedReferenceLeavesRawDngAloneWithoutAFrameFromNegs() {
        val (shot, _) = burstShot("shot", "as captured")
        assertFalse(Developer.restoreUnmergedReference(shot))

        // An empty file (negs never got to write it) is dropped, not restored.
        shot.unmergedRaw.writeBytes(ByteArray(0))
        assertFalse(Developer.restoreUnmergedReference(shot))
        assertFalse(shot.unmergedRaw.exists())
        assertEquals("as captured", shot.raw.readText())
    }

    @Test
    fun rawPurgeCountsAndRemovesTheFrameNegsKept() {
        val (shot, _) = burstShot("shot", "merged")
        shot.unmergedRaw.writeText("as captured")
        assertEquals(shot.raw.length() + shot.unmergedRaw.length(), shot.rawBytes)
        shot.removeRaw()
        assertFalse(shot.unmergedRaw.exists())
    }

    @Test
    fun backupUnmergedReferenceCopiesViaTempFileInShotDirAndSkipsExistingBackup() {
        val (shot, _) = burstShot("shot", "reference as captured")
        var copiedToTemp = false

        assertTrue(
            Developer.backupUnmergedReference(shot) { src, dst ->
                copiedToTemp = true
                assertEquals(shot.dir, dst.parentFile)
                assertFalse(dst == shot.unmergedRaw)
                assertFalse(shot.unmergedRaw.exists())
                src.copyTo(dst, overwrite = true)
            },
        )
        assertTrue(copiedToTemp)
        assertEquals("reference as captured", shot.unmergedRaw.readText())
        assertFalse(Developer.unmergedBackupTemp(shot).exists())

        // Once a non-empty backup exists, another backup attempt keeps it instead of overwriting with a merged raw.dng.
        shot.raw.writeText("merged raw")
        assertFalse(Developer.backupUnmergedReference(shot))
        assertEquals("reference as captured", shot.unmergedRaw.readText())
    }

    @Test
    fun backupUnmergedReferenceFailureMidCopyLeavesNoBackupForRestore() {
        val (shot, _) = burstShot("shot", "reference as captured")

        val thrown = runCatching {
            Developer.backupUnmergedReference(shot) { _, dst ->
                dst.writeText("ref")
                throw java.io.IOException("killed mid-copy")
            }
        }.exceptionOrNull()

        assertTrue(thrown is java.io.IOException)
        assertFalse(shot.unmergedRaw.exists())
        assertFalse(Developer.unmergedBackupTemp(shot).exists())
        assertFalse(Developer.restoreUnmergedReference(shot))
        assertEquals("reference as captured", shot.raw.readText())
    }

    @Test
    fun backupUnmergedReferenceRejectsTruncatedCopyAndRestoreCleansHardKillTempFile() {
        val (shot, _) = burstShot("shot", "reference as captured")

        val thrown = runCatching {
            Developer.backupUnmergedReference(shot) { _, dst ->
                dst.writeText("ref")
            }
        }.exceptionOrNull()

        assertTrue(thrown is IllegalStateException)
        assertFalse(shot.unmergedRaw.exists())
        assertFalse(Developer.unmergedBackupTemp(shot).exists())

        // Simulated hard process kill leaving only the .tmp file behind.
        Developer.unmergedBackupTemp(shot).writeText("partial")
        assertFalse(Developer.restoreUnmergedReference(shot))
        assertFalse(Developer.unmergedBackupTemp(shot).exists())
        assertEquals("reference as captured", shot.raw.readText())
    }

    @Test
    fun applyDevelopedClearsNeedsDevelopOnlyWhenRecipeMatches() {
        val r1 = Recipe("kodak_portra_400", rating = 0.3f)
        val r2 = Recipe("kodak_gold_200", rating = 0.0f)

        val sameRecipe = ShotInfo(recipe = r1, takenAt = 1000L, front = false, error = "old", needsDevelop = true)
        val cleared = Developer.applyDeveloped(sameRecipe, uri = null, developedRecipe = r1)
        assertFalse(cleared.needsDevelop)
        assertNull(cleared.error)

        val concurrentEdit = ShotInfo(recipe = r2, takenAt = 1000L, front = false, error = "old", needsDevelop = true)
        val kept = Developer.applyDeveloped(concurrentEdit, uri = null, developedRecipe = r1)
        assertTrue(kept.needsDevelop)
        assertNull(kept.error)
    }
}
