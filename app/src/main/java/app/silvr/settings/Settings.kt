package app.silvr.settings

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import app.silvr.camera.CaptureStackMode
import app.silvr.camera.FlashMode
import app.silvr.camera.ShutterSpeed
import app.silvr.camera.TimerMode
import app.silvr.film.FilmFormat
import app.silvr.film.VideoAspect
import app.silvr.film.VideoFps
import app.silvr.film.VideoGate
import app.silvr.gl.FocusAssistMode
import app.silvr.gl.LumaMeterMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** Frame shapes, as width / height when held upright. */
enum class Aspect(val label: String, val portrait: Float) {
    FourThree("4:3", 3f / 4f),
    ThreeTwo("3:2", 2f / 3f),
    FiveFour("5:4", 4f / 5f),
    Square("1:1", 1f);

    fun next() = entries[(ordinal + 1) % entries.size]
}

/** sRGB maximizes universal web/Instagram/Android compatibility; Display P3 widens saturated film dye headroom. */
enum class ExportColorSpace(val label: String, val negs: String) {
    Srgb("sRGB", "sRGB"),
    DisplayP3("Display P3", "Display P3");

    fun next() = entries[(ordinal + 1) % entries.size]
}

/**
 * What the shutter sounds like: the film camera that goes with the loaded format (16 mm, Half,
 * 35 mm, 120, 4×5; docs/plan-film-shutter.md) or Android's own click.
 */
enum class ShutterVoice(val label: String) {
    FilmCamera("Film camera"),
    Android("Android"),
}

/**
 * Controls how MaterialGlass renders optical chrome across live viewfinder/video and static screens.
 * Defaults to [Full] so live liquid-glass refraction and blur are never reduced out of the box.
 */
enum class GlassEffectMode(val label: String) {
    Full("Full"),
    StillOnly("Still only"),
    Reduced("Reduced"),
}

data class SilvrSettings(
    val stockId: String? = null,
    /** 3:2, a 35 mm frame's shape, unless chosen otherwise (4:3 is the phone sensor's). */
    val aspect: Aspect = Aspect.ThreeTwo,
    /** Film gate size (16 mm, Half, 35 mm, 120, 4×5): scales grain and halation in viewfinder and develop. */
    val filmFormat: FilmFormat = FilmFormat.Small,
    val grid: Boolean = false,
    /** The viewfinder's white balance in Kelvin, or null for the camera's auto. */
    val wbKelvin: Int? = null,
    /** Manual exposure compensation in stops, restored when [lockBalancesAcrossStocks] is on. */
    val exposureEv: Float = 0f,
    /**
     * Shutter priority for stills: Auto, or a speed Silvr holds while it sets the sensor's gain
     * (docs/plan-film-exposure.md). It stays set until changed, like a dial; the flash turns it off.
     */
    val shutterSpeed: ShutterSpeed = ShutterSpeed.Auto,
    /** Keeps manual exposure compensation and warmth locked across film stock switches. */
    val lockBalancesAcrossStocks: Boolean = true,
    val flash: FlashMode = FlashMode.Off,
    val timerMode: TimerMode = TimerMode.Off,
    val intervalSeconds: Int = 5,
    val intervalShots: Int = 5,
    /** Keep what the camera captured (the DNG) in Pictures/Silvr/RAW too. */
    val keepOriginal: Boolean = false,
    /** Capture RAW (DNG) for negs to develop, when the camera supports it. */
    val raw: Boolean = true,
    /** With RAW: several DNGs merged into one (Lightroom-style RAW HDR). The default. */
    val hdr: Boolean = true,
    /** Whether HDR burst uses automatic bracket/night choice or forced 4-frame night stack. */
    val captureStackMode: CaptureStackMode = CaptureStackMode.AutoHdr,
    val lumaMeter: LumaMeterMode = LumaMeterMode.Off,
    val focusAssist: FocusAssistMode = FocusAssistMode.Off,
    val contactSheetDarkPaper: Boolean = true,
    val shutterSound: Boolean = true,
    val shutterVoice: ShutterVoice = ShutterVoice.FilmCamera,
    /** After each still, the film camera's wind: its sound (with [shutterSound]) and its feel (with [haptics]). */
    val filmWind: Boolean = true,
    val haptics: Boolean = true,
    val exportColorSpace: ExportColorSpace = ExportColorSpace.Srgb,
    /** Advise film rolls matching live light, faces, and dynamic range without auto-switching. */
    val stockAdvisor: Boolean = true,
    /** Remembered film stock for video mode, or null for [app.silvr.film.VideoStocks.DEFAULT_STOCK_ID]. */
    val videoStockId: String? = null,
    val videoFps: VideoFps = VideoFps.Fps24,
    val videoAspect: VideoAspect = VideoAspect.FourThree,
    val videoGate: VideoGate = VideoGate.Super35,
    val videoSound: Boolean = true,
    /** Locked Kelvin white balance for video mode, or null for automatic (Lab) balance. */
    val videoWbKelvin: Int? = null,
    /** MaterialGlass rendering mode: [GlassEffectMode.Full] by default, with opt-in live-only or global reduction. */
    val glassEffectMode: GlassEffectMode = GlassEffectMode.Full,
) {
    /** Convenience alias for global glass reduction ([GlassEffectMode.Reduced]). */
    val reduceGlassEffects: Boolean get() = glassEffectMode == GlassEffectMode.Reduced
}

private val Context.store by preferencesDataStore("silvr")

class SettingsStore(private val context: Context) {
    val settings: Flow<SilvrSettings> = context.store.data.map { p -> read(p) }

    suspend fun update(transform: (SilvrSettings) -> SilvrSettings) {
        context.store.edit { p ->
            write(p, transform(read(p)))
        }
    }

    internal companion object {
        internal object Keys {
            val stock = stringPreferencesKey("stock")
            val aspect = stringPreferencesKey("aspect")
            val filmFormat = stringPreferencesKey("film_format")
            val grid = booleanPreferencesKey("grid")
            val wbKelvin = intPreferencesKey("wb_kelvin")
            val exposureEv = floatPreferencesKey("exposure_ev")
            val shutterSpeed = stringPreferencesKey("shutter_speed")
            val lockBalancesAcrossStocks = booleanPreferencesKey("lock_balances_across_stocks")
            val flash = stringPreferencesKey("flash")
            val timerMode = stringPreferencesKey("timer_mode")
            val intervalSeconds = intPreferencesKey("interval_seconds")
            val intervalShots = intPreferencesKey("interval_shots")
            val keepOriginal = booleanPreferencesKey("keep_original")
            val raw = booleanPreferencesKey("raw")
            val hdr = booleanPreferencesKey("hdr")
            val captureStackMode = stringPreferencesKey("capture_stack_mode")
            val lumaMeter = stringPreferencesKey("luma_meter")
            val focusAssist = stringPreferencesKey("focus_assist")
            val contactSheetDarkPaper = booleanPreferencesKey("contact_sheet_dark_paper")
            val shutterSound = booleanPreferencesKey("shutter_sound")
            val shutterVoice = stringPreferencesKey("shutter_voice")
            val filmWind = booleanPreferencesKey("film_wind")
            val haptics = booleanPreferencesKey("haptics")
            val exportColorSpace = stringPreferencesKey("export_color_space")
            val stockAdvisor = booleanPreferencesKey("stock_advisor")
            val videoStock = stringPreferencesKey("video_stock")
            val videoFps = stringPreferencesKey("video_fps")
            val videoAspect = stringPreferencesKey("video_aspect")
            val videoGate = stringPreferencesKey("video_gate")
            val videoSound = booleanPreferencesKey("video_sound")
            val videoWbKelvin = intPreferencesKey("video_wb_kelvin")
            val glassEffectMode = stringPreferencesKey("glass_effect_mode")
            val reduceGlassEffects = booleanPreferencesKey("reduce_glass_effects")
            /** Set once settings are written after the default frame became 3:2. */
            val frameDefault32 = booleanPreferencesKey("frame_default_3_2")
        }

        internal fun write(p: MutablePreferences, s: SilvrSettings) {
            if (s.stockId != null) p[Keys.stock] = s.stockId else p.remove(Keys.stock)
            p[Keys.aspect] = s.aspect.name
            p[Keys.frameDefault32] = true
            p[Keys.filmFormat] = s.filmFormat.name
            p[Keys.grid] = s.grid
            if (s.wbKelvin != null) p[Keys.wbKelvin] = s.wbKelvin else p.remove(Keys.wbKelvin)
            p[Keys.exposureEv] = s.exposureEv
            p[Keys.shutterSpeed] = s.shutterSpeed.name
            p[Keys.lockBalancesAcrossStocks] = s.lockBalancesAcrossStocks
            p[Keys.flash] = s.flash.name
            p[Keys.timerMode] = s.timerMode.name
            p[Keys.intervalSeconds] = s.intervalSeconds
            p[Keys.intervalShots] = s.intervalShots
            p[Keys.keepOriginal] = s.keepOriginal
            p[Keys.raw] = s.raw
            p[Keys.hdr] = s.hdr
            p[Keys.captureStackMode] = s.captureStackMode.name
            p[Keys.lumaMeter] = s.lumaMeter.name
            p[Keys.focusAssist] = s.focusAssist.name
            p[Keys.contactSheetDarkPaper] = s.contactSheetDarkPaper
            p[Keys.shutterSound] = s.shutterSound
            p[Keys.shutterVoice] = s.shutterVoice.name
            p[Keys.filmWind] = s.filmWind
            p[Keys.haptics] = s.haptics
            p[Keys.exportColorSpace] = s.exportColorSpace.name
            p[Keys.stockAdvisor] = s.stockAdvisor
            if (s.videoStockId != null) p[Keys.videoStock] = s.videoStockId else p.remove(Keys.videoStock)
            p[Keys.videoFps] = s.videoFps.name
            p[Keys.videoAspect] = s.videoAspect.name
            p[Keys.videoGate] = s.videoGate.name
            p[Keys.videoSound] = s.videoSound
            if (s.videoWbKelvin != null) p[Keys.videoWbKelvin] = s.videoWbKelvin else p.remove(Keys.videoWbKelvin)
            p[Keys.glassEffectMode] = s.glassEffectMode.name
            p[Keys.reduceGlassEffects] = s.glassEffectMode == GlassEffectMode.Reduced
        }

        internal fun read(p: Preferences) = SilvrSettings(
            stockId = p[Keys.stock],
            // Every save stored the frame, so a 4:3 from before the 3:2 default is the old default,
            // not a choice: it reads as 3:2 until settings are saved again.
            aspect = enumOr(p[Keys.aspect], Aspect.ThreeTwo).let {
                if (it == Aspect.FourThree && p[Keys.frameDefault32] != true) Aspect.ThreeTwo else it
            },
            filmFormat = enumOr(p[Keys.filmFormat], FilmFormat.Small),
            grid = p[Keys.grid] ?: false,
            wbKelvin = p[Keys.wbKelvin],
            exposureEv = p[Keys.exposureEv] ?: 0f,
            shutterSpeed = enumOr(p[Keys.shutterSpeed], ShutterSpeed.Auto),
            lockBalancesAcrossStocks = p[Keys.lockBalancesAcrossStocks] ?: true,
            flash = enumOr(p[Keys.flash], FlashMode.Off),
            timerMode = enumOr(p[Keys.timerMode], TimerMode.Off),
            intervalSeconds = (p[Keys.intervalSeconds] ?: 5).coerceIn(1, 60),
            intervalShots = (p[Keys.intervalShots] ?: 5).coerceAtLeast(0),
            keepOriginal = p[Keys.keepOriginal] ?: false,
            raw = p[Keys.raw] ?: true,
            hdr = p[Keys.hdr] ?: true,
            captureStackMode = enumOr(p[Keys.captureStackMode], CaptureStackMode.AutoHdr),
            lumaMeter = enumOr(p[Keys.lumaMeter], LumaMeterMode.Off),
            focusAssist = parseFocusAssistMode(p[Keys.focusAssist]),
            contactSheetDarkPaper = p[Keys.contactSheetDarkPaper] ?: true,
            shutterSound = p[Keys.shutterSound] ?: true,
            shutterVoice = enumOr(p[Keys.shutterVoice], ShutterVoice.FilmCamera),
            filmWind = p[Keys.filmWind] ?: true,
            haptics = p[Keys.haptics] ?: true,
            exportColorSpace = enumOr(p[Keys.exportColorSpace], ExportColorSpace.Srgb),
            stockAdvisor = p[Keys.stockAdvisor] ?: true,
            videoStockId = p[Keys.videoStock],
            videoFps = enumOr(p[Keys.videoFps], VideoFps.Fps24),
            videoAspect = enumOr(p[Keys.videoAspect], VideoAspect.FourThree),
            videoGate = enumOr(p[Keys.videoGate], VideoGate.Super35),
            videoSound = p[Keys.videoSound] ?: true,
            videoWbKelvin = p[Keys.videoWbKelvin],
            glassEffectMode = p[Keys.glassEffectMode]?.let { enumOr(it, GlassEffectMode.Full) }
                ?: if (p[Keys.reduceGlassEffects] == true) GlassEffectMode.Reduced else GlassEffectMode.Full,
        )

        /**
         * Maps stored focus-assist values, preserving peaking for installs that stored the
         * removed `LoupeAndPeaking` mode (which had peaking on) before the loupe was dropped.
         */
        internal fun parseFocusAssistMode(stored: String?): FocusAssistMode = when (stored) {
            "LoupeAndPeaking" -> FocusAssistMode.Peaking
            else -> enumOr(stored, FocusAssistMode.Off)
        }

        private inline fun <reified E : Enum<E>> enumOr(name: String?, default: E): E =
            name?.let { enumValues<E>().firstOrNull { it.name == name } } ?: default
    }
}
