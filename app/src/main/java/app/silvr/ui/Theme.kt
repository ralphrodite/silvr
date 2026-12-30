package app.silvr.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.provider.Settings
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import app.silvr.R
import app.silvr.glass.GlassAppearance
import app.silvr.glass.GlassHaptics
import app.silvr.glass.LocalGlassConfig
import app.silvr.glass.LocalGlassHaptics
import app.silvr.glass.resolveGlassConfig
import app.silvr.glass.sizedFor

/*
 * Silvr Expressive + MaterialGlass tokens: full Google Material 3 Expressive paired with optical
 * liquid glass, a dynamic OKLab dark tonal palette seeded from the loaded film stock's accent,
 * smooth animated theme cross-fades, amber for live states, crimson for failures, and a strictly
 * achromatic photo matte behind photographs.
 *
 * Screens and ui/expressive/ read MaterialTheme.colorScheme.*, Silvr.overlay, Silvr.shutter, and
 * SilvrGlass.* for all dynamic colours and glass sizing; SilvrColors holds only fixed semantic constants.
 */

/** Spacing scale (`4 dp` base unit) plus hairline strokes. Single source of truth across `ui/`. */
object Space {
    val Zero = 0.dp
    val x1 = 4.dp
    val x2 = 8.dp
    val x3 = 12.dp
    val x4 = 16.dp
    val x5 = 20.dp
    val x6 = 24.dp
    val x8 = 32.dp
    val x12 = 48.dp
    val x16 = 64.dp
    val Hairline = 0.5.dp
    val StateStroke = 1.dp
}

/**
 * Fixed semantic colours that never shift with the loaded film stock: scrim, amber live states,
 * crimson errors/destructive actions, and the strictly achromatic photo matte. All surface, ink,
 * outline, tonal, and accent colours come dynamically from [MaterialTheme.colorScheme].
 */
object SilvrColors {
    val scrim = Color(0x8F080808)

    /** Amber: recording, bursts, developing, fallbacks, a shifted EV, a slow shutter. */
    val live = Color(0xFFF4B15A)
    val onLive = Color(0xFF2B1A05)
    val liveContainer = Color(0xFF4A3212)
    val onLiveContainer = Color(0xFFFFDDB0)

    /** Crimson: failures and destructive actions (Delete, Purge). */
    val error = Color(0xFFFFB4A8)
    val onError = Color(0xFF3B0A06)
    val errorContainer = Color(0xFF6A1E16)
    val onErrorContainer = Color(0xFFFFDAD4)

    /** The Neutral Matte Rule: behind photos and between them, strictly achromatic. */
    val photoMatte = Color(0xFF0E0E0E)

    /** Strictly achromatic dark-room glass tint over Viewer, Roll, and Editor photos. */
    val photoMatteGlass = Color(0xFF181818)
    val onPhotoMatte = Color(0xFFE6E6E6)
    val onPhotoMatteVariant = Color(0xFFA8A8A8)
}

/**
 * How far (OKLab distance x100) a film tint must sit from [SilvrColors.live], so a selected control
 * never passes for a live state (the Semantic Restraint Rule).
 */
const val MIN_TINT_TO_LIVE = 8f

/**
 * Softens a [FilmTheme.accent] into the dynamic scheme's `primary`: blended toward [onSurface]
 * until it clears 4.5:1 on both [surface] and [surfaceContainer] and sits at least
 * [MIN_TINT_TO_LIVE] from amber [SilvrColors.live].
 */
fun filmPrimaryFor(
    accent: Color,
    surface: Color = FilmPalette.tonalColor(accent, 0.187f, 0.012f),
    surfaceContainer: Color = FilmPalette.tonalColor(accent, 0.245f, 0.016f),
    onSurface: Color = FilmPalette.tonalColor(accent, 0.935f, 0.018f),
): Color {
    var mix = 0.14f
    var candidate = lerp(accent, onSurface, mix)
    while (
        (FilmPalette.contrast(candidate, surfaceContainer) < 4.5f ||
            FilmPalette.contrast(candidate, surface) < 4.5f ||
            FilmPalette.oklabDistance(candidate, SilvrColors.live) < MIN_TINT_TO_LIVE) &&
        mix < 1f
    ) {
        mix = (mix + 0.06f).coerceAtMost(1f)
        candidate = lerp(accent, onSurface, mix)
    }
    return candidate
}

/**
 * Full dynamic Material 3 dark tonal scheme derived from [filmTheme]'s accent in OKLab: subtle
 * hue-tinted surfaces (pure neutral graphite for B&W stocks), high-contrast harmonized inks, and
 * a vivid WCAG-verified primary accent.
 */
fun silvrColorScheme(filmTheme: FilmTheme = FilmPalette.Default): ColorScheme {
    val seed = filmTheme.accent
    val surfaceLowest = FilmPalette.tonalColor(seed, 0.163f, 0.009f)
    val surface = FilmPalette.tonalColor(seed, 0.187f, 0.012f)
    val surfaceLow = FilmPalette.tonalColor(seed, 0.219f, 0.014f)
    val surfaceContainer = FilmPalette.tonalColor(seed, 0.245f, 0.016f)
    val surfaceHigh = FilmPalette.tonalColor(seed, 0.283f, 0.019f)
    val surfaceHighest = FilmPalette.tonalColor(seed, 0.321f, 0.021f)
    val tonal = FilmPalette.tonalColor(seed, 0.297f, 0.024f)
    val onTonal = FilmPalette.tonalColor(seed, 0.905f, 0.026f)
    val onSurface = FilmPalette.tonalColor(seed, 0.935f, 0.018f)
    val onSurfaceVariant = FilmPalette.tonalColor(seed, 0.800f, 0.028f)
    val outline = FilmPalette.tonalColor(seed, 0.590f, 0.028f)
    val outlineVariant = FilmPalette.tonalColor(seed, 0.375f, 0.022f)

    val primary = filmPrimaryFor(seed, surface, surfaceContainer, onSurface)
    val onPrimary = if (FilmPalette.contrast(primary, surface) >= FilmPalette.contrast(primary, onSurface)) {
        surface
    } else {
        onSurface
    }
    val primaryContainer = lerp(surfaceHigh, seed, 0.22f)
    val onPrimaryContainer = lerp(onSurface, seed, 0.22f)

    return darkColorScheme(
        primary = primary,
        onPrimary = onPrimary,
        primaryContainer = primaryContainer,
        onPrimaryContainer = onPrimaryContainer,
        inversePrimary = primaryContainer,
        secondary = onSurfaceVariant,
        onSecondary = surface,
        secondaryContainer = tonal,
        onSecondaryContainer = onTonal,
        tertiary = SilvrColors.live,
        onTertiary = SilvrColors.onLive,
        tertiaryContainer = SilvrColors.liveContainer,
        onTertiaryContainer = SilvrColors.onLiveContainer,
        background = surface,
        onBackground = onSurface,
        surface = surface,
        onSurface = onSurface,
        surfaceVariant = surfaceContainer,
        onSurfaceVariant = onSurfaceVariant,
        surfaceTint = primary,
        inverseSurface = onSurface,
        inverseOnSurface = surface,
        surfaceBright = surfaceHighest,
        surfaceDim = surfaceLowest,
        surfaceContainerLowest = surfaceLowest,
        surfaceContainerLow = surfaceLow,
        surfaceContainer = surfaceContainer,
        surfaceContainerHigh = surfaceHigh,
        surfaceContainerHighest = surfaceHighest,
        outline = outline,
        outlineVariant = outlineVariant,
        error = SilvrColors.error,
        onError = SilvrColors.onError,
        errorContainer = SilvrColors.errorContainer,
        onErrorContainer = SilvrColors.onErrorContainer,
        scrim = SilvrColors.scrim,
    )
}

/** Component sizes for the rebuilt screens, on the 4 dp grid except strokes. */
object SilvrSize {
    val TouchTarget = 48.dp
    val OverlayButton = 44.dp
    val RoundButton = 64.dp
    val FilmCard = 76.dp
    val Shutter = 80.dp
    val ShutterDisc = 64.dp
    val ShutterRing = 2.dp
    val SeatWidth = 152.dp
    val SeatHeight = 92.dp
    val LastShotPhoto = 40.dp
    val ZoomStop = 40.dp
    val ChipHeight = 32.dp
    val ButtonHeight = 48.dp
    val ButtonHeightSmall = 40.dp
    val Icon = 24.dp
    val IconSmall = 20.dp
    val Fab = 64.dp
    val SelectedOutline = 2.dp
    val ListGap = 2.dp
    val ListRowMin = 56.dp
    val Badge = 20.dp
    val ProgressStroke = 4.dp
    val SelectedDot = 4.dp
    val TopBar = 64.dp
    val CountdownBadge = 112.dp
    val ShutterRow = 92.dp
    val AlertMaxWidth = 320.dp
    val HistogramWidth = 64.dp
    val HistogramHeight = 20.dp
    val DetailsHistogramHeight = 48.dp
    val SheetMaxHeight = 520.dp
    val ProofMaxHeight = 224.dp
    val TileBadgeIcon = 12.dp
    val TileDevelop = 36.dp
    val FloatingToolbarClearance = 96.dp
    val FilmTileWidth = 68.dp
    val FilmTileImage = 60.dp
    val SwatchDot = 8.dp
    val SwatchLarge = 12.dp
    val HeroBadge = 88.dp
    val HeroBadgeIcon = 36.dp
    val DialogMaxWidth = 384.dp
    val GlassToolbarExit = 112.dp
    val GlassTopClearance = 72.dp
    val GlassBottomClearance = 88.dp
    val DragHandleWidth = 36.dp
    val DragHandleHeight = 4.dp
    val IconCheckSmall = 16.dp
    val GlassHeaderHeight = 44.dp
    val GlassSettingsTopOffset = 76.dp
    val GlassDropdownMinWidth = 176.dp

    /** The exposure scale shown at the viewfinder's edge while dragging for exposure. */
    val ExposureScaleWidth = 24.dp
    val ExposureScaleHeight = 160.dp
    val ScaleStroke = 2.dp
}

/** Optical glass geometry, blur, and tint-alpha tokens calibrated for dark-room photography. */
object SilvrGlass {
    val LiveBlur = 1.dp
    val StillBlur = 2.dp
    val SheetBlur = 4.dp
    val CornerFull = 48.dp
    val CornerPanel = 28.dp
    val CornerCardLarge = 24.dp
    val CornerCard = 16.dp
    val CornerChip = 12.dp
    val CornerSmall = 8.dp
    const val TintAlphaViewfinder = 0.68f
    const val TintAlphaPhoto = 0.72f
    const val TintAlphaPanel = 0.80f
    const val TintAlphaActive = 0.86f
    const val TintAlphaCrystalSheet = 0.50f
    const val TintAlphaGlassCard = 0.56f
    const val TintAlphaGlassChip = 0.06f
    const val TintAlphaGlassActive = 0.22f
    const val TintAlphaGlassPill = 0.10f
    const val SpecularRimAlpha = 0.16f
    const val HairlineAlpha = 0.14f
    const val ActiveRimAlpha = 0.34f
    const val DragHandleAlpha = 0.36f
    const val SheetScrimAlpha = 0.24f

    /** Crisp 1 dp blur over live TextureView camera viewfinder & video playback. */
    val LiveAppearance = GlassAppearance(blurRadius = LiveBlur).sizedFor(SilvrSize.ButtonHeightSmall)

    /** 2 dp blur over static photos, film picker, and roll grid. */
    val StillAppearance = GlassAppearance(blurRadius = StillBlur).sizedFor(SilvrSize.ButtonHeightSmall)

    /** Sized for 64 dp floating toolbars and 56 dp attached FABs over photos/grids. */
    val ToolbarAppearance = GlassAppearance(blurRadius = StillBlur).sizedFor(SilvrSize.TopBar)

    /** Sized for live video transport & floating panels. */
    val LivePanelAppearance = GlassAppearance(blurRadius = LiveBlur).sizedFor(SilvrSize.TopBar)

    /** Sized for floating darkroom editor panels over the neutral photo matte. */
    val PanelAppearance = GlassAppearance(blurRadius = StillBlur).sizedFor(SilvrSize.TopBar)

    /** Frosted liquid-glass appearance for floating Camera/Video controls over the live viewfinder. */
    val SheetAppearance = GlassAppearance(
        blurRadius = SheetBlur,
        strength = 24f,
        aberration = 5f,
    ).sizedFor(SilvrSize.TopBar)

    /** Optical liquid-glass card appearance for Settings sections. */
    val SettingsCardAppearance = GlassAppearance(
        blurRadius = StillBlur,
        strength = 22f,
        aberration = 4f,
    ).sizedFor(SilvrSize.TopBar)
}

/** The Material 3 Expressive corner scale on Silvr's 4 dp grid. */
object SilvrShape {
    val ExtraSmall = RoundedCornerShape(4.dp)
    val Small = RoundedCornerShape(8.dp)
    val Medium = RoundedCornerShape(12.dp)
    val Large = RoundedCornerShape(16.dp)
    val LargeIncreased = RoundedCornerShape(20.dp)
    val CardLarge = RoundedCornerShape(24.dp)
    val ExtraLarge = RoundedCornerShape(28.dp)
    val ExtraLargeIncreased = RoundedCornerShape(32.dp)
    val ExtraExtraLarge = RoundedCornerShape(48.dp)
    val SheetTop = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    val Full = CircleShape

    /** Segmented list groups: 2 dp apart, the group's outer corners rounded, the inner ones tight. */
    val ListOnly = RoundedCornerShape(20.dp)
    val ListFirst = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 4.dp, bottomEnd = 4.dp)
    val ListMiddle = RoundedCornerShape(4.dp)
    val ListLast = RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp, bottomStart = 20.dp, bottomEnd = 20.dp)
}

val SilvrMaterialShapes = Shapes(
    extraSmall = SilvrShape.ExtraSmall,
    small = SilvrShape.Small,
    medium = SilvrShape.Medium,
    large = SilvrShape.Large,
    largeIncreased = SilvrShape.LargeIncreased,
    extraLarge = SilvrShape.ExtraLarge,
    extraLargeIncreased = SilvrShape.ExtraLargeIncreased,
    extraExtraLarge = SilvrShape.ExtraExtraLarge,
)

/**
 * Google Sans Flex (SIL OFL 1.1) with optical sizing (`opsz` matching the style's point size),
 * weight (`wght`), and roundness (`ROND`, 0 to 100) for Apple HIG-grade optical legibility.
 */
private fun googleSansFlex(weight: FontWeight, opticalSize: Float = 16f, roundness: Float = 0f) = Font(
    R.font.google_sans_flex,
    weight = weight,
    variationSettings = FontVariation.Settings(
        FontVariation.weight(weight.weight),
        FontVariation.Setting("opsz", opticalSize.coerceIn(6f, 144f)),
        FontVariation.Setting("ROND", roundness),
    ),
)

/** The UI face (default body optical size). */
val GoogleSansFlex = FontFamily(
    googleSansFlex(FontWeight.Normal, opticalSize = 14f),
    googleSansFlex(FontWeight.Medium, opticalSize = 14f),
    googleSansFlex(FontWeight.SemiBold, opticalSize = 14f),
    googleSansFlex(FontWeight.Bold, opticalSize = 14f),
)

/** The same face fully rounded: display and headline sizes and the countdown numeral only. */
val GoogleSansFlexRounded = FontFamily(
    googleSansFlex(FontWeight.Normal, opticalSize = 36f, roundness = 100f),
    googleSansFlex(FontWeight.Medium, opticalSize = 28f, roundness = 100f),
    googleSansFlex(FontWeight.SemiBold, opticalSize = 48f, roundness = 100f),
)

private fun opticalStyle(weight: FontWeight, size: Int, line: Int, roundness: Float = 0f) = TextStyle(
    fontFamily = FontFamily(googleSansFlex(weight, opticalSize = size.toFloat(), roundness = roundness)),
    fontWeight = weight,
    fontSize = size.sp,
    lineHeight = line.sp,
)

/** The Material type scale in optically sized Google Sans Flex; rounded on display and headline sizes. */
val SilvrTypography = Typography(
    displayLarge = opticalStyle(FontWeight.Normal, 57, 64, roundness = 100f),
    displayMedium = opticalStyle(FontWeight.Normal, 45, 52, roundness = 100f),
    displaySmall = opticalStyle(FontWeight.Normal, 36, 44, roundness = 100f),
    headlineLarge = opticalStyle(FontWeight.Medium, 32, 40, roundness = 100f),
    headlineMedium = opticalStyle(FontWeight.Medium, 28, 36, roundness = 100f),
    headlineSmall = opticalStyle(FontWeight.Medium, 24, 32, roundness = 100f),
    titleLarge = opticalStyle(FontWeight.Medium, 22, 28),
    titleMedium = opticalStyle(FontWeight.SemiBold, 16, 24),
    titleSmall = opticalStyle(FontWeight.SemiBold, 14, 20),
    bodyLarge = opticalStyle(FontWeight.Normal, 16, 24),
    bodyMedium = opticalStyle(FontWeight.Normal, 14, 20),
    bodySmall = opticalStyle(FontWeight.Normal, 12, 16),
    labelLarge = opticalStyle(FontWeight.SemiBold, 14, 20),
    labelMedium = opticalStyle(FontWeight.SemiBold, 12, 16),
    labelSmall = opticalStyle(FontWeight.SemiBold, 11, 16),
)

/** Tight-leading label for up-to-two-line film card names on 76 dp carousel cards. */
val SilvrCardLabel = opticalStyle(FontWeight.SemiBold, 11, 13)

/** Tabular-numeral styles for live readouts (shutter, ISO, EV, timecode, storage, slider values). */
@Immutable
object SilvrTabularType {
    val hero = opticalStyle(FontWeight.SemiBold, 56, 60, roundness = 100f).copy(fontFeatureSettings = "tnum")
    val large = opticalStyle(FontWeight.Medium, 24, 28).copy(fontFeatureSettings = "tnum")
    val medium = opticalStyle(FontWeight.Medium, 15, 20).copy(fontFeatureSettings = "tnum")
    val small = opticalStyle(FontWeight.SemiBold, 13, 16).copy(fontFeatureSettings = "tnum")

    /** `bodySmall` with tabular numerals: a row's note, which may carry a changing number ("10 frames of 1/20 s"). */
    val note = SilvrTypography.bodySmall.copy(fontFeatureSettings = "tnum")
}

/** Timing tokens kept for screens not yet rebuilt; new work uses `MaterialTheme.motionScheme`. */
object Motion {
    const val FastMs = 150
    const val StandardMs = 220
    const val PulseMs = 600

    fun <T> fast() = tween<T>(durationMillis = FastMs)
    fun <T> standard() = tween<T>(durationMillis = StandardMs)
}

/** Phone haptics provider passed from Services. */
val LocalHaptics = staticCompositionLocalOf<Haptics?> { null }

/** Hoisted once in [SilvrTheme] so leaf composables never repeat Settings Binder IPCs. */
val LocalReducedMotion = compositionLocalOf<Boolean?> { null }

@Composable
private fun rememberSystemReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        runCatching { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
            .getOrDefault(false)
    }
}

/** Whether Android's system "Remove animations" setting is active. */
@Composable
fun rememberReducedMotion(): Boolean = LocalReducedMotion.current ?: rememberSystemReducedMotion()

// ---- Theme ---------------------------------------------------------------------------------------

private val LocalFilmTheme = compositionLocalOf { FilmPalette.Default }

/** Ambient locals used by Silvr's [Text] and [Glyph] helpers, bridged straight to Material 3. */
val LocalContentColor get() = androidx.compose.material3.LocalContentColor
val LocalTextStyle get() = androidx.compose.material3.LocalTextStyle

/** Current loaded film theme, dynamic surface overlay/shutter, and tabular typography accessors. */
object Silvr {
    val filmTheme: FilmTheme
        @Composable @ReadOnlyComposable get() = LocalFilmTheme.current

    /** Translucent floating chrome over the viewfinder or tiles: dynamic `surface` at 72%. */
    val overlay: Color
        @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)

    /** Camera shutter ring & disc: follows the dynamic theme's `onSurface` (user decision, 2026-12-01). */
    val shutter: Color
        @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.onSurface

    val tabular: SilvrTabularType get() = SilvrTabularType
}

@Composable
private fun animateSilvrColorScheme(target: ColorScheme, reducedMotion: Boolean): ColorScheme {
    val spec = if (reducedMotion) snap<Color>() else MotionScheme.expressive().defaultEffectsSpec<Color>()
    @Composable
    fun anim(color: Color, label: String): Color {
        val value by animateColorAsState(targetValue = color, animationSpec = spec, label = label)
        return value
    }
    val primary = anim(target.primary, "primary")
    val onPrimary = anim(target.onPrimary, "onPrimary")
    val primaryContainer = anim(target.primaryContainer, "primaryContainer")
    val onPrimaryContainer = anim(target.onPrimaryContainer, "onPrimaryContainer")
    val secondary = anim(target.secondary, "secondary")
    val onSecondary = anim(target.onSecondary, "onSecondary")
    val secondaryContainer = anim(target.secondaryContainer, "secondaryContainer")
    val onSecondaryContainer = anim(target.onSecondaryContainer, "onSecondaryContainer")
    val surface = anim(target.surface, "surface")
    val onSurface = anim(target.onSurface, "onSurface")
    val onSurfaceVariant = anim(target.onSurfaceVariant, "onSurfaceVariant")
    val surfaceLowest = anim(target.surfaceContainerLowest, "surfaceLowest")
    val surfaceLow = anim(target.surfaceContainerLow, "surfaceLow")
    val surfaceContainer = anim(target.surfaceContainer, "surfaceContainer")
    val surfaceHigh = anim(target.surfaceContainerHigh, "surfaceHigh")
    val surfaceHighest = anim(target.surfaceContainerHighest, "surfaceHighest")
    val outline = anim(target.outline, "outline")
    val outlineVariant = anim(target.outlineVariant, "outlineVariant")
    return target.copy(
        primary = primary,
        onPrimary = onPrimary,
        primaryContainer = primaryContainer,
        onPrimaryContainer = onPrimaryContainer,
        inversePrimary = primaryContainer,
        secondary = secondary,
        onSecondary = onSecondary,
        secondaryContainer = secondaryContainer,
        onSecondaryContainer = onSecondaryContainer,
        background = surface,
        onBackground = onSurface,
        surface = surface,
        onSurface = onSurface,
        surfaceVariant = surfaceContainer,
        onSurfaceVariant = onSurfaceVariant,
        surfaceTint = primary,
        inverseSurface = onSurface,
        inverseOnSurface = surface,
        surfaceBright = surfaceHighest,
        surfaceDim = surfaceLowest,
        surfaceContainerLowest = surfaceLowest,
        surfaceContainerLow = surfaceLow,
        surfaceContainer = surfaceContainer,
        surfaceContainerHigh = surfaceHigh,
        surfaceContainerHighest = surfaceHighest,
        outline = outline,
        outlineVariant = outlineVariant,
    )
}

/**
 * Installs Full Google Material 3 Expressive + MaterialGlass: `MaterialExpressiveTheme` with a
 * dynamic OKLab dark tonal palette derived from [filmTheme], smooth animated palette cross-fades
 * on stock switches, `MotionScheme.expressive()`, optically sized Google Sans Flex, hoisted
 * [LocalReducedMotion], thermal/accessibility-aware [LocalGlassConfig], and [LocalGlassHaptics].
 */
@Composable
fun SilvrTheme(
    filmTheme: FilmTheme = FilmPalette.Default,
    thermalQuality: Float = 1f,
    glassEffectMode: app.silvr.settings.GlassEffectMode = app.silvr.settings.GlassEffectMode.Full,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val haptics = LocalHaptics.current
    val reducedMotion = rememberSystemReducedMotion()
    val glassConfig = remember(thermalQuality, glassEffectMode, reducedMotion) {
        resolveGlassConfig(
            thermalQuality = thermalQuality,
            reduceTransparency = glassEffectMode == app.silvr.settings.GlassEffectMode.Reduced,
            reducedMotion = reducedMotion,
            reduceLiveSurfaceGlass = glassEffectMode == app.silvr.settings.GlassEffectMode.StillOnly,
        )
    }
    val glassHaptics = remember(haptics) {
        haptics?.let { h ->
            object : GlassHaptics {
                override fun tick() = h.tick()
                override fun selection() = h.selection()
                override fun confirm() = h.confirm()
                override fun longPress() = h.confirm()
            }
        }
    }
    val targetScheme = remember(filmTheme) { silvrColorScheme(filmTheme) }
    val colorScheme = animateSilvrColorScheme(targetScheme, reducedMotion)

    if (!view.isInEditMode) {
        SideEffect {
            val window = context.findActivity()?.window ?: return@SideEffect
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
            }
        }
    }
    MaterialExpressiveTheme(
        colorScheme = colorScheme,
        motionScheme = MotionScheme.expressive(),
        shapes = SilvrMaterialShapes,
        typography = SilvrTypography,
    ) {
        CompositionLocalProvider(
            LocalFilmTheme provides filmTheme,
            LocalReducedMotion provides reducedMotion,
            LocalGlassConfig provides glassConfig,
            LocalGlassHaptics provides glassHaptics,
            LocalContentColor provides colorScheme.onSurface,
            LocalTextStyle provides SilvrTypography.bodyMedium,
            content = content,
        )
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
