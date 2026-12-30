package app.silvr.settings

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import app.silvr.camera.CaptureStackMode
import app.silvr.camera.FlashMode
import app.silvr.camera.ShutterSpeed
import app.silvr.camera.TimerMode
import app.silvr.capture.Developer
import app.silvr.film.FilmFormat
import app.silvr.film.VideoAspect
import app.silvr.film.VideoFps
import app.silvr.film.VideoGate
import app.silvr.gl.FocusAssistMode
import app.silvr.gl.LumaMeterMode
import app.silvr.settings.SettingsStore.Companion.Keys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsTest {
    private fun roundTrip(settings: SilvrSettings): SilvrSettings {
        val prefs = mutablePreferencesOf()
        SettingsStore.write(prefs, settings)
        return SettingsStore.read(prefs)
    }

    @Test
    fun defaultOutputSettingsOptimizeForInstagramCompatibilityAndSpeed() {
        val defaults = SilvrSettings()
        assertEquals(ExportColorSpace.Srgb, defaults.exportColorSpace)
        assertEquals("sRGB", defaults.exportColorSpace.negs)
        assertEquals("Display P3", ExportColorSpace.DisplayP3.negs)
        assertEquals(95, Developer.OUTPUT_JPEG_QUALITY)
        assertEquals(FilmFormat.Small, defaults.filmFormat)
    }

    @Test
    fun defaultVideoSettingsMatchConfirmedSpec() {
        val defaults = SilvrSettings()
        assertNull(defaults.videoStockId)
        assertEquals(VideoFps.Fps24, defaults.videoFps)
        assertEquals(VideoAspect.FourThree, defaults.videoAspect)
        assertEquals(VideoGate.Super35, defaults.videoGate)
        assertTrue(defaults.videoSound)
        assertNull(defaults.videoWbKelvin)
    }

    @Test
    fun legacyLoupeAndPeakingMapsToPeakingAndEveryFocusAssistValueRoundTrips() {
        val legacyPeaking = mutablePreferencesOf().apply {
            this[Keys.focusAssist] = "LoupeAndPeaking"
        }
        assertEquals(FocusAssistMode.Peaking, SettingsStore.read(legacyPeaking).focusAssist)
        assertEquals(FocusAssistMode.Peaking, SettingsStore.parseFocusAssistMode("LoupeAndPeaking"))

        val legacyLoupeOnly = mutablePreferencesOf().apply {
            this[Keys.focusAssist] = "Loupe"
        }
        assertEquals(FocusAssistMode.Off, SettingsStore.read(legacyLoupeOnly).focusAssist)
        assertEquals(FocusAssistMode.Off, SettingsStore.parseFocusAssistMode(null))
        assertEquals(FocusAssistMode.Off, SettingsStore.parseFocusAssistMode("unknown"))

        for (mode in FocusAssistMode.entries) {
            assertEquals(mode, roundTrip(SilvrSettings(focusAssist = mode)).focusAssist)
        }
    }

    @Test
    fun everySettingEnumAndFieldRoundTripsThroughPreferences() {
        assertEquals(SilvrSettings(), SettingsStore.read(emptyPreferences()))

        for (v in Aspect.entries) assertEquals(v, roundTrip(SilvrSettings(aspect = v)).aspect)
        for (v in FilmFormat.entries) assertEquals(v, roundTrip(SilvrSettings(filmFormat = v)).filmFormat)
        for (v in FlashMode.entries) assertEquals(v, roundTrip(SilvrSettings(flash = v)).flash)
        for (v in TimerMode.entries) assertEquals(v, roundTrip(SilvrSettings(timerMode = v)).timerMode)
        for (v in CaptureStackMode.entries) assertEquals(v, roundTrip(SilvrSettings(captureStackMode = v)).captureStackMode)
        for (v in LumaMeterMode.entries) assertEquals(v, roundTrip(SilvrSettings(lumaMeter = v)).lumaMeter)
        for (v in FocusAssistMode.entries) assertEquals(v, roundTrip(SilvrSettings(focusAssist = v)).focusAssist)
        for (v in ExportColorSpace.entries) assertEquals(v, roundTrip(SilvrSettings(exportColorSpace = v)).exportColorSpace)
        for (v in VideoFps.entries) assertEquals(v, roundTrip(SilvrSettings(videoFps = v)).videoFps)
        for (v in VideoAspect.entries) assertEquals(v, roundTrip(SilvrSettings(videoAspect = v)).videoAspect)
        for (v in VideoGate.entries) assertEquals(v, roundTrip(SilvrSettings(videoGate = v)).videoGate)
        for (v in ShutterVoice.entries) assertEquals(v, roundTrip(SilvrSettings(shutterVoice = v)).shutterVoice)
        for (v in ShutterSpeed.entries) assertEquals(v, roundTrip(SilvrSettings(shutterSpeed = v)).shutterSpeed)
        for (v in GlassEffectMode.entries) assertEquals(v, roundTrip(SilvrSettings(glassEffectMode = v)).glassEffectMode)

        val custom = SilvrSettings(
            stockId = "cinestill_800t",
            aspect = Aspect.FourThree,
            filmFormat = FilmFormat.Large,
            grid = true,
            wbKelvin = 3200,
            exposureEv = -0.7f,
            shutterSpeed = ShutterSpeed.S8,
            lockBalancesAcrossStocks = false,
            flash = FlashMode.On,
            timerMode = TimerMode.Interval,
            intervalSeconds = 15,
            intervalShots = 12,
            keepOriginal = true,
            raw = false,
            hdr = false,
            captureStackMode = CaptureStackMode.NightStack,
            lumaMeter = LumaMeterMode.GraphAndZebra,
            focusAssist = FocusAssistMode.Peaking,
            contactSheetDarkPaper = false,
            shutterSound = false,
            shutterVoice = ShutterVoice.Android,
            filmWind = false,
            haptics = false,
            exportColorSpace = ExportColorSpace.DisplayP3,
            stockAdvisor = false,
            glassEffectMode = GlassEffectMode.StillOnly,
            videoStockId = "kodak_vision3_250d",
            videoFps = VideoFps.Fps30,
            videoAspect = VideoAspect.Scope239,
            videoGate = VideoGate.Super8,
            videoSound = false,
            videoWbKelvin = 5600,
        )
        val prefs = mutablePreferencesOf()
        SettingsStore.write(prefs, custom)
        assertEquals(custom, SettingsStore.read(prefs))

        // Clearing nullable keys removes them from the same preferences map.
        val cleared = custom.copy(stockId = null, wbKelvin = null, videoStockId = null, videoWbKelvin = null)
        SettingsStore.write(prefs, cleared)
        assertEquals(cleared, SettingsStore.read(prefs))

        // Pre-3:2-default 4:3 migrates to 3:2 until settings are saved once.
        val preMigration = mutablePreferencesOf().apply {
            this[Keys.aspect] = Aspect.FourThree.name
        }
        assertEquals(Aspect.ThreeTwo, SettingsStore.read(preMigration).aspect)
    }

    @Test
    fun glassEffectModeDefaultsToFullAndMigratesLegacyReduceToggle() {
        val defaults = SilvrSettings()
        assertEquals(GlassEffectMode.Full, defaults.glassEffectMode)
        assertEquals(false, defaults.reduceGlassEffects)

        val legacyReduced = mutablePreferencesOf().apply {
            this[Keys.reduceGlassEffects] = true
        }
        val migrated = SettingsStore.read(legacyReduced)
        assertEquals(GlassEffectMode.Reduced, migrated.glassEffectMode)
        assertTrue(migrated.reduceGlassEffects)

        val legacyUnreduced = mutablePreferencesOf().apply {
            this[Keys.reduceGlassEffects] = false
        }
        assertEquals(GlassEffectMode.Full, SettingsStore.read(legacyUnreduced).glassEffectMode)

        // Explicit glass_effect_mode takes precedence over legacy boolean key.
        val explicitStillOnly = mutablePreferencesOf().apply {
            this[Keys.reduceGlassEffects] = true
            this[Keys.glassEffectMode] = GlassEffectMode.StillOnly.name
        }
        assertEquals(GlassEffectMode.StillOnly, SettingsStore.read(explicitStillOnly).glassEffectMode)
    }
}
