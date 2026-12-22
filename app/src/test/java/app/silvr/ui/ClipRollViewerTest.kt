package app.silvr.ui

import app.silvr.capture.ClipDevelopQueue
import app.silvr.capture.ClipMeta
import app.silvr.capture.RollBrowser
import app.silvr.capture.RollEntry
import app.silvr.capture.RollFilter
import app.silvr.capture.Shot
import app.silvr.capture.ShotInfo
import app.silvr.film.Recipe
import app.silvr.film.VideoAspect
import app.silvr.film.VideoGate
import app.silvr.film.VideoStocks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Pure JVM unit tests for the video roll grid and Viewer UI logic (docs/plan-video-mode.md Step 3):
 * roll filtering with clips, clip tile states from queue progress, batch-skip rules, clip Details
 * formatting, trashed-photo file rows, and per-state Viewer toolbars.
 */
class ClipRollViewerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun clipMeta(
        fps: Int = 24,
        durationMs: Long = 12_000L,
        frames: Int = 288,
        orientation: Int = 1,
        aspect: VideoAspect = VideoAspect.SixteenNine,
        gate: VideoGate = VideoGate.Super35,
        hasAudio: Boolean = true,
        outputWidth: Int = 2048,
        outputHeight: Int = 1152,
    ) = ClipMeta(
        fps = fps,
        width = 2048,
        height = 1536,
        frames = frames,
        durationMs = durationMs,
        exifOrientation = orientation,
        aspect = aspect,
        gate = gate,
        hasAudio = hasAudio,
        outputWidth = outputWidth,
        outputHeight = outputHeight,
    )

    private fun photoEntry(
        id: String,
        film: String = "kodak_portra_400",
        takenAt: Long = 10_000L,
        favorite: Boolean = false,
        hdr: Boolean = false,
    ): RollEntry {
        val shot = Shot(temp.newFolder(id))
        val info = ShotInfo(
            recipe = Recipe(film),
            takenAt = takenAt,
            front = false,
            favorite = favorite,
            rawGainEv = if (hdr) 2f else 0f,
        )
        return RollEntry(shot, info, modifiedAt = takenAt)
    }

    private fun clipEntry(
        id: String,
        film: String = VideoStocks.DEFAULT_STOCK_ID,
        takenAt: Long = 20_000L,
        favorite: Boolean = false,
        error: String? = null,
        clip: ClipMeta = clipMeta(),
    ): RollEntry {
        val shot = Shot(temp.newFolder(id))
        val info = ShotInfo(
            recipe = Recipe(film),
            takenAt = takenAt,
            front = false,
            favorite = favorite,
            error = error,
            clip = clip,
        )
        return RollEntry(shot, info, modifiedAt = takenAt)
    }

    // ---- Roll filter & last-edited skip ---------------------------------------------------------

    @Test
    fun rollFilterHandlesClipsAndKeepsThemOutOfRawHdr() {
        val p1 = photoEntry("p1", film = "kodak_portra_400", favorite = true, hdr = false)
        val p2 = photoEntry("p2", film = "kodak_vision3_500t", favorite = false, hdr = true)
        val c1 = clipEntry("c1", film = "kodak_vision3_500t", favorite = true)
        val c2 = clipEntry("c2", film = "cinestill_800t", favorite = false, error = "disk full")
        val all = listOf(p1, p2, c1, c2)

        assertEquals(all, RollBrowser.filterEntries(all, RollFilter.All))
        assertEquals(listOf(p1, c1), RollBrowser.filterEntries(all, RollFilter.Favorites))
        assertEquals(listOf(c1, c2), RollBrowser.filterEntries(all, RollFilter.Clips))
        assertEquals(listOf(p2), RollBrowser.filterEntries(all, RollFilter.RawHdr))
        assertEquals(listOf(p2, c1), RollBrowser.filterEntries(all, RollFilter.Film, "kodak_vision3_500t"))
    }

    @Test
    fun findLastEditedSkipsClipsEvenOnUneditedFallback() {
        val clipOnly = listOf(clipEntry("c1", takenAt = 10_000L))
        assertNull(RollBrowser.findLastEdited(clipOnly, "c1"))

        val clipFirst = listOf(
            clipEntry("c2", takenAt = 30_000L),
            photoEntry("p1", takenAt = 10_000L),
        )
        assertEquals("p1", RollBrowser.findLastEdited(clipFirst, "c2")?.shot?.id)
    }

    // ---- Clip tile state & duration formatting --------------------------------------------------

    @Test
    fun durationAndTimestampFormattingUseTabularSecondsMinutesAndHours() {
        assertEquals("0:00", formatTimestamp(0L))
        assertEquals("0:00", formatTimestamp(500L))
        assertEquals("0:12", formatTimestamp(12_400L))
        assertEquals("1:05", formatTimestamp(65_000L))
        assertEquals("1:01:01", formatTimestamp(3_661_000L))

        assertNull(formatClipDuration(0L))
        assertEquals("0:01", formatClipDuration(400L))
        assertEquals("0:12", formatClipDuration(12_000L))
        assertEquals("1:05", formatClipDuration(65_000L))
    }

    @Test
    fun clipTileStateReflectsActiveQueueProgressQueuedPausedFailedAndDeveloped() {
        val meta = clipMeta(durationMs = 12_000L)
        val developingInfo = ShotInfo(Recipe(VideoStocks.DEFAULT_STOCK_ID), takenAt = 1L, front = false, clip = meta)

        // Actively developing with known total -> determinate progress & percent
        val activeProgress = ClipDevelopQueue.Progress(clipId = "c1", done = 37, total = 100, clips = 2, paused = false)
        val active = clipTileState("c1", developingInfo, activeProgress)
        assertEquals(ClipStatus.Developing, active.status)
        assertEquals("0:12", active.durationText)
        assertEquals(0.37f, active.progress!!, 1e-4f)
        assertEquals(37, active.percent)
        assertTrue(active.activeInQueue)
        assertFalse(active.paused)
        assertEquals("Developing clip · 37%", clipDevelopLabel(active))

        // Actively developing before total frames are known -> indeterminate
        val starting = clipTileState("c1", developingInfo, ClipDevelopQueue.Progress(clipId = "c1", done = 0, total = 0, clips = 1))
        assertNull(starting.progress)
        assertNull(starting.percent)
        assertEquals("Developing clip", clipDevelopLabel(starting))

        // Paused between frames while camera records
        val paused = clipTileState("c1", developingInfo, activeProgress.copy(paused = true))
        assertTrue(paused.paused)
        assertEquals("Paused · 37%", clipDevelopLabel(paused))

        // Queued behind another clip -> indeterminate & "Waiting to develop"
        val queued = clipTileState("c2", developingInfo, activeProgress)
        assertEquals(ClipStatus.Developing, queued.status)
        assertFalse(queued.activeInQueue)
        assertNull(queued.progress)
        assertNull(queued.percent)
        assertEquals("Waiting to develop", clipDevelopLabel(queued))

        // Failed
        val failed = clipTileState("c1", developingInfo.copy(error = "encoder failed"), activeProgress)
        assertEquals(ClipStatus.Failed, failed.status)
        assertEquals("0:12", failed.durationText)
        assertNull(failed.progress)

        // Developed (passed via hasDeveloped on plain JVM where Uri.parse returns null)
        val developed = clipTileState("c1", developingInfo, activeProgress, hasDeveloped = true)
        assertEquals(ClipStatus.Developed, developed.status)
        assertEquals("0:12", developed.durationText)
        assertNull(developed.progress)
    }

    // ---- Batch selection & skip rules -----------------------------------------------------------

    @Test
    fun batchSelectionSkipRulesDisablePhotoOnlyToolsForClipsOnlyAndShowSkipNoteWhenMixed() {
        val p1 = photoEntry("p1", favorite = true)
        val p2 = photoEntry("p2", favorite = true)
        val c1 = clipEntry("c1", favorite = true)
        val c2 = clipEntry("c2", favorite = false, error = "failed")

        val photosOnly = summarizeRollSelection(listOf(p1, p2))
        assertTrue(photosOnly.canApplyLook)
        assertTrue(photosOnly.canContactSheet)
        assertTrue(photosOnly.allFavorite)
        assertNull(photosOnly.clipSkipNote)
        assertEquals(0, photosOnly.inFlightClipCount)

        val clipsOnly = summarizeRollSelection(listOf(c1, c2))
        assertFalse(clipsOnly.canApplyLook)
        assertFalse(clipsOnly.canContactSheet)
        assertFalse(clipsOnly.allFavorite)
        assertNull(clipsOnly.clipSkipNote)
        assertEquals(1, clipsOnly.inFlightClipCount)

        val mixedOneClip = summarizeRollSelection(listOf(p1, c1))
        assertTrue(mixedOneClip.canApplyLook)
        assertTrue(mixedOneClip.canContactSheet)
        assertTrue(mixedOneClip.allFavorite)
        assertEquals("Photos only · 1 clip skipped", mixedOneClip.clipSkipNote)

        val mixedTwoClips = summarizeRollSelection(listOf(p1, p2, c1, c2))
        assertTrue(mixedTwoClips.canApplyLook)
        assertTrue(mixedTwoClips.canContactSheet)
        assertEquals("Photos only · 2 clips skipped", mixedTwoClips.clipSkipNote)

        assertNull(clipSkipNote(0))
        assertEquals("Photos only · 1 clip skipped", clipSkipNote(1))
        assertEquals("Photos only · 3 clips skipped", clipSkipNote(3))

        val (cancelTitle, cancelMsg) = batchDeleteDialogCopy(summarizeRollSelection(listOf(c1)))
        assertEquals("Delete 1 clip?", cancelTitle)
        assertTrue(cancelMsg.contains("cancels developing"))

        assertEquals("2 shots", dayCountSubtitle(listOf(p1, p2)))
        assertEquals("1 clip", dayCountSubtitle(listOf(c1)))
        assertEquals("1 shot · 2 clips", dayCountSubtitle(listOf(p1, c1, c2)))
    }

    // ---- Clip Details rows, formatting & trashed-photo fixes ------------------------------------

    @Test
    fun clipDetailsFormatDurationBitrateSizeAndPreferStoredMetadata() {
        assertEquals("25.2 Mbps", formatBitrate(25_200_000))
        assertEquals("192 kbps", formatBitrate(192_000))
        assertEquals("", formatBitrate(0))
        assertEquals("1.5 GB", formatFileSize((1.5 * 1024 * 1024 * 1024).toLong()))

        val clip = clipMeta(
            fps = 24,
            durationMs = 12_000L,
            aspect = VideoAspect.Scope239,
            gate = VideoGate.Cine16,
            hasAudio = true,
            outputWidth = 2048,
            outputHeight = 856,
        )
        val info = ShotInfo(Recipe("cinestill_800t"), takenAt = 1_000L, front = false, clip = clip)
        val facts = ClipFacts(
            width = 1920, // stored outputWidth/Height must win over facts
            height = 800,
            bytes = 21_500_000L,
            durationMs = 99_000L, // stored lengthMs must win over facts
            fps = 30, // stored fps must win over facts
            bitrateBps = 14_300_000,
            hasAudio = true,
        )

        val details = buildClipDetails(
            info = info,
            clip = clip,
            facts = facts,
            filmName = "CineStill 800T",
            paperName = "Kodak 2383",
            isPositive = false,
            hasDeveloped = true,
        )
        assertEquals("0:12 · 24 fps · 2048 × 856", details.headerSummary)
        val byTitle = (details.filmRows + details.videoRows).associate { it.title to it.value }
        assertEquals("CineStill 800T", byTitle["Film"])
        assertEquals("Kodak 2383", byTitle["Print"])
        assertEquals("16 mm", byTitle["Gate"])
        assertEquals("2.39:1", byTitle["Aspect"])
        assertEquals("0:12", byTitle["Duration"])
        assertEquals("24 fps", byTitle["Frame rate"])
        assertEquals("2048 × 856", byTitle["Resolution"])
        assertEquals("HEVC (H.265)", byTitle["Codec"])
        assertEquals("14.3 Mbps", byTitle["Bitrate"])
        assertEquals("AAC · 48 kHz stereo", byTitle["Audio"])

        val fileRow = details.fileRow
        assertNotNull(fileRow)
        assertEquals("Developed MP4", fileRow!!.title)
        assertEquals("20.5 MB", fileRow.description)
        assertTrue(fileRow.showOpenInPhotos)

        // Slide stock + muted + RAW clip (developing)
        val rawSlide = buildClipDetails(
            info = info,
            clip = clip.copy(hasAudio = false, outputWidth = 0, outputHeight = 0),
            facts = ClipFacts(bytes = 500L * 1024L * 1024L),
            filmName = "Kodak Ektachrome 100",
            paperName = null,
            isPositive = true,
            hasDeveloped = false,
        )
        val rawMap = (rawSlide.filmRows + rawSlide.videoRows).associate { it.title to it.value }
        assertEquals("Scanned transparency", rawMap["Scan"])
        assertEquals("Muted", rawMap["Audio"])
        assertEquals("2048 × 856", rawMap["Resolution"])
        assertEquals("RAW clip", rawSlide.fileRow?.title)
        assertEquals("500.0 MB", rawSlide.fileRow?.description)
        assertFalse(rawSlide.fileRow!!.showOpenInPhotos)
    }

    @Test
    fun trashedPhotoFileRowShowsTrashTitleWithSizeAndHidesOpenInPhotos() {
        val trashedWithSize = photoFileRow(
            width = 3600,
            height = 2400,
            bytes = (4.2 * 1024 * 1024).toLong(),
            inGalleryTrash = true,
            galleryMissing = false,
            hasDevelopedUri = true,
        )!!
        assertEquals("In the gallery's trash", trashedWithSize.title)
        assertEquals("3600 × 2400 · 4.2 MB", trashedWithSize.description)
        assertFalse(trashedWithSize.showOpenInPhotos)

        // Even if opening the trashed image threw so dims and bytes are 0, still hide Open in Photos.
        val trashedUnreadable = photoFileRow(
            width = 0,
            height = 0,
            bytes = 0L,
            inGalleryTrash = true,
            galleryMissing = false,
            hasDevelopedUri = true,
        )!!
        assertEquals("In the gallery's trash", trashedUnreadable.title)
        assertNull(trashedUnreadable.description)
        assertFalse(trashedUnreadable.showOpenInPhotos)

        val healthy = photoFileRow(
            width = 3600,
            height = 2400,
            bytes = (4.2 * 1024 * 1024).toLong(),
            inGalleryTrash = false,
            galleryMissing = false,
            hasDevelopedUri = true,
        )!!
        assertEquals("Developed JPEG", healthy.title)
        assertEquals("3600 × 2400 · 4.2 MB", healthy.description)
        assertTrue(healthy.showOpenInPhotos)
    }

    // ---- Viewer toolbar per clip state & playback helpers ---------------------------------------

    @Test
    fun viewerToolbarMatchesPhotoAndEachClipStateAndDisablesShareOnTrashedMedia() {
        val photoInfo = ShotInfo(Recipe("kodak_portra_400"), takenAt = 1L, front = false)
        val photoSpec = viewerToolbarSpec(photoInfo, inGalleryTrash = false, hasDeveloped = true)
        assertEquals(
            listOf(ViewerAction.Share, ViewerAction.Favorite, ViewerAction.Details, ViewerAction.Delete),
            photoSpec.items,
        )
        assertEquals(ViewerAction.Edit, photoSpec.primary)
        assertTrue(photoSpec.shareEnabled)

        val trashedPhotoSpec = viewerToolbarSpec(photoInfo, inGalleryTrash = true, hasDeveloped = true)
        assertFalse(trashedPhotoSpec.shareEnabled)

        val clipInfo = ShotInfo(Recipe(VideoStocks.DEFAULT_STOCK_ID), takenAt = 1L, front = false, clip = clipMeta())

        // Developing clip: Details + Cancel, no primary FAB
        val developingSpec = viewerToolbarSpec(clipInfo, hasDeveloped = false)
        assertEquals(listOf(ViewerAction.Details, ViewerAction.CancelDevelop), developingSpec.items)
        assertNull(developingSpec.primary)
        assertFalse(developingSpec.shareEnabled)

        // Failed clip: Details + Delete, Retry FAB attached
        val failedSpec = viewerToolbarSpec(clipInfo.copy(error = "encoder failed"), hasDeveloped = false)
        assertEquals(listOf(ViewerAction.Details, ViewerAction.Delete), failedSpec.items)
        assertEquals(ViewerAction.RetryDevelop, failedSpec.primary)
        assertFalse(failedSpec.shareEnabled)

        // Developed clip: Share + Favourite + Details + Delete, no Edit FAB
        val developedSpec = viewerToolbarSpec(clipInfo, hasDeveloped = true)
        assertEquals(
            listOf(ViewerAction.Share, ViewerAction.Favorite, ViewerAction.Details, ViewerAction.Delete),
            developedSpec.items,
        )
        assertNull(developedSpec.primary)
        assertTrue(developedSpec.shareEnabled)

        // Trashed developed clip: Share disabled
        val trashedClipSpec = viewerToolbarSpec(clipInfo, inGalleryTrash = true, hasDeveloped = true)
        assertFalse(trashedClipSpec.shareEnabled)
    }

    @Test
    fun viewerClipSubtitleAspectAndScrubberMathWorkAcrossEdgeCases() {
        val clip = clipMeta(fps = 24, aspect = VideoAspect.SixteenNine, outputWidth = 2048, outputHeight = 1152)
        assertEquals(
            "Vision3 500T · 2383 · 24 fps · 16:9",
            viewerClipSubtitle("Kodak Vision3 500T", "Kodak 2383", clip, isPositive = false),
        )
        assertEquals(
            "Ektachrome 100 · 24 fps · 16:9",
            viewerClipSubtitle("Kodak Ektachrome 100", "Kodak 2383", clip, isPositive = true),
        )
        assertEquals(2048f / 1152f, initialClipAspect(clip), 1e-4f)
        assertEquals(0f, playbackFraction(500L, 0L), 1e-5f)
        assertEquals(0.25f, playbackFraction(3_000L, 12_000L), 1e-5f)
        assertEquals(1f, playbackFraction(15_000L, 12_000L), 1e-5f)
        assertEquals(6_000L, scrubPositionMs(0.5f, 12_000L))
        assertEquals(0L, scrubPositionMs(-0.2f, 12_000L))
        assertEquals(12_000L, scrubPositionMs(1.5f, 12_000L))
    }

    @Test
    fun clipPlaybackControllerBindUnbindOrderAndResetGuard() {
        val controller = ClipPlaybackController()
        var toggledA = 0
        var soughtMs = -1L
        var pausedA = 0
        controller.bind(
            shotId = "clip-a",
            initialDurationMs = 8_000L,
            onTogglePlay = { toggledA++ },
            onSeek = { soughtMs = it },
            onPause = { pausedA++ },
        )
        controller.isPlaying = true
        controller.playbackError = true
        controller.scrubbing = true
        controller.seekTo(12_000L)
        assertEquals(8_000L, controller.positionMs)
        assertEquals(8_000L, soughtMs)
        controller.togglePlay()
        controller.pause()
        assertEquals(1, toggledA)
        assertEquals(1, pausedA)

        // Binding a second clip resets playback error, playing, scrubbing, and position.
        var toggledB = 0
        controller.bind(
            shotId = "clip-b",
            initialDurationMs = 5_000L,
            onTogglePlay = { toggledB++ },
            onSeek = {},
            onPause = {},
        )
        assertEquals("clip-b", controller.boundShotId)
        assertFalse(controller.isPlaying)
        assertFalse(controller.playbackError)
        assertFalse(controller.scrubbing)
        assertEquals(0L, controller.positionMs)
        assertEquals(5_000L, controller.durationMs)

        // Late dispose from clip-a must not clobber clip-b's active binding.
        controller.unbind("clip-a")
        assertEquals("clip-b", controller.boundShotId)
        controller.togglePlay()
        assertEquals(1, toggledB)

        // Unbinding the active clip clears state and ignores subsequent actions.
        controller.isPlaying = true
        controller.scrubbing = true
        controller.unbind("clip-b")
        assertNull(controller.boundShotId)
        assertFalse(controller.isPlaying)
        assertFalse(controller.scrubbing)
        controller.togglePlay()
        assertEquals(1, toggledB)
    }
}
