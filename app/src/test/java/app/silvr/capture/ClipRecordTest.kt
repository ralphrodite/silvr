package app.silvr.capture

import app.silvr.camera.RawClip
import app.silvr.camera.RecordedClipResult
import app.silvr.film.Recipe
import app.silvr.film.UserRecipe
import app.silvr.film.VideoAspect
import app.silvr.film.VideoGate
import app.silvr.film.VideoStocks
import app.silvr.film.WhiteBalance
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Clip records on the roll (docs/plan-video-mode.md Step 2C): stored, listed and kept apart from photos. */
class ClipRecordTest {
    @get:Rule val temp = TemporaryFolder()

    private val now = 1_800_000_000_000L

    private fun clipMeta(orientation: Int = 6, aspect: VideoAspect = VideoAspect.FourThree) = ClipMeta(
        fps = 24, width = 2048, height = 1536, frames = 240, durationMs = 10_000L, exifOrientation = orientation,
        aspect = aspect, gate = VideoGate.Cine16, hasAudio = true, audioStartNs = 1_000L, firstFrameNs = 5_000L,
    )

    /** A `.slvraw` of exactly [bytes] bytes: the file's header and one complete frame filling the rest. */
    private fun rawClipBytes(bytes: Int): ByteArray {
        val payload = bytes - RawClip.HEADER_BYTES - RawClip.FRAME_HEADER_BYTES
        require(payload >= 0)
        val header = RawClip.header(RawClip.Header(2048, 1536, cfa = 0, black = IntArray(4), white = 1023, bin = 2, fps = 24, isoCeiling = 0))
        return header + RawClip.frameHeader(0L, 0, payload, 0) + ByteArray(payload)
    }

    private fun clip(roll: Roll, takenAt: Long, raw: Int = 4000, error: String? = null, recording: Boolean = false): Shot {
        val shot = roll.newShot(takenAt)
        shot.write(ShotInfo(Recipe(VideoStocks.DEFAULT_STOCK_ID), takenAt = takenAt, front = false, error = error, clip = clipMeta().copy(recording = recording)))
        if (raw > 0) shot.rawClip.writeBytes(rawClipBytes(raw))
        shot.audioPcm.writeBytes(ByteArray(400))
        return shot
    }

    private fun photo(roll: Roll, takenAt: Long): Shot {
        val shot = roll.newShot(takenAt)
        shot.write(ShotInfo(Recipe("kodak_portra_400"), takenAt = takenAt, front = false))
        shot.raw.writeBytes(ByteArray(1000))
        shot.cameraJpeg.writeBytes(ByteArray(300))
        return shot
    }

    @Test
    fun clipMetaSurvivesItsJsonAndOldShotsReadAsPhotos() {
        val info = ShotInfo(Recipe(VideoStocks.DEFAULT_STOCK_ID), takenAt = now, front = false, clip = clipMeta().copy(audioRateHz = 48_000.6, reservedVideo = "content://media/x/1"))
        val back = ShotInfo.fromJson(JSONObject(info.toJson().toString()))
        assertEquals(info.clip, back.clip)
        assertEquals(MediaKind.Clip, back.kind)

        // A shot.json written before video mode has no "clip" at all.
        val old = JSONObject(info.toJson().toString()).apply { remove("clip") }
        assertNull(ShotInfo.fromJson(old).clip)
        assertEquals(MediaKind.Photo, ShotInfo.fromJson(old).kind)
        // And one with a broken clip record (no frame size) isn't taken for a clip.
        val broken = JSONObject(info.toJson().toString()).apply { put("clip", JSONObject().put("fps", 24)) }
        assertNull(ShotInfo.fromJson(broken).clip)
    }

    @Test
    fun clipFilesSitBesideTheShotAndTheirBytesCount() {
        val roll = Roll(temp.newFolder("roll"))
        val shot = clip(roll, now)
        assertTrue(shot.isClip)
        assertTrue(shot.hasRawClip)
        assertEquals(4400L, shot.clipRawBytes)
        assertEquals("raw.slvraw", shot.rawClip.name)
        assertEquals("audio.pcm", shot.audioPcm.name)
        assertEquals("poster.jpg", shot.poster.name)
        assertEquals(4400L, shot.removeClipRaw())
        assertFalse(shot.hasRawClip)
        assertTrue("its info stays", shot.isClip)
        assertFalse(photo(roll, now + 1).isClip)
    }

    @Test
    fun unfinishedClipsAreTheOnesWithRawFramesAndNoVideoOrErrorOldestFirst() {
        val roll = Roll(temp.newFolder("roll"))
        val older = clip(roll, now - 2_000)
        val newer = clip(roll, now - 1_000)
        val killedWhileRecording = clip(roll, now - 3_000, recording = true)
        clip(roll, now - 500, error = "engine stopped")
        clip(roll, now - 400, raw = 0)
        photo(roll, now - 300)
        assertEquals(listOf(killedWhileRecording.id, older.id, newer.id), roll.unfinishedClips().map { it.id })
        assertTrue("stills resume leaves clips to their queue", roll.unfinished().none { it.isClip })
    }

    @Test
    fun clipsStayOutOfTheStillsRawListButFailedOnesAreListedApart() {
        val roll = Roll(temp.newFolder("roll"))
        val failed = clip(roll, now - 5_000, error = "Couldn't save to the gallery")
        val waiting = clip(roll, now - 4_000)
        clip(roll, now - 3_000, recording = true)
        clip(roll, now - 2_000, raw = 0).audioPcm.delete()
        val still = photo(roll, now - 10 * 60_000L * 6)
        assertEquals(listOf(still.id), roll.rawEntries(now).map { it.shot.id })
        val clips = roll.clipRawEntries()
        assertEquals(listOf(waiting.id, failed.id), clips.map { it.shot.id })
        assertEquals("Couldn't save to the gallery", clips.last().error)
        assertEquals(4400L, clips.last().rawBytes)
    }

    @Test
    fun clipNeedsResumeOnlyWithItsRawAndNothingElse() {
        assertTrue(clipNeedsResume(isClip = true, hasVideo = false, hasError = false, hasRawClip = true))
        assertFalse("a photo", clipNeedsResume(isClip = false, hasVideo = false, hasError = false, hasRawClip = true))
        assertFalse("developed", clipNeedsResume(isClip = true, hasVideo = true, hasError = false, hasRawClip = true))
        assertFalse("failed: waits for Retry", clipNeedsResume(isClip = true, hasVideo = false, hasError = true, hasRawClip = true))
        assertFalse("nothing to develop", clipNeedsResume(isClip = true, hasVideo = false, hasError = false, hasRawClip = false))
    }

    @Test
    fun aRecordingThatDiedBeforeItsFirstFrameIsAnEmptyRecording() {
        val roll = Roll(temp.newFolder("roll"))
        val empty = clip(roll, now - 3_000, raw = 0, recording = true)
        val diedMidway = clip(roll, now - 2_000, recording = true)
        val developed = clip(roll, now - 1_000, raw = 0)
        assertEquals(listOf(empty.id), roll.emptyRecordings().map { it.id })
        assertEquals("frames on disk still develop", listOf(diedMidway.id), roll.unfinishedClips().map { it.id })
        assertFalse(developed.id in roll.emptyRecordings().map { it.id })
    }

    @Test
    fun aRecordingWithOnlyItsFileHeaderOrACutOffFirstFrameIsEmpty() {
        val roll = Roll(temp.newFolder("roll"))
        val headerOnly = clip(roll, now - 3_000, raw = 0, recording = true)
        headerOnly.rawClip.writeBytes(rawClipBytes(4000).copyOf(RawClip.HEADER_BYTES))
        val cutOff = clip(roll, now - 2_000, raw = 0, recording = true)
        cutOff.rawClip.writeBytes(rawClipBytes(4000).copyOf(3000))
        val oneFrame = clip(roll, now - 1_000, recording = true)
        assertTrue(headerOnly.hasRawClip)
        assertFalse(headerOnly.hasRawFrames())
        assertFalse(cutOff.hasRawFrames())
        assertTrue(oneFrame.hasRawFrames())
        assertEquals(setOf(headerOnly.id, cutOff.id), roll.emptyRecordings().map { it.id }.toSet())
    }

    @Test
    fun aRecordingBegunSinceTheAppStartedIsNeitherDeadNorCrashed() {
        val roll = Roll(temp.newFolder("roll"))
        val crashed = clip(roll, now - 10_000, recording = true)
        val live = clip(roll, now + 5_000, recording = true)
        val starting = clip(roll, now + 6_000, raw = 0, recording = true)
        assertEquals(listOf(crashed.id), roll.unfinishedClips(startedBefore = now).map { it.id })
        assertEquals("one starting now has no frame yet", emptyList<String>(), roll.emptyRecordings(startedBefore = now).map { it.id })
        assertTrue(live.id in roll.unfinishedClips().map { it.id })
        assertEquals(listOf(starting.id), roll.emptyRecordings().map { it.id })
    }

    @Test
    fun theLastEditedLookComesFromAPhotoNeverFromAClip() {
        val roll = Roll(temp.newFolder("roll"))
        val photoShot = photo(roll, now - 60_000)
        photoShot.update { it.copy(favorite = true) }
        photoShot.dir.resolve("shot.json").setLastModified(now - 30_000)
        val clipShot = clip(roll, now - 20_000)
        clipShot.dir.resolve("shot.json").setLastModified(now)
        val entries = RollBrowser.loadEntries(roll)
        assertEquals(photoShot.id, RollBrowser.findLastEdited(entries, clipShot.id)?.shot?.id)
    }

    @Test
    fun theRollKeepsClipsWithoutASourceAndBatchToolsSkipThem() {
        val roll = Roll(temp.newFolder("roll"))
        val clipShot = clip(roll, now - 1_000)
        clipShot.removeClipRaw() // developed: only its info and poster are left
        val photoShot = photo(roll, now)
        val entries = RollBrowser.loadEntries(roll)
        assertEquals(listOf(photoShot.id, clipShot.id), entries.map { it.shot.id })
        assertEquals(listOf(clipShot.id), RollBrowser.filterClips(entries).map { it.shot.id })
        assertEquals(listOf(photoShot.id), RollBrowser.photosOnly(entries).map { it.shot.id })
        assertEquals(listOf(photoShot.id), ContactSheet.printable(entries).map { it.shot.id })
        // Even a clip that still has a camera JPEG beside it isn't re-developed with a look.
        clipShot.cameraJpeg.writeBytes(ByteArray(10))
        val look = UserRecipe(id = "look", name = "Look", recipe = Recipe("kodak_gold_200"))
        val updated = RollBrowser.applyLookToShots(listOf(clipShot, photoShot), look)
        assertEquals(listOf(photoShot.id), updated.map { it.id })
        assertEquals(VideoStocks.DEFAULT_STOCK_ID, clipShot.read()?.recipe?.film)
    }

    @Test
    fun aClipsOutputIsTheUprightFrameCroppedToItsAspect() {
        assertEquals(1536 to 2048, clipMeta(orientation = 6).outputSize())
        assertEquals(2048 to 1536, clipMeta(orientation = 1).outputSize())
        // 2.39:1 held upright is the full-width horizontal strip of the portrait frame.
        assertEquals(1536 to 642, clipMeta(orientation = 6, aspect = VideoAspect.Scope239).outputSize())
        assertEquals(2048 to 856, clipMeta(orientation = 1, aspect = VideoAspect.Scope239).outputSize())
        val meta = clipMeta(orientation = 1)
        assertEquals(VideoStocks.bitrateFor(2048, 1536, 24), meta.videoBitrate())
        // 10 s of ~25 Mbps video and 192 kbps sound: about 31.7 MB.
        assertEquals((meta.videoBitrate().toLong() + 192_000L) * 10_000L / 8_000L, meta.estimatedMp4Bytes())
        assertEquals("frames stand in for a missing duration", 10_000L, meta.copy(durationMs = 0L).lengthMs)
    }

    @Test
    fun aClipRecipeIsVideoModesStockWithLabOrALockedKelvin() {
        assertEquals(VideoStocks.DEFAULT_STOCK_ID, ClipRecords.recipeFor(null, null).film)
        assertEquals(WhiteBalance.Lab, ClipRecords.recipeFor("kodak_vision3_250d", null).whiteBalance)
        val locked = ClipRecords.recipeFor("kodak_vision3_250d", 3200)
        assertEquals(WhiteBalance.Custom, locked.whiteBalance)
        assertEquals(3200f, locked.temperature)
        assertNull("printed on its video paper at develop time", locked.paper)
        assertEquals(WhiteBalance.Lab, ClipRecords.recipeFor(null, 99).whiteBalance)
    }

    @Test
    fun aRecordingBecomesAClipToDevelopOrIsDeletedWhenNothingWasWritten() {
        val roll = Roll(temp.newFolder("roll"))
        val shot = ClipRecords.begin(roll, ClipRecords.recipeFor(null, null), VideoAspect.SixteenNine, VideoGate.Super8, fps = 30, now = now)
        val started = shot.read()?.clip
        assertNotNull(started)
        assertTrue(started!!.recording)
        assertEquals(VideoAspect.SixteenNine, started.aspect)
        shot.rawClip.writeBytes(ByteArray(100))
        shot.audioPcm.writeBytes(ByteArray(40))
        assertTrue(ClipRecords.finish(roll, result(shot, frames = 90)))
        val done = shot.read()!!.clip!!
        assertFalse(done.recording)
        assertEquals(90, done.frames)
        assertEquals(3_000L, done.durationMs)
        assertEquals(6, done.exifOrientation)
        assertTrue(done.hasAudio)
        assertEquals(123L, done.audioStartNs)
        assertEquals(456L, done.firstFrameNs)
        assertEquals(VideoGate.Super8, done.gate)
        assertEquals(listOf(shot.id), roll.unfinishedClips().map { it.id })

        val empty = ClipRecords.begin(roll, ClipRecords.recipeFor(null, null), VideoAspect.FourThree, VideoGate.Super35, fps = 24, now = now + 1)
        assertFalse(ClipRecords.finish(roll, result(empty, frames = 0)))
        assertFalse(empty.dir.exists())
    }

    @Test
    fun clipReaderHandlesMalformedFilesAndOversizedFrameMetadataSafely() {
        val badMagic = temp.newFile("bad-magic.slvraw").apply { writeBytes(ByteArray(RawClip.HEADER_BYTES)) }
        var threw = false
        try {
            ClipReader(badMagic).use { }
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("bad magic should throw", threw)

        // A valid header followed by a frame claiming Int.MAX_VALUE metadata length stops scanning cleanly.
        val corruptFrame = temp.newFile("corrupt-frame.slvraw").apply {
            val head = RawClip.header(RawClip.Header(8, 4, cfa = 0, black = IntArray(4), white = 1023, bin = 2, fps = 24, isoCeiling = 0))
            val bogus = RawClip.frameHeader(1_000L, 0, payloadLength = 100, metaLength = Int.MAX_VALUE)
            writeBytes(head + bogus)
        }
        ClipReader(corruptFrame).use { reader ->
            assertEquals(emptyList<ClipReader.Frame>(), reader.frames)
        }
    }

    private fun result(shot: Shot, frames: Int) = RecordedClipResult(
        shot = shot, framesWritten = frames, durationMs = frames * 1000L / 30, width = 2048, height = 1536, fps = 30,
        exifOrientation = 6, firstFrameTimestampNs = 456L, hasAudio = true, audioStartNs = 123L, droppedFrames = 0,
        stoppedByStorageLimit = false, failure = null,
    )
}
