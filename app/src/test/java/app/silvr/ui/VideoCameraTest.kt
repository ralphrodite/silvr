package app.silvr.ui

import android.Manifest
import androidx.compose.ui.geometry.Rect
import app.silvr.camera.StorageMonitor
import app.silvr.camera.VideoRecordingState
import app.silvr.film.FilmStock
import app.silvr.film.Grain
import app.silvr.film.Halation
import app.silvr.film.VideoAspect
import app.silvr.film.VideoFps
import app.silvr.film.VideoFrameSize
import app.silvr.film.VideoStocks
import app.silvr.ui.expressive.SilvrShutterState
import app.silvr.ui.expressive.StatusTone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure logic for video mode's camera UI: matte geometry, pills, storage alerts, permissions, thumbnails, and cinema picker. */
class VideoCameraTest {

    @Test
    fun videoCaptureIsEnabled() {
        assertTrue(VIDEO_CAPTURE_AVAILABLE)
    }

    // ---- Viewfinder matte geometry (user decision, 2026-12-02) ----------------------------------

    @Test
    fun phoneSidewaysDetects90And270IncludingNegativeAndWrappedAngles() {
        assertFalse(isPhoneSideways(0))
        assertFalse(isPhoneSideways(180))
        assertFalse(isPhoneSideways(360))
        assertTrue(isPhoneSideways(90))
        assertTrue(isPhoneSideways(270))
        assertTrue(isPhoneSideways(-90))
        assertTrue(isPhoneSideways(450))
    }

    @Test
    fun matteGeometryMatchesUserSpecForAllFourAspectsUprightAndSideways() {
        // Tall portrait window above the deck: sensor 4:3 frame fills width W = 1080, height H = 1440.
        val area = Rect(0f, 0f, 1080f, 1800f)
        val sensorW = 1080f
        val sensorH = sensorW * 4f / 3f // 1440
        val sensor = fitViewfinder(area, SENSOR_PORTRAIT_ASPECT, 0f)
        assertEquals(sensorW, sensor.width, 0.5f)
        assertEquals(sensorH, sensor.height, 0.5f)

        // 4:3 — full sensor frame upright and sideways (0°, 90°, 180°, 270°).
        for (rot in listOf(0, 90, 180, 270)) {
            val r = fitVideoViewfinder(area, VideoAspect.FourThree, rot)
            assertEquals("4:3 width at $rot°", sensorW, r.width, 0.5f)
            assertEquals("4:3 height at $rot°", sensorH, r.height, 0.5f)
            assertEquals("4:3 centered X at $rot°", sensor.center.x, r.center.x, 0.5f)
            assertEquals("4:3 centered Y at $rot°", sensor.center.y, r.center.y, 0.5f)
        }

        // 16:9 — portrait 0.75W × 4W/3 band upright and sideways (never taller than the sensor frame).
        for (rot in listOf(0, 90, 180, 270)) {
            val r = fitVideoViewfinder(area, VideoAspect.SixteenNine, rot)
            assertEquals("16:9 width at $rot°", 0.75f * sensorW, r.width, 0.5f)
            assertEquals("16:9 height at $rot°", sensorH, r.height, 0.5f)
            assertEquals("16:9 centered X at $rot°", sensor.center.x, r.center.x, 0.5f)
            assertEquals("16:9 centered Y at $rot°", sensor.center.y, r.center.y, 0.5f)
            assertTrue("16:9 stays inside sensor top", r.top >= sensor.top - 0.5f)
        }

        // 1.85:1 and 2.39:1 — horizontal band W × W/r upright (0°, 180°);
        // vertical band (4W/3)/r × 4W/3 when held sideways (90°, 270°).
        for (aspect in listOf(VideoAspect.Flat185, VideoAspect.Scope239)) {
            val ratio = aspect.landscapeRatio
            for (rot in listOf(0, 180)) {
                val r = fitVideoViewfinder(area, aspect, rot)
                assertEquals("${aspect.label} upright width at $rot°", sensorW, r.width, 0.5f)
                assertEquals("${aspect.label} upright height at $rot°", sensorW / ratio, r.height, 0.5f)
                assertEquals("${aspect.label} upright centered X", sensor.center.x, r.center.x, 0.5f)
                assertEquals("${aspect.label} upright centered Y", sensor.center.y, r.center.y, 0.5f)
            }
            for (rot in listOf(90, 270)) {
                val r = fitVideoViewfinder(area, aspect, rot)
                assertEquals("${aspect.label} sideways width at $rot°", sensorH / ratio, r.width, 0.5f)
                assertEquals("${aspect.label} sideways height at $rot°", sensorH, r.height, 0.5f)
                assertEquals("${aspect.label} sideways centered X", sensor.center.x, r.center.x, 0.5f)
                assertEquals("${aspect.label} sideways centered Y", sensor.center.y, r.center.y, 0.5f)
            }
        }
    }

    @Test
    fun matteAspectMatchesRecordedOutputDimensionsForAllFourAspects() {
        val binnedLong = VideoFrameSize.Standard.width // 2048
        val binnedShort = VideoFrameSize.Standard.height // 1536
        for (aspect in VideoAspect.entries) {
            // Upright: phone oriented portrait (sensor frame is 1536×2048); screen aspect equals outW / outH.
            val (upW, upH) = aspect.outputSize(binnedShort, binnedLong)
            assertEquals(
                "${aspect.label} upright screen aspect matches clip output",
                upW.toFloat() / upH.toFloat(),
                videoViewfinderAspect(aspect, 0),
                0.01f,
            )
            // Sideways: phone oriented landscape (sensor frame is 2048×1536), rotated 90° on portrait screen,
            // so screen width/height equals outH / outW.
            val (sideW, sideH) = aspect.outputSize(binnedLong, binnedShort)
            assertEquals(
                "${aspect.label} sideways screen aspect matches clip output",
                sideH.toFloat() / sideW.toFloat(),
                videoViewfinderAspect(aspect, 90),
                0.01f,
            )
        }
    }

    @Test
    fun matteRespectsHeightConstrainedAndEmptyWindows() {
        // Short window where height caps the 4:3 sensor frame: sensorH = 1200, sensorW = 900.
        val shortArea = Rect(0f, 0f, 1080f, 1200f)
        val uprightScope = fitVideoViewfinder(shortArea, VideoAspect.Scope239, 0)
        assertEquals(900f, uprightScope.width, 0.5f)
        assertEquals(900f / VideoAspect.Scope239.landscapeRatio, uprightScope.height, 0.5f)
        assertEquals(shortArea.center.x, uprightScope.center.x, 0.5f)

        val sidewaysScope = fitVideoViewfinder(shortArea, VideoAspect.Scope239, 270)
        assertEquals(1200f / VideoAspect.Scope239.landscapeRatio, sidewaysScope.width, 0.5f)
        assertEquals(1200f, sidewaysScope.height, 0.5f)
        assertEquals(shortArea.center.x, sidewaysScope.center.x, 0.5f)

        val empty = fitVideoViewfinder(Rect(0f, 0f, 0f, 0f), VideoAspect.FourThree, 0)
        assertEquals(0f, empty.width, 0f)
        assertEquals(0f, empty.height, 0f)
    }

    // ---- Time formatters, ModePill & recording StatusPill ---------------------------------------

    @Test
    fun recordingDurationAndRemainingTimeFormatCleanly() {
        assertEquals("00:00", formatRecordingDuration(-500L))
        assertEquals("00:00", formatRecordingDuration(0L))
        assertEquals("00:12", formatRecordingDuration(12_400L))
        assertEquals("01:05", formatRecordingDuration(65_000L))
        assertEquals("1:01:05", formatRecordingDuration(3_665_000L))

        assertEquals("0 s left", formatRemainingTime(-10L))
        assertEquals("0 s left", formatRemainingTime(0L))
        assertEquals("45 s left", formatRemainingTime(45L))
        assertEquals("59 s left", formatRemainingTime(59L))
        assertEquals("1 min left", formatRemainingTime(60L))
        assertEquals("1 min left", formatRemainingTime(119L))
        assertEquals("5 min left", formatRemainingTime(300L))
    }

    @Test
    fun videoModePillShowsFpsStandardAndOnlyOptionalShiftsOrLowStorage() {
        assertEquals("24 fps · Standard", videoModePillLabel(VideoFps.Fps24))
        assertEquals("30 fps · Standard", videoModePillLabel(VideoFps.Fps30))
        // Healthy storage (>= 2 min) is omitted from the ModePill.
        assertEquals("24 fps · Standard", videoModePillLabel(VideoFps.Fps24, remainingSeconds = 120L))
        assertEquals("24 fps · Standard", videoModePillLabel(VideoFps.Fps24, remainingSeconds = 300L))
        assertNull(videoModePillCaution(null))
        assertNull(videoModePillCaution(120L))
        // Low storage (< 2 min) appends remaining time.
        assertEquals("1 min left", videoModePillCaution(119L))
        assertEquals("45 s left", videoModePillCaution(45L))
        assertEquals(
            "24 fps · Standard · 1 min left",
            videoModePillLabel(VideoFps.Fps24, remainingSeconds = 119L),
        )
        // Non-default EV (with true minus) and locked WB appear in order.
        assertEquals(
            "30 fps · Standard · −0.7 · 3.2K · 45 s left",
            videoModePillLabel(
                fps = VideoFps.Fps30,
                wbKelvin = 3200,
                ev = -0.7f,
                remainingSeconds = 45L,
            ),
        )
        // Negligible EV drift does not clutter the pill.
        assertEquals("24 fps · Standard", videoModePillLabel(VideoFps.Fps24, ev = 0.004f))
    }

    @Test
    fun recordingPillFormatsTimerAndEscalatesToneUnderOneMinute() {
        assertEquals("00:12 · 5 min left", recordingPillLabel(elapsedMs = 12_000L, remainingSeconds = 300L))
        assertEquals("01:48 · 42 s left", recordingPillLabel(elapsedMs = 108_000L, remainingSeconds = 42L))

        assertEquals(StatusTone.Caution, recordingPillTone(300L))
        assertEquals(StatusTone.Caution, recordingPillTone(StorageMonitor.CRITICAL_REMAINING_SECONDS))
        assertEquals(StatusTone.Error, recordingPillTone(StorageMonitor.CRITICAL_REMAINING_SECONDS - 1L))
        assertEquals(StatusTone.Error, recordingPillTone(0L))
    }

    @Test
    fun videoControlsReadoutCombinesExposureIsoAndRemainingCapacity() {
        assertEquals("1/60 · ISO 400 · 5 min left", videoControlsReadout(16_666_667L, 400, 300L))
        assertEquals("1/60 · ISO 400", videoControlsReadout(16_666_667L, 400, null))
        assertEquals("1/60 · 45 s left", videoControlsReadout(16_666_667L, 0, 45L))
    }

    @Test
    fun videoSoundDescriptionReflectsPermissionState() {
        assertEquals(
            "Recorded with the clip",
            videoSoundDescription(soundEnabled = true, hasAudioPermission = true, audioDenied = false, audioBlocked = false),
        )
        assertEquals(
            "Clips record silent",
            videoSoundDescription(soundEnabled = false, hasAudioPermission = true, audioDenied = false, audioBlocked = false),
        )
        assertEquals(
            "Microphone access denied — clips record silent",
            videoSoundDescription(soundEnabled = false, hasAudioPermission = false, audioDenied = true, audioBlocked = false),
        )
        assertEquals(
            "Microphone access off in Settings — clips record silent",
            videoSoundDescription(soundEnabled = false, hasAudioPermission = false, audioDenied = true, audioBlocked = true),
        )
    }

    @Test
    fun estimateVideoRemainingSecondsReflectsFpsAndPendingQueueReserve() {
        val thirtyTwoGb = 32L * 1024L * 1024L * 1024L
        val rem24 = estimateVideoRemainingSeconds(thirtyTwoGb, VideoAspect.FourThree, VideoFps.Fps24, includeAudio = true)
        val rem30 = estimateVideoRemainingSeconds(thirtyTwoGb, VideoAspect.FourThree, VideoFps.Fps30, includeAudio = true)
        assertTrue("32 GB should hold ~5 min of 24 fps RAW ($rem24 s)", rem24 in 250L..380L)
        assertTrue("30 fps should have shorter remaining time than 24 fps ($rem30 vs $rem24)", rem30 < rem24)

        val remWithPending = estimateVideoRemainingSeconds(
            availableBytes = thirtyTwoGb,
            aspect = VideoAspect.FourThree,
            fps = VideoFps.Fps24,
            includeAudio = true,
            pendingMp4Bytes = 2L * 1024L * 1024L * 1024L,
        )
        assertTrue("pending clips reduce remaining recording time ($remWithPending vs $rem24)", remWithPending < rem24)

        // At or below 2 GiB reserve: 0 seconds remaining.
        assertEquals(
            0L,
            estimateVideoRemainingSeconds(StorageMonitor.MIN_RESERVE_BYTES, VideoAspect.FourThree, VideoFps.Fps24, includeAudio = true),
        )
    }

    // ---- Shutter phase & video storage alerts ---------------------------------------------------

    @Test
    fun cameraShutterPhaseMapsAllVideoRecordingStates() {
        assertEquals(
            SilvrShutterState.Ready,
            cameraShutterPhase(ready = true, rebinding = false, busy = false, countingDown = false, videoRecording = VideoRecordingState.Idle),
        )
        assertEquals(
            SilvrShutterState.Recording,
            cameraShutterPhase(ready = true, rebinding = false, busy = false, countingDown = false, videoRecording = VideoRecordingState.Starting),
        )
        assertEquals(
            SilvrShutterState.Recording,
            cameraShutterPhase(
                ready = true,
                rebinding = false,
                busy = false,
                countingDown = false,
                videoRecording = VideoRecordingState.Recording("clip1", 5_000L, 120, 470_000_000L, 280L, false, false, true, 24),
            ),
        )
        assertEquals(
            SilvrShutterState.Unavailable,
            cameraShutterPhase(ready = true, rebinding = false, busy = false, countingDown = false, videoRecording = VideoRecordingState.Stopping),
        )
    }

    @Test
    fun resolveCameraAlertHandlesVideoStorageThresholdsAndSuppressesPhotoAlerts() {
        fun videoAlert(
            remainingSeconds: Long?,
            recording: Boolean = false,
            compare: Boolean = false,
            hdrSkipped: Boolean = false,
            slowShutter: String? = null,
            emptyRoll: Boolean = false,
            startFailed: Boolean = false,
        ) = resolveCameraAlert(
            failedShotPresent = true,
            countdownSeconds = 0,
            intervalActive = false,
            intervalShotsDone = 0,
            bursting = false,
            nightStack = false,
            compare = compare,
            styleFlashLabel = null,
            hdrSkipped = hdrSkipped,
            flashOn = true,
            emptyRollNotice = emptyRoll,
            showGestureHint = false,
            cameraReady = true,
            slowShutter = slowShutter,
            videoMode = true,
            videoRecordingActive = recording,
            videoRemainingSeconds = remainingSeconds,
            videoStartFailed = startFailed,
        )

        // Healthy storage (>= 2 min): photo-only alerts (SaveFailed, FlashBlocksHdr, SlowShutter) stay suppressed.
        assertNull(videoAlert(remainingSeconds = 120L, hdrSkipped = true, slowShutter = "1/8"))

        // Low storage (< 2 min, >= 1 min): Caution (not danger).
        val low = videoAlert(remainingSeconds = 95L)!!
        assertEquals(CameraAlertKind.StorageLow, low.kind)
        assertEquals("Low storage · 1 min left", low.message)
        assertFalse(low.isDanger)

        // Critical storage (< 1 min, > 0 s): Danger.
        val critical = videoAlert(remainingSeconds = 42L)!!
        assertEquals(CameraAlertKind.StorageCritical, critical.kind)
        assertEquals("Low storage · 42 s left", critical.message)
        assertTrue(critical.isDanger)

        // Full storage (0 s): Danger, takes precedence over a generic start failure.
        val full = videoAlert(remainingSeconds = 0L, startFailed = true)!!
        assertEquals(CameraAlertKind.StorageFull, full.kind)
        assertTrue(full.isDanger)

        // Start failure when storage isn't full: Danger alert; hidden while recording.
        val startFail = videoAlert(remainingSeconds = 300L, startFailed = true)!!
        assertEquals(CameraAlertKind.VideoStartFailed, startFail.kind)
        assertTrue(startFail.isDanger)
        assertNull(videoAlert(remainingSeconds = 300L, recording = true, startFailed = true))

        // While recording: storage alerts are suppressed (the top recording StatusPill owns escalation).
        assertNull(videoAlert(remainingSeconds = 30L, recording = true))
        // Compare still shows even while recording.
        assertEquals(CameraAlertKind.Compare, videoAlert(remainingSeconds = 30L, recording = true, compare = true)?.kind)
        // Empty roll wording includes clips.
        assertEquals("No photos or clips yet", videoAlert(remainingSeconds = 300L, emptyRoll = true)?.message)
    }

    // ---- Permissions & newest photo/clip thumbnail resolution -----------------------------------

    @Test
    fun videoEntryPermissionsRequestOnceForApi33AndOptionalAudio() {
        // First time on API 33+, Sound on, neither granted -> both in one request.
        assertEquals(
            listOf(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.RECORD_AUDIO),
            videoEntryPermissionsToRequest(
                sdkInt = 35,
                alreadyAsked = false,
                hasNotifications = false,
                wantSound = true,
                hasAudio = false,
            ),
        )
        // First time on API 33+, Sound off -> notifications only.
        assertEquals(
            listOf(Manifest.permission.POST_NOTIFICATIONS),
            videoEntryPermissionsToRequest(
                sdkInt = 33,
                alreadyAsked = false,
                hasNotifications = false,
                wantSound = false,
                hasAudio = false,
            ),
        )
        // API 32 (below Tiramisu): no POST_NOTIFICATIONS, only RECORD_AUDIO when Sound is on.
        assertEquals(
            listOf(Manifest.permission.RECORD_AUDIO),
            videoEntryPermissionsToRequest(
                sdkInt = 32,
                alreadyAsked = false,
                hasNotifications = false,
                wantSound = true,
                hasAudio = false,
            ),
        )
        // Already asked once -> never asks again on subsequent switches.
        assertTrue(
            videoEntryPermissionsToRequest(
                sdkInt = 35,
                alreadyAsked = true,
                hasNotifications = false,
                wantSound = true,
                hasAudio = false,
            ).isEmpty(),
        )
        // Already granted -> empty.
        assertTrue(
            videoEntryPermissionsToRequest(
                sdkInt = 35,
                alreadyAsked = false,
                hasNotifications = true,
                wantSound = true,
                hasAudio = true,
            ).isEmpty(),
        )
    }

    @Test
    fun newestThumbnailSourcePrefersNewestItemAcrossClipsPhotosAndStore() {
        // Developing clip newer than MediaStore photo -> clip viewfinder.jpg.
        assertEquals(
            ThumbnailChoice.RollClipViewfinder,
            chooseNewestThumbnailSource(
                rollTakenAt = 2_000L,
                rollIsClip = true,
                rollHasPoster = false,
                rollHasViewfinder = true,
                rollHasDevelopedUri = false,
                storeDateTaken = 1_000L,
            ),
        )
        // Developed clip with poster.jpg -> prefers poster over viewfinder.
        assertEquals(
            ThumbnailChoice.RollClipPoster,
            chooseNewestThumbnailSource(
                rollTakenAt = 2_000L,
                rollIsClip = true,
                rollHasPoster = true,
                rollHasViewfinder = true,
                rollHasDevelopedUri = true,
                storeDateTaken = 2_000L,
            ),
        )
        // Clip without local files falls back to developed URI.
        assertEquals(
            ThumbnailChoice.RollDevelopedUri,
            chooseNewestThumbnailSource(
                rollTakenAt = 2_000L,
                rollIsClip = true,
                rollHasPoster = false,
                rollHasViewfinder = false,
                rollHasDevelopedUri = true,
                storeDateTaken = 1_000L,
            ),
        )
        // Newer MediaStore video/photo (e.g. roll cleared) -> StoreMediaUri.
        assertEquals(
            ThumbnailChoice.StoreMediaUri,
            chooseNewestThumbnailSource(
                rollTakenAt = 1_000L,
                rollIsClip = false,
                rollHasPoster = false,
                rollHasViewfinder = true,
                rollHasDevelopedUri = true,
                storeDateTaken = 3_000L,
            ),
        )
        // Still photo on roll -> prefers developed URI, else viewfinder.
        assertEquals(
            ThumbnailChoice.RollPhotoViewfinder,
            chooseNewestThumbnailSource(
                rollTakenAt = 2_000L,
                rollIsClip = false,
                rollHasPoster = false,
                rollHasViewfinder = true,
                rollHasDevelopedUri = false,
                storeDateTaken = 1_000L,
            ),
        )
        // Empty roll and empty store -> None.
        assertEquals(
            ThumbnailChoice.None,
            chooseNewestThumbnailSource(
                rollTakenAt = null,
                rollIsClip = false,
                rollHasPoster = false,
                rollHasViewfinder = false,
                rollHasDevelopedUri = false,
                storeDateTaken = null,
            ),
        )
    }

    // ---- Cinema-first StyleSheet picker helpers -------------------------------------------------

    @Test
    fun videoModePickerIncludesCineStillAndDoubleXInCinemaTabAndPrintsOn2383() {
        val vision500t = testStock("kodak_vision3_500t", "Kodak Vision3 500T", cine = true, printName = "Kodak Vision 2383")
        val vision50d = testStock("kodak_vision3_50d", "Kodak Vision3 50D", cine = true, printName = "Kodak Vision 2383")
        val cinestill800t = testStock("cinestill_800t", "CineStill 800T", cine = false, printName = "Kodak Portra Endura")
        val doubleX = testStock("kodak_doublex", "Kodak Double-X 5222", cine = true, bw = true, printName = "Ilford Multigrade")
        val portra = testStock("kodak_portra_400", "Kodak Portra 400", cine = false, printName = "Kodak Portra Endura")
        val all = listOf(portra, cinestill800t, doubleX, vision50d, vision500t)

        // Video mode Cinema tab puts cinema stocks first (including CineStill 800T and Double-X), excluding Portra.
        val videoCinema = stocksForPickerTab(all, FilmType.Cinema, videoMode = true).map { it.id }
        assertTrue("Vision3 500T in Cinema tab", "kodak_vision3_500t" in videoCinema)
        assertTrue("CineStill 800T in Cinema tab in video mode", "cinestill_800t" in videoCinema)
        assertTrue("Double-X in Cinema tab in video mode", "kodak_doublex" in videoCinema)
        assertFalse("Portra stays out of Cinema tab", "kodak_portra_400" in videoCinema)
        assertEquals("Vision3 500T leads cinema-first order", VideoStocks.DEFAULT_STOCK_ID, videoCinema.first())

        // Still mode keeps CineStill on Color Negative and Double-X on B&W.
        assertEquals(FilmType.Cinema, pickerTabForStock(cinestill800t, videoMode = true))
        assertEquals(FilmType.Negative, pickerTabForStock(cinestill800t, videoMode = false))
        assertEquals(FilmType.Cinema, pickerTabForStock(doubleX, videoMode = true))
        assertEquals(FilmType.BlackAndWhite, pickerTabForStock(doubleX, videoMode = false))

        // CineStill leaflet cites Kodak Vision 2383 in video mode and Portra Endura in still mode.
        assertEquals("Printed on Kodak Vision 2383. Developed C-41.", leafletLine(cinestill800t, videoMode = true))
        assertEquals("Printed on Kodak Portra Endura. Developed C-41.", leafletLine(cinestill800t, videoMode = false))
    }

    private fun testStock(
        id: String,
        name: String,
        cine: Boolean = false,
        bw: Boolean = false,
        reversal: Boolean = false,
        printName: String = "Kodak Endura",
    ): FilmStock = FilmStock(
        id = id,
        name = name,
        printName = printName,
        lutFile = "",
        lutSize = 33,
        lutColumns = 33,
        stopsAboveMidgray = 4f,
        cine = cine,
        reversal = reversal,
        filmFormatMm = 35f,
        halation = Halation(
            strength = floatArrayOf(0f, 0f, 0f),
            firstSigmaUm = floatArrayOf(0f, 0f, 0f),
            bounces = 0,
            bounceDecay = 0f,
            renormalize = false,
            scatterCoreUm = floatArrayOf(0f, 0f, 0f),
            scatterTailUm = floatArrayOf(0f, 0f, 0f),
            scatterTailWeight = floatArrayOf(0f, 0f, 0f),
        ),
        grain = Grain(
            particleAreaUm2 = 0f,
            particleScale = floatArrayOf(1f, 1f, 1f),
            uniformity = floatArrayOf(1f, 1f, 1f),
            blurPx = 0f,
        ),
        bw = bw,
    )
}
