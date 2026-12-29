package app.silvr.glass

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for Silvr's 3-tier MaterialGlass runtime resolution, appearance scaling, and press physics. */
class GlassConfigAndAppearanceTest {

    @Test
    fun resolveGlassConfigSelectsTierAcrossApi29To37() {
        // API 29-30: always SmokedTinted (no RenderEffect or RuntimeShader)
        for (api in listOf(29, 30)) {
            val cfg = resolveGlassConfig(sdkInt = api, thermalQuality = 1f)
            assertEquals("API $api must use SmokedTinted", GlassRenderTier.SmokedTinted, cfg.tier)
            assertEquals(0f, cfg.blurScale, 0f)
        }

        // API 31-32: FrostedBlur when cool, dropping to SmokedTinted when warm
        for (api in listOf(31, 32)) {
            val cool = resolveGlassConfig(sdkInt = api, thermalQuality = 1f)
            assertEquals("API $api cool must use FrostedBlur", GlassRenderTier.FrostedBlur, cool.tier)
            assertEquals(1f, cool.blurScale, 0f)

            val warm = resolveGlassConfig(sdkInt = api, thermalQuality = 0.85f)
            assertEquals("API $api warm drops blur to SmokedTinted", GlassRenderTier.SmokedTinted, warm.tier)
            assertEquals(0f, warm.blurScale, 0f)
        }

        // API 33+: LiquidShader with full blur when cool, sharp refraction (blurScale=0) when warm,
        // and SmokedTinted under severe thermal throttling (< 0.75f).
        for (api in listOf(33, 34, 36, 37)) {
            val cool = resolveGlassConfig(sdkInt = api, thermalQuality = 1f)
            assertEquals("API $api cool must use LiquidShader", GlassRenderTier.LiquidShader, cool.tier)
            assertEquals(1f, cool.blurScale, 0f)
            assertFalse(cool.reduceTransparency)

            val warm = resolveGlassConfig(sdkInt = api, thermalQuality = 0.80f)
            assertEquals("API $api warm keeps LiquidShader without blur pass", GlassRenderTier.LiquidShader, warm.tier)
            assertEquals(0f, warm.blurScale, 0f)

            val hot = resolveGlassConfig(sdkInt = api, thermalQuality = 0.70f)
            assertEquals("API $api hot must drop to SmokedTinted", GlassRenderTier.SmokedTinted, hot.tier)
            assertEquals(0f, hot.blurScale, 0f)
        }
    }

    @Test
    fun reduceTransparencyAndReducedMotionOverrideAllApiLevels() {
        val reduced = resolveGlassConfig(
            sdkInt = 36,
            thermalQuality = 1f,
            reduceTransparency = true,
            reducedMotion = true,
        )
        assertEquals(GlassRenderTier.SmokedTinted, reduced.tier)
        assertEquals(0f, reduced.blurScale, 0f)
        assertTrue(reduced.reduceTransparency)
        assertTrue(reduced.reducedMotion)
    }

    @Test
    fun liveSurfaceGlassConfigDropsBackdropCaptureWhilePreservingAccessibility() {
        val liquid = resolveGlassConfig(sdkInt = 36, thermalQuality = 1f, reducedMotion = true)
        assertEquals(GlassRenderTier.LiquidShader, liquid.tier)
        assertEquals(1f, liquid.blurScale, 0f)

        val live = liveSurfaceGlassConfig(liquid)
        assertEquals(GlassRenderTier.SmokedTinted, live.tier)
        assertEquals(0f, live.blurScale, 0f)
        assertTrue(live.reducedMotion)
        assertFalse(live.reduceTransparency)

        val reduced = liveSurfaceGlassConfig(resolveGlassConfig(sdkInt = 36, reduceTransparency = true))
        assertEquals(GlassRenderTier.SmokedTinted, reduced.tier)
        assertTrue(reduced.reduceTransparency)
    }

    @Test
    fun glassAppearanceSizedForMatchesAnchorsClampsAndInterpolates() {
        val base = GlassAppearance(blurRadius = 1.dp)

        // Clamped below 32 dp anchor
        val tiny = base.sizedFor(20.dp)
        assertEquals(6.dp, tiny.bevelWidth)
        assertEquals(2.5.dp, tiny.extrusion)
        assertEquals(1.dp, tiny.blurRadius)

        // Exact anchors: 32, 40, 56, 96 dp
        val small = base.sizedFor(40.dp)
        assertEquals(8.dp, small.bevelWidth)
        assertEquals(3.dp, small.extrusion)

        val medium = base.sizedFor(56.dp)
        assertEquals(12.dp, medium.bevelWidth)
        assertEquals(4.dp, medium.extrusion)

        val large = base.sizedFor(96.dp)
        assertEquals(20.dp, large.bevelWidth)
        assertEquals(6.dp, large.extrusion)

        // Midpoint between 40 dp (bevel 8, ext 3) and 56 dp (bevel 12, ext 4) -> 48 dp = bevel 10, ext 3.5
        val mid = base.sizedFor(48.dp)
        assertEquals(10f, mid.bevelWidth.value, 0.01f)
        assertEquals(3.5f, mid.extrusion.value, 0.01f)

        // Extrapolates smoothly above 96 dp (136 dp -> +1 full 40 dp span => bevel 28, ext 8)
        val xl = base.sizedFor(136.dp)
        assertEquals(28f, xl.bevelWidth.value, 0.01f)
        assertEquals(8f, xl.extrusion.value, 0.01f)
    }

    @Test
    fun pressShapeScaleAndCornersStepMonotonically() {
        assertEquals(1f, PressShape.scale(0f), 1e-5f)
        assertEquals(1f, PressShape.scale(-0.2f), 1e-5f)
        assertEquals(PressShape.Scale, PressShape.scale(1f), 1e-5f)

        val heights = listOf(32.dp, 40.dp, 56.dp, 96.dp, 136.dp)
        val corners = heights.map { PressShape.corner(it).value }
        for (i in 1 until corners.size) {
            assertTrue("Pressed corner must grow monotonically with height", corners[i] >= corners[i - 1])
        }
    }

    @Test
    fun pressTradeConservesTotalWidthWhenActorAndReactorMatch() {
        // When piece 0 presses fully and reactor shove catches up (shove = press), total span change is 0.
        val trade = pressTrade(
            press = floatArrayOf(1f, 0f),
            shove = floatArrayOf(1f, 0f),
            growth = floatArrayOf(12f, 8f),
        )
        assertEquals(12f, trade.sizes[0], 1e-4f)
        assertEquals(-12f, trade.sizes[1], 1e-4f)
        assertEquals(0f, trade.gaps[0], 1e-4f)
        assertEquals(0f, trade.sizes.sum() + trade.gaps.sum(), 1e-4f)
    }
}
