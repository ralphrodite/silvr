/*
 * Adapted from MaterialGlass (https://github.com/Rahkeen/MaterialGlass)
 * Copyright (c) 2026 Rikin Marfatia — MIT License (see LICENSE-MaterialGlass-MIT.txt)
 * Adapted for Silvr with API 29-37 3-tier rendering, thermal scaling, and accessibility fallbacks.
 */
package app.silvr.glass

import android.os.Build
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Runtime rendering tier for [GlassScope]:
 * - [LiquidShader]: API 33+ AGSL `RuntimeShader` smooth-union SDF refraction + optional blur.
 * - [FrostedBlur]: API 31-32 `RenderEffect.createBlurEffect` clipped rounded glass + specular rim.
 * - [SmokedTinted]: API 29-30, Reduce Transparency, or severe thermal throttling — zero offscreen
 *   backdrop capture, high-contrast smoked surface with specular hairline rim.
 */
enum class GlassRenderTier {
    LiquidShader,
    FrostedBlur,
    SmokedTinted,
}

/**
 * Runtime optical & motion configuration provided to every [GlassScope] and glass component.
 *
 * @property tier Active glass rendering tier for this device, thermal headroom, and user preference.
 * @property blurScale Multiplies each surface's `blurRadius` (`1f` normal, `0f` when warm to save
 *   the GPU blur pass while keeping sharp AGSL bevel refraction).
 * @property reducedMotion Disables bouncy spring overshoot, travel-merge goo, and press-scale jump.
 * @property reduceTransparency User or system request for higher-opacity non-refracting chrome.
 */
@Immutable
data class GlassConfig(
    val tier: GlassRenderTier = GlassRenderTier.SmokedTinted,
    val blurScale: Float = 1f,
    val reducedMotion: Boolean = false,
    val reduceTransparency: Boolean = false,
)

/**
 * Resolves the appropriate [GlassConfig] for [sdkInt], Silvr's thermal [thermalQuality]
 * (`Services.quality`, `0.65f..1f`), and accessibility flags. Pure so it can be unit-tested on JVM.
 */
fun resolveGlassConfig(
    sdkInt: Int = Build.VERSION.SDK_INT,
    thermalQuality: Float = 1f,
    reduceTransparency: Boolean = false,
    reducedMotion: Boolean = false,
): GlassConfig {
    if (reduceTransparency || thermalQuality < 0.75f || sdkInt < Build.VERSION_CODES.S) {
        return GlassConfig(
            tier = GlassRenderTier.SmokedTinted,
            blurScale = 0f,
            reducedMotion = reducedMotion,
            reduceTransparency = reduceTransparency,
        )
    }
    if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
        val blurScale = if (thermalQuality < 0.9f) 0f else 1f
        return GlassConfig(
            tier = GlassRenderTier.LiquidShader,
            blurScale = blurScale,
            reducedMotion = reducedMotion,
            reduceTransparency = false,
        )
    }
    // API 31-32: FrostedBlur when cool, dropping cleanly to zero-backdrop SmokedTinted when warm.
    return if (thermalQuality < 0.9f) {
        GlassConfig(
            tier = GlassRenderTier.SmokedTinted,
            blurScale = 0f,
            reducedMotion = reducedMotion,
            reduceTransparency = false,
        )
    } else {
        GlassConfig(
            tier = GlassRenderTier.FrostedBlur,
            blurScale = 1f,
            reducedMotion = reducedMotion,
            reduceTransparency = false,
        )
    }
}

/**
 * Returns a zero-backdrop [GlassConfig] for screens hosting a live 30–60 fps camera or video
 * `TextureView`. Skips per-frame offscreen `GraphicsLayer` capture and AGSL blur/refraction
 * passes over the continuously invalidating live surface while preserving smoked translucent
 * styling, specular hairline rims, press squish physics, and accessibility flags.
 */
fun liveSurfaceGlassConfig(base: GlassConfig): GlassConfig =
    base.copy(tier = GlassRenderTier.SmokedTinted, blurScale = 0f)

/** Ambient glass configuration supplied by `SilvrTheme` / `MainActivity`. */
val LocalGlassConfig = compositionLocalOf { resolveGlassConfig() }

/**
 * Ambient [GlassScope] installed by [GlassScope]. Allows shared Silvr kit components to opt into
 * live glass automatically when placed inside a [GlassScope], while still rendering cleanly in
 * standalone previews or non-glass screens.
 */
val LocalGlassScope = staticCompositionLocalOf<GlassScope?> { null }

/** Decoupled tactile feedback hook wired to Silvr's [app.silvr.ui.Haptics] in `SilvrTheme`. */
interface GlassHaptics {
    fun tick()
    fun selection()
    fun confirm()
    fun longPress()
}

val LocalGlassHaptics = staticCompositionLocalOf<GlassHaptics?> { null }

