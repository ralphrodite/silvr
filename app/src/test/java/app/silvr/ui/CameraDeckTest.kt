package app.silvr.ui

import app.silvr.camera.CameraUi
import app.silvr.camera.FlashMode
import app.silvr.camera.ShutterSpeed
import app.silvr.camera.TimerMode
import app.silvr.film.FilmStock
import app.silvr.film.Grain
import app.silvr.film.Halation
import app.silvr.settings.SilvrSettings
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The rebuilt camera's pure helpers (docs/plan-ui-rebuild-m3-expressive.md, phase 3). */
class CameraDeckTest {

    @Test
    fun modePillShowsTheModeAloneByDefault() {
        assertEquals("HDR", modePillLabel("HDR", TimerMode.Off, null))
    }

    @Test
    fun modePillAddsAnArmedTimerAndAFixedWhiteBalance() {
        assertEquals("1F RAW · 10 s", modePillLabel("1F RAW", TimerMode.TenSeconds, null))
        assertEquals("RAW · 3.2K", modePillLabel("RAW", TimerMode.Off, 3200))
        assertEquals("Night · Interval · 5.5K", modePillLabel("Night", TimerMode.Interval, 5500))
        assertEquals("JPEG · 3 s", modePillLabel("JPEG", TimerMode.ThreeSeconds, null))
    }

    @Test
    fun modePillShowsAShiftedExposureWithATrueMinus() {
        assertEquals("HDR · +0.7", modePillLabel("HDR", TimerMode.Off, null, ev = 0.7f))
        assertEquals("RAW · −1.3 · 10 s", modePillLabel("RAW", TimerMode.TenSeconds, null, ev = -1.3f))
        assertEquals("HDR", modePillLabel("HDR", TimerMode.Off, null, ev = 0.004f))
    }

    @Test
    fun flashCyclesOffAutoOnAndShowsItsMode() {
        assertEquals(FlashMode.Auto, nextFlashMode(FlashMode.Off))
        assertEquals(FlashMode.On, nextFlashMode(FlashMode.Auto))
        assertEquals(FlashMode.Off, nextFlashMode(FlashMode.On))
        assertEquals(Symbol.FlashOff, flashSymbol(FlashMode.Off))
        assertEquals(Symbol.FlashAuto, flashSymbol(FlashMode.Auto))
        assertEquals(Symbol.FlashOn, flashSymbol(FlashMode.On))
    }

    @Test
    fun zoomLabelsMarkTheActiveStopAndShowTheLiveZoomOffAStop() {
        val stops = listOf(0.6f, 1f, 2f)
        assertEquals(listOf(".6", "1×", "2"), zoomStopLabels(stops, 1f))
        val off = zoomStopLabels(stops, 1.5f)
        assertEquals(3, off.size)
        assertEquals("1.5×", off[activeZoomStopIndex(1.5f, stops)])
    }

    @Test
    fun slowShutterWarnsOnlyWhenNothingMoreUrgentIsShowing() {
        val slow = resolveCameraAlert(
            failedShotPresent = false, countdownSeconds = 0, intervalActive = false, intervalShotsDone = 0,
            bursting = false, nightStack = false, compare = false, styleFlashLabel = null,
            hdrSkipped = false, flashOn = false, emptyRollNotice = false,
            showGestureHint = false, cameraReady = true, slowShutter = "1/8",
        )!!
        assertEquals(CameraAlertKind.SlowShutter, slow.kind)
        assertEquals("1/8 · hold steady", slow.message)
        assertNull(slow.actionLabel)
        assertFalse(slow.isDanger)

        val fallbackFirst = resolveCameraAlert(
            failedShotPresent = false, countdownSeconds = 0, intervalActive = false, intervalShotsDone = 0,
            bursting = false, nightStack = false, compare = false, styleFlashLabel = null,
            hdrSkipped = true, flashOn = false, emptyRollNotice = false,
            showGestureHint = false, cameraReady = true, slowShutter = "1/8",
        )!!
        assertEquals(CameraAlertKind.TooDarkForHdr, fallbackFirst.kind)

        val none = resolveCameraAlert(
            failedShotPresent = false, countdownSeconds = 0, intervalActive = false, intervalShotsDone = 0,
            bursting = false, nightStack = false, compare = false, styleFlashLabel = null,
            hdrSkipped = false, flashOn = false, emptyRollNotice = false,
            showGestureHint = false, cameraReady = true,
        )
        assertNull(none)
    }

    @Test
    fun theModePillShowsAHeldShutterSpeedBeforeTheCompensation() {
        assertEquals("HDR · 1/8", modePillLabel("HDR", TimerMode.Off, null, shutter = "1/8"))
        assertEquals("RAW · 1s · −0.7 · 10 s", modePillLabel("RAW", TimerMode.TenSeconds, null, ev = -0.7f, shutter = "1s"))
    }

    @Test
    fun shutterPriorityHoldsItsSpeedOnlyForStillsWithoutTheFlash() {
        val back = CameraUi(hasFlash = true, minExposureNs = 10_000L, maxExposureNs = 300_000_000L)
        val eighth = SilvrSettings(shutterSpeed = ShutterSpeed.S8)
        assertEquals(125_000_000L, activeShutterNs(eighth, back, isVideo = false))
        assertNull(activeShutterNs(SilvrSettings(), back, isVideo = false))
        assertNull(activeShutterNs(eighth, back, isVideo = true))
        assertNull(activeShutterNs(eighth.copy(flash = FlashMode.Auto), back, isVideo = false))
        assertNull(activeShutterNs(eighth.copy(flash = FlashMode.On), back, isVideo = false))
        // The front camera has no flash unit to fire, whatever the setting.
        assertEquals(125_000_000L, activeShutterNs(eighth.copy(flash = FlashMode.On), back.copy(front = true), isVideo = false))
        // A speed past the camera's range is held at its edge.
        assertEquals(300_000_000L, activeShutterNs(SilvrSettings(shutterSpeed = ShutterSpeed.S1), back, isVideo = false))

        assertEquals("From the meter", shutterRowNote(SilvrSettings(), back))
        assertEquals("Auto with flash", shutterRowNote(eighth.copy(flash = FlashMode.Auto), back))
        assertNull(shutterRowNote(SilvrSettings(shutterSpeed = ShutterSpeed.S30), back))
    }

    @Test
    fun theShutterRowSaysHowASlowHeldSpeedIsTaken() {
        // The POCO X7 Pro's back camera: a full-size RAW every 1/20 s (docs/plan-handheld-long-exposure.md).
        val raw = CameraUi(raw = true, minExposureNs = 51_480L, maxExposureNs = 30_000_000_000L, shortestRawFrameNs = 50_000_000L)
        fun note(speed: ShutterSpeed, cam: CameraUi = raw) = shutterRowNote(SilvrSettings(shutterSpeed = speed), cam)
        assertNull(note(ShutterSpeed.S15))
        assertEquals("2 frames of 1/16 s", note(ShutterSpeed.S8))
        assertEquals("5 frames of 1/20 s", note(ShutterSpeed.S4))
        assertEquals("10 frames of 1/20 s", note(ShutterSpeed.S2))
        assertEquals("16 frames of 1/16 s", note(ShutterSpeed.S1))
        // The camera's JPEGs can't be stacked: one long frame.
        val jpeg = raw.copy(raw = false, shortestRawFrameNs = 0L)
        assertEquals("One frame · hold steady", note(ShutterSpeed.S2, jpeg))
        assertNull(note(ShutterSpeed.S15, jpeg))

        // The meter judges a long exposure by its frames' length, which sets their ISO.
        assertEquals(50_000_000L, heldFrameNs(500_000_000L, raw))
        assertEquals(500_000_000L, heldFrameNs(500_000_000L, jpeg))
        assertEquals(33_333_333L, heldFrameNs(33_333_333L, raw))
    }

    @Test
    fun shutterPrioritysMeterWarningNamesTheSpeedAndTheStopsOff() {
        assertEquals("Too bright for 1/30 s · +2.3", shutterMeterWarning(33_333_333L, 2.3f))
        assertEquals("Too dark for 1/500 s · −1.7", shutterMeterWarning(2_000_000L, -1.7f))
        assertEquals("Too dark for 1s · −0.6", shutterMeterWarning(1_000_000_000L, -0.6f))
        assertEquals(". Shutter 1/8 s, over by 2.3 stops", shutterPriorityDescription(125_000_000L, 2.3f))
        assertEquals(". Shutter 1/8 s", shutterPriorityDescription(125_000_000L, null))
        assertEquals("", shutterPriorityDescription(null, null))

        // The meter's pill comes before the slow-shutter one, and after a fallback.
        val meter = resolveCameraAlert(
            failedShotPresent = false, countdownSeconds = 0, intervalActive = false, intervalShotsDone = 0,
            bursting = false, nightStack = false, compare = false, styleFlashLabel = null,
            hdrSkipped = false, flashOn = false, emptyRollNotice = false,
            showGestureHint = false, cameraReady = true, slowShutter = "1/8",
            shutterMeter = "Too dark for 1/8 s · −1.0",
        )!!
        assertEquals(CameraAlertKind.ShutterMeter, meter.kind)
        assertEquals("Too dark for 1/8 s · −1.0", meter.message)
        assertFalse(meter.isDanger)
        val fallbackFirst = resolveCameraAlert(
            failedShotPresent = false, countdownSeconds = 0, intervalActive = false, intervalShotsDone = 0,
            bursting = false, nightStack = false, compare = false, styleFlashLabel = null,
            hdrSkipped = true, flashOn = false, emptyRollNotice = false,
            showGestureHint = false, cameraReady = true, shutterMeter = "Too dark for 1/8 s · −1.0",
        )!!
        assertEquals(CameraAlertKind.TooDarkForHdr, fallbackFirst.kind)
    }

    @Test
    fun cameraControlsReadTheFilmsSpeedNotTheSensorsGain() {
        // Portra 400 loaded, the sensor at ISO 1250: the header names the film.
        val portra = stock("kodak_portra_400", "Kodak Portra 400")
        assertEquals("1/60 · ISO 400", cameraControlsReadout(16_666_667L, portra.iso))
        assertEquals("1/8 · ISO 3200", cameraControlsReadout(125_000_000L, 3200))
        assertEquals("1s", cameraControlsReadout(1_000_000_000L, 0))
        assertEquals("1/60 · ISO 500 · 5 min left", videoControlsReadout(16_666_667L, 500, 300L))
    }

    @Test
    fun slowShutterWarnsAStopLaterForAMergedBurst() {
        assertEquals(66_666_667L, slowShutterThresholdNs(CaptureMode.Hdr))
        assertEquals(66_666_667L, slowShutterThresholdNs(CaptureMode.Night))
        assertEquals(33_333_333L, slowShutterThresholdNs(CaptureMode.Raw))
        assertEquals(33_333_333L, slowShutterThresholdNs(CaptureMode.Jpeg))
    }

    @Test
    fun slowShutterDropsToOneThirtiethOnSingleFrameFallback() {
        assertEquals(33_333_333L, slowShutterThresholdNs(CaptureMode.Hdr, singleFrameFallback = true))
        assertEquals(33_333_333L, slowShutterThresholdNs(CaptureMode.Night, singleFrameFallback = true))
        assertEquals(33_333_333L, slowShutterThresholdNs(CaptureMode.Raw, singleFrameFallback = true))
        assertEquals(33_333_333L, slowShutterThresholdNs(CaptureMode.Jpeg, singleFrameFallback = true))
    }

    @Test
    fun slowZoneLeavesOnlyAThirdOfAStopFaster() {
        val threshold = 33_333_333L
        assertFalse(inSlowShutterZone(false, 33_000_000L, threshold))
        assertTrue(inSlowShutterZone(false, threshold, threshold))
        assertTrue(inSlowShutterZone(true, 30_000_000L, threshold)) // hovering just under 1/30
        assertFalse(inSlowShutterZone(true, 26_000_000L, threshold)) // a third of a stop faster
    }

    @Test
    fun slowShutterPillShowsAtMostOncePerCooldown() {
        assertTrue(slowShutterNoticeDue(nowMs = 1_000L, lastShownMs = null))
        assertFalse(slowShutterNoticeDue(nowMs = 10_000L, lastShownMs = 1_000L))
        assertTrue(slowShutterNoticeDue(nowMs = 31_000L, lastShownMs = 1_000L))
    }

    @Test
    fun filmCarouselLeadsWithTheLoadedStockThenTheSuggestion() {
        val portra = stock("kodak_portra_400", "Kodak Portra 400")
        val gold = stock("kodak_gold_200", "Kodak Gold 200")
        val ektar = stock("kodak_ektar_100", "Kodak Ektar 100")
        val trix = stock("kodak_trix", "Kodak Tri-X 400", bw = true)
        val items = cameraFilmItems(listOf(portra, gold, ektar, trix), loaded = ektar, suggested = trix)
        assertEquals(listOf("kodak_ektar_100", "kodak_trix", "kodak_portra_400", "kodak_gold_200"), items.map { it.id })
        assertEquals(ektar.label, items.first().shortName)
    }

    @Test
    fun filmCarouselKeepsALoadedStockMissingFromTheList() {
        val portra = stock("kodak_portra_400", "Kodak Portra 400")
        val custom = stock("my_stock", "Kodak Gold 200")
        val items = cameraFilmItems(listOf(portra), loaded = custom, suggested = null)
        assertEquals(listOf("my_stock", "kodak_portra_400"), items.map { it.id })
    }

    @Test
    fun filmCardLabelPutsMakerOnBareCodesAndCleansVerboseNames() {
        assertEquals("CineStill\n800T", filmCardLabel(stock("cinestill_800t", "CineStill 800T")))
        assertEquals("CineStill\n400D", filmCardLabel(stock("cinestill_400d", "CineStill 400D")))
        assertEquals("Fuji\nC200", filmCardLabel(stock("fujifilm_c200", "Fujifilm C200")))
        assertEquals("Fuji\nF-64D", filmCardLabel(stock("fujifilm_f64d", "Fujifilm F-64D")))
        assertEquals("Lomo\nColor 100", filmCardLabel(stock("lomography_color_100", "Lomography Color Negative 100")))
        assertEquals("Aerocolor IV", filmCardLabel(stock("kodak_aerocolor_2460", "Kodak Aerocolor IV 2460")))
        assertEquals("Aerochrome IR", filmCardLabel(stock("kodak_aerochrome_1443", "Kodak Aerochrome III 1443 (infrared)")))
        assertEquals("Double-X 5222", filmCardLabel(stock("kodak_doublex", "Kodak Double-X Negative Film 5222", bw = true)))
        assertEquals("Tri-X 7266", filmCardLabel(stock("kodak_trix", "Kodak Tri-X Reversal Film 7266", bw = true)))
        assertEquals("Tri-X 400", filmCardLabel(stock("kodak_trix400_d76_8min", "Kodak Tri-X 400 (experimental)", bw = true)))
        assertEquals("Delta 3200", filmCardLabel(stock("ilford_delta_3200", "Ilford Delta 3200 Professional", bw = true)))
        assertEquals("Acros 100 II", filmCardLabel(stock("fujifilm_acros_100_ii", "Fujifilm Neopan 100 Acros II", bw = true)))
        assertEquals("Reala 100", filmCardLabel(stock("fujifilm_reala_100", "Fujifilm Superia Reala 100")))
        assertEquals("Ektachrome 100", filmCardLabel(stock("kodak_ektachrome_100", "Kodak Ektachrome 100")))
        assertEquals("Portra 400", filmCardLabel(stock("kodak_portra_400", "Kodak Portra 400")))
        assertEquals("LomoChrome Metropolis", filmCardLabel(stock("lomography_lomochrome_metropolis", "LomoChrome Metropolis")))
    }

    @Test
    fun everyBundledFilmStockProducesACompactTwoLineCardLabel() {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val repoRoot = listOf(cwd, cwd.parentFile).firstOrNull { File(it, "third_party/negs/data/profiles").isDirectory }
            ?: error("Could not locate repo root from $cwd")
        val seen = linkedMapOf<String, String>()
        val manifest = JSONArray(File(repoRoot, "app/src/main/assets/luts/manifest.json").readText())
        for (i in 0 until manifest.length()) {
            val obj = manifest.getJSONObject(i)
            seen[obj.getString("id")] = obj.getString("name")
        }
        File(repoRoot, "third_party/negs/data/profiles").walkTopDown()
            .filter { it.isFile && it.extension == "json" }
            .forEach { file ->
                val json = JSONObject(file.readText())
                val metadata = json.optJSONObject("metadata")
                if (metadata?.optString("version").orEmpty().startsWith("negs-")) return@forEach
                val info = json.optJSONObject("info") ?: return@forEach
                if (info.optString("stage") == "printing" || info.optString("support") == "paper") return@forEach
                val id = info.optString("stock").ifBlank { file.nameWithoutExtension }
                val name = info.optString("name").ifBlank { id }
                seen.putIfAbsent(id, name)
            }
        assertTrue("expected at least 50 bundled film stocks, found ${seen.size}", seen.size >= 50)
        val problems = mutableListOf<String>()
        for ((id, name) in seen) {
            val s = stock(id, name)
            val card = filmCardLabel(s)
            val explicitLines = card.split('\n')
            val words = card.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (explicitLines.size > 2) problems += "$id -> '$card' has ${explicitLines.size} explicit lines"
            if (words.any { it.length > 10 }) problems += "$id -> '$card' has word > 10 chars"
            if (words.size > 3) problems += "$id -> '$card' has ${words.size} words"
            if (s.brand.isNotEmpty() && words.size == 1) problems += "$id -> '$card' is a bare code without maker"
        }
        assertTrue("Film card label issues:\n${problems.joinToString("\n")}", problems.isEmpty())
    }

    @Test
    fun makerComesFromTheIdWhenTheNameLeavesItOut() {
        assertEquals("Kodak", stock("kodak_portra_400", "Kodak Portra 400").brand)
        assertEquals("Lomography", stock("lomography_lomochrome_metropolis", "LomoChrome Metropolis").brand)
        assertEquals("LomoChrome Metropolis", stock("lomography_lomochrome_metropolis", "LomoChrome Metropolis").label)
        assertEquals("", stock("fotufilm_infrared_color", "Infrared Color (creative)").brand)
    }

    @Test
    fun displayedZoomSnapsToPendingStopTargetWithoutIntermediateDecimals() {
        val stops = listOf(1f, 2f, 3f)
        // Mid-animation from 1x -> 2x after tapping 2: pill immediately reads 2x, never 1.4x
        val snappedTo2 = displayedZoom(actualZoom = 1.4f, pendingStopTarget = 2f)
        assertEquals(2f, snappedTo2, 1e-5f)
        assertEquals(listOf("1", "2×", "3"), zoomStopLabels(stops, snappedTo2))

        // Mid-animation from 2x -> 3x after tapping 3: pill immediately reads 3x, never 2.6x
        val snappedTo3 = displayedZoom(actualZoom = 2.6f, pendingStopTarget = 3f)
        assertEquals(listOf("1", "2", "3×"), zoomStopLabels(stops, snappedTo3))

        // Manual pinch zoom (no pending stop target) still displays live zoom
        val pinched = displayedZoom(actualZoom = 1.4f, pendingStopTarget = null)
        assertEquals(listOf("1.4×", "2", "3"), zoomStopLabels(stops, pinched))
    }

    private fun stock(id: String, name: String, bw: Boolean = false): FilmStock = FilmStock(
        id = id,
        name = name,
        printName = "Kodak Endura",
        lutFile = "",
        lutSize = 33,
        lutColumns = 33,
        stopsAboveMidgray = 4f,
        cine = false,
        reversal = false,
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
