/*
 * Adapted from MaterialGlass (https://github.com/Rahkeen/MaterialGlass)
 * Copyright (c) 2026 Rikin Marfatia — MIT License (see LICENSE-MaterialGlass-MIT.txt)
 * Modified for Silvr: 3-tier GlassRenderTier (API 33+ AGSL, API 31-32 RenderEffect blur,
 * API 29-30 / Reduce Transparency / Thermal SmokedTinted), isolated @RequiresApi helper objects
 * for clean ART verification on API 29-32, empty-scope VRAM release, and zero-alloc draw loops.
 */
package app.silvr.glass

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RenderEffect as ComposeRenderEffect
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.LayoutAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import kotlin.math.ceil
import kotlin.math.floor

internal data class GlassBounds(
    val center: Offset,
    val halfSize: Size,
    val cornerRadii: GlassCornerRadii,
    val tint: Color = Color.Transparent,
    val mergeRadius: Float = 0f,
)

internal data class GlassScopeElement(
    val scope: GlassScopeImpl,
    val appearance: GlassAppearance,
    val config: GlassConfig,
) : ModifierNodeElement<GlassScopeNode>() {
    override fun create() = GlassScopeNode(scope, appearance, config)

    override fun update(node: GlassScopeNode) = node.update(scope, appearance, config)

    override fun InspectorInfo.inspectableProperties() {
        name = "glassScope"
        properties["tier"] = config.tier
    }
}

internal class GlassScopeNode(
    private var scope: GlassScopeImpl,
    private var appearance: GlassAppearance,
    private var config: GlassConfig,
) : Modifier.Node(),
    DrawModifierNode,
    LayoutAwareModifierNode,
    CompositionLocalConsumerModifierNode {

    private var coordinates: LayoutCoordinates? = null
    private var backdrop: GlassBackdrop? = null
    private val shaderRenderers = mutableMapOf<Any, GlassTierRenderer>()
    private val blurSurfaces = mutableMapOf<Any, GlassBackdrop.Surface>()

    // Reusable scratch collections & cached draw objects for zero-churn 60fps viewfinder draws.
    private val groupedScratch = LinkedHashMap<Any, MutableList<GlassMember>>()
    private val activeGroupKeysScratch = HashSet<Any>()
    private val listPoolScratch = ArrayDeque<MutableList<GlassMember>>()
    private val batchesScratch = mutableListOf<GlassBatch>()
    private val liveKeysScratch = HashSet<Any>()
    private val shapePathScratch = Path()
    private var cachedStrokePx = Float.NaN
    private var cachedHairline = Stroke(width = 1f)
    private val cachedBlurEffects = mutableMapOf<Float, ComposeRenderEffect>()

    override fun onAttach() {
        scope.root = this
    }

    override fun onDetach() {
        if (scope.root === this) scope.root = null
        coordinates = null
        releaseBackdropResources()
    }

    private fun releaseShaderRenderers() {
        if (shaderRenderers.isEmpty()) return
        shaderRenderers.values.forEach { it.release() }
        shaderRenderers.clear()
    }

    private fun releaseBlurSurfaces() {
        if (blurSurfaces.isEmpty()) return
        blurSurfaces.values.forEach { it.release() }
        blurSurfaces.clear()
    }

    private fun releaseBackdropResources() {
        releaseShaderRenderers()
        releaseBlurSurfaces()
        backdrop?.release()
        backdrop = null
        cachedBlurEffects.clear()
    }

    fun update(scope: GlassScopeImpl, appearance: GlassAppearance, config: GlassConfig) {
        if (scope !== this.scope) {
            if (this.scope.root === this) this.scope.root = null
            this.scope = scope
            scope.root = this
        }
        val prevTier = this.config.tier
        this.appearance = appearance
        this.config = config
        if (prevTier != config.tier && config.tier == GlassRenderTier.SmokedTinted) {
            releaseBackdropResources()
        }
        invalidateDraw()
    }

    override fun onPlaced(coordinates: LayoutCoordinates) {
        this.coordinates = coordinates
    }

    private fun DrawScope.hairlineStroke(): Stroke {
        val px = 0.5.dp.toPx()
        if (px != cachedStrokePx) {
            cachedStrokePx = px
            cachedHairline = Stroke(width = px)
        }
        return cachedHairline
    }

    override fun ContentDrawScope.draw() {
        val activeElements = scope.elements
        if (activeElements.isEmpty()) {
            // Release full-screen backdrop & batch GraphicsLayers whenever no glass is visible
            // (e.g. Viewer chrome hidden during clip playback, or RawFiles exiting select mode).
            if (backdrop != null || shaderRenderers.isNotEmpty() || blurSurfaces.isNotEmpty()) {
                releaseBackdropResources()
            }
            drawContent()
            return
        }

        val effectiveTier = when {
            config.tier == GlassRenderTier.LiquidShader && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                GlassRenderTier.LiquidShader
            config.tier != GlassRenderTier.SmokedTinted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                GlassRenderTier.FrostedBlur
            else -> GlassRenderTier.SmokedTinted
        }

        val root = coordinates?.takeIf { it.isAttached }
        if (effectiveTier == GlassRenderTier.SmokedTinted || root == null) {
            drawContent()
            if (root == null) return
            buildBatches(root)
            drawSmokedBatches()
            return
        }

        val activeBackdrop = backdrop
            ?: createGlassBackdrop(currentValueOf(LocalGraphicsContext)).also { backdrop = it }
        with(activeBackdrop) { drawScopeContent() }

        buildBatches(root)
        val scopeBounds = IntRect(0, 0, ceil(size.width).toInt(), ceil(size.height).toInt())

        if (effectiveTier == GlassRenderTier.LiquidShader && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            releaseBlurSurfaces()
            drawLiquidShaderBatches(activeBackdrop, scopeBounds)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            releaseShaderRenderers()
            drawFrostedBlurBatches(activeBackdrop, scopeBounds)
        } else {
            drawSmokedBatches()
        }
    }

    private fun DrawScope.drawLiquidShaderBatches(
        activeBackdrop: GlassBackdrop,
        scopeBounds: IntRect,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        liveKeysScratch.clear()
        for (bIndex in batchesScratch.indices) {
            val batch = batchesScratch[bIndex]
            liveKeysScratch.add(batch.key)
            val renderer = shaderRenderers.getOrPut(batch.key) {
                GlassApi33.createRenderer(activeBackdrop.createSurface())
            }
            val batchAppearance = batch.members[0].node.appearance ?: appearance
            with(renderer) { draw(batch, batchAppearance, config.blurScale, scopeBounds) }
            drawBatchContents(batch)
        }
        if (shaderRenderers.size > liveKeysScratch.size) {
            val iter = shaderRenderers.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.key !in liveKeysScratch) {
                    entry.value.release()
                    iter.remove()
                }
            }
        }
    }

    private fun DrawScope.drawFrostedBlurBatches(
        activeBackdrop: GlassBackdrop,
        scopeBounds: IntRect,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        liveKeysScratch.clear()
        val hairline = hairlineStroke()
        for (bIndex in batchesScratch.indices) {
            val batch = batchesScratch[bIndex]
            val batchAppearance = batch.members[0].node.appearance ?: appearance
            val blurPx = (batchAppearance.blurRadius.toPx() * config.blurScale).coerceAtLeast(1f)
            val blurEffect = cachedBlurEffects.getOrPut(blurPx) { GlassApi31.createBlur(blurPx) }
            for (mIndex in batch.members.indices) {
                val member = batch.members[mIndex]
                val b = member.bounds
                if (b.halfSize.width <= 0.5f || b.halfSize.height <= 0.5f) continue
                liveKeysScratch.add(member.node)
                val surface = blurSurfaces.getOrPut(member.node) { activeBackdrop.createSurface() }
                val reach = blurPx * 2f
                val left = floor(b.center.x - b.halfSize.width - reach).toInt().coerceAtLeast(scopeBounds.left)
                val top = floor(b.center.y - b.halfSize.height - reach).toInt().coerceAtLeast(scopeBounds.top)
                val right = ceil(b.center.x + b.halfSize.width + reach).toInt().coerceAtMost(scopeBounds.right)
                val bottom = ceil(b.center.y + b.halfSize.height + reach).toInt().coerceAtMost(scopeBounds.bottom)
                val clipBounds = IntRect(left, top, right, bottom)
                if (!clipBounds.isEmpty) {
                    populateShapePath(b)
                    clipPath(shapePathScratch) {
                        GlassApi31.drawBlurred(this, surface, clipBounds, blurEffect)
                        if (b.tint.alpha > 0.005f) {
                            drawPath(shapePathScratch, color = b.tint)
                        }
                    }
                    drawPath(shapePathScratch, color = Color.White.copy(alpha = 0.16f), style = hairline)
                }
            }
            drawBatchContents(batch)
        }
        if (blurSurfaces.size > liveKeysScratch.size) {
            val iter = blurSurfaces.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.key !in liveKeysScratch) {
                    entry.value.release()
                    iter.remove()
                }
            }
        }
    }

    private fun DrawScope.drawSmokedBatches() {
        val hairline = hairlineStroke()
        val highOpacity = config.reduceTransparency
        for (bIndex in batchesScratch.indices) {
            val batch = batchesScratch[bIndex]
            for (mIndex in batch.members.indices) {
                val b = batch.members[mIndex].bounds
                if (b.halfSize.width <= 0.5f || b.halfSize.height <= 0.5f) continue
                populateShapePath(b)
                val boostedAlpha = when {
                    b.tint.alpha <= 0.01f -> 0.18f
                    highOpacity -> (b.tint.alpha + 0.22f).coerceIn(0.88f, 0.96f)
                    else -> (b.tint.alpha + 0.14f).coerceIn(0.82f, 0.92f)
                }
                drawPath(shapePathScratch, color = b.tint.copy(alpha = boostedAlpha))
                val rimAlpha = if (highOpacity) 0.24f else 0.16f
                drawPath(shapePathScratch, color = Color.White.copy(alpha = rimAlpha), style = hairline)
            }
            drawBatchContents(batch)
        }
    }

    private fun DrawScope.drawBatchContents(batch: GlassBatch) {
        for (i in batch.members.indices) {
            val member = batch.members[i]
            val content = member.node.contentLayer ?: continue
            content.alpha = member.shrink.coerceIn(0f, 1f)
            translate(member.topLeft.x, member.topLeft.y) {
                scale(member.shrink, pivot = Offset.Zero) { drawLayer(content) }
            }
        }
    }

    private fun populateShapePath(b: GlassBounds) {
        val maxR = minOf(b.halfSize.width, b.halfSize.height).coerceAtLeast(0f)
        val tl = b.cornerRadii.topLeft.coerceIn(0f, maxR)
        val tr = b.cornerRadii.topRight.coerceIn(0f, maxR)
        val br = b.cornerRadii.bottomRight.coerceIn(0f, maxR)
        val bl = b.cornerRadii.bottomLeft.coerceIn(0f, maxR)
        shapePathScratch.reset()
        shapePathScratch.addRoundRect(
            RoundRect(
                left = b.center.x - b.halfSize.width,
                top = b.center.y - b.halfSize.height,
                right = b.center.x + b.halfSize.width,
                bottom = b.center.y + b.halfSize.height,
                topLeftCornerRadius = CornerRadius(tl, tl),
                topRightCornerRadius = CornerRadius(tr, tr),
                bottomRightCornerRadius = CornerRadius(br, br),
                bottomLeftCornerRadius = CornerRadius(bl, bl),
            ),
        )
    }

    private fun DrawScope.buildBatches(root: LayoutCoordinates) {
        // Recycle existing member lists back into the pool instead of allocating per frame.
        for (list in groupedScratch.values) {
            list.clear()
            listPoolScratch.addLast(list)
        }
        groupedScratch.clear()
        activeGroupKeysScratch.clear()
        batchesScratch.clear()
        val elements = scope.elements
        for (i in elements.indices) {
            val node = elements[i]
            val member = node.memberIn(root, this) ?: continue
            val key: Any = node.group ?: node
            val bucket = groupedScratch.getOrPut(key) {
                listPoolScratch.removeLastOrNull() ?: ArrayList(4)
            }
            bucket.add(member)
        }
        for ((key, members) in groupedScratch) {
            val mergeRadius = (key as? GlassGroup)?.mergeRadius ?: 0.dp
            if (members.size <= MAX_GLASS_SHAPES) {
                batchesScratch.add(GlassBatch(key, mergeRadius, members))
            } else {
                batchesScratch.add(GlassBatch(key, mergeRadius, members.subList(0, MAX_GLASS_SHAPES)))
                for (j in MAX_GLASS_SHAPES until members.size) {
                    val overflow = members[j]
                    batchesScratch.add(GlassBatch(overflow.node, 0.dp, listOf(overflow)))
                }
            }
        }
    }
}

internal interface GlassTierRenderer {
    fun DrawScope.draw(batch: GlassBatch, appearance: GlassAppearance, blurScale: Float, scopeBounds: IntRect)
    fun release()
}

internal class GlassMember(
    val node: GlassElementNode,
    val topLeft: Offset,
    val shrink: Float,
    val bounds: GlassBounds,
)

internal class GlassBatch(
    val key: Any,
    val mergeRadius: Dp,
    val members: List<GlassMember>,
)

private fun GlassElementNode.memberIn(root: LayoutCoordinates, density: Density): GlassMember? {
    val coords = coordinates?.takeIf { it.isAttached } ?: return null
    val topLeft = root.localPositionOf(coords, Offset.Zero)
    val width = coords.size.width.toFloat()
    val height = coords.size.height.toFloat()
    if (width <= 0f || height <= 0f) return null
    val center = topLeft + Offset(width / 2f, height / 2f)
    val shrink = glassShrink(root, center)
    if (shrink.scale <= 0.001f) return null
    val glassScale = (scale * shrink.scale).coerceAtLeast(0f)
    if (glassScale <= 0.001f) return null
    val radii = corners.resolve(currentValueOf(LocalLayoutDirection)) { with(density) { it.toPx() } }
    return GlassMember(
        node = this,
        topLeft = shrink.apply(topLeft),
        shrink = shrink.scale,
        bounds = GlassBounds(
            center = shrink.apply(center),
            halfSize = Size(width / 2f * glassScale, height / 2f * glassScale),
            cornerRadii = radii * glassScale,
            tint = tint,
            mergeRadius = with(density) { mergeRadius.toPx() },
        ),
    )
}

/** Isolated API 31+ helper so ART never resolves `RenderEffect` while verifying `GlassScopeNode` on API 29-30. */
@RequiresApi(Build.VERSION_CODES.S)
private object GlassApi31 {
    fun createBlur(blurPx: Float): ComposeRenderEffect =
        glassBlurRenderEffect(blurPx).asComposeRenderEffect()

    fun drawBlurred(
        drawScope: DrawScope,
        surface: GlassBackdrop.Surface,
        bounds: IntRect,
        effect: ComposeRenderEffect,
    ) {
        with(surface) {
            drawScope.draw(bounds, effect)
        }
    }
}

/** Isolated API 33+ helper so ART never resolves `RuntimeShader` while verifying `GlassScopeNode` on API 29-32. */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private object GlassApi33 {
    fun createRenderer(surface: GlassBackdrop.Surface): GlassTierRenderer =
        GlassShaderBatchRenderer(surface)
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class GlassShaderBatchRenderer(private val surface: GlassBackdrop.Surface) : GlassTierRenderer {
    private val shader = RuntimeShader(GlassShaderSource)
    private val buffers = GlassUniformBuffers()
    private var cachedAppearance: GlassAppearance? = null
    private var cachedDensity = Float.NaN
    private var cachedBlurRadiusPx = Float.NaN
    private var cachedBlurEffect: RenderEffect? = null
    private var cachedComposeEffect: ComposeRenderEffect? = null

    override fun DrawScope.draw(
        batch: GlassBatch,
        appearance: GlassAppearance,
        blurScale: Float,
        scopeBounds: IntRect,
    ) {
        val members = batch.members
        if (members.isEmpty()) return
        val groupMergePx = batch.mergeRadius.toPx()
        var maxMerge = groupMergePx
        var minL = Float.POSITIVE_INFINITY
        var minT = Float.POSITIVE_INFINITY
        var maxR = Float.NEGATIVE_INFINITY
        var maxB = Float.NEGATIVE_INFINITY
        val count = minOf(members.size, MAX_GLASS_SHAPES)
        for (i in 0 until count) {
            val b = members[i].bounds
            if (b.mergeRadius > maxMerge) maxMerge = b.mergeRadius
            val l = b.center.x - b.halfSize.width
            val t = b.center.y - b.halfSize.height
            val r = b.center.x + b.halfSize.width
            val bo = b.center.y + b.halfSize.height
            if (l < minL) minL = l
            if (t < minT) minT = t
            if (r > maxR) maxR = r
            if (bo > maxB) maxB = bo
        }
        val blurRadiusPx = (appearance.blurRadius.toPx() * blurScale).coerceAtLeast(0f)
        val reach = glassSampleReach(appearance, maxMerge, blurRadiusPx)
        val left = floor(minL - reach).toInt().coerceAtLeast(scopeBounds.left)
        val top = floor(minT - reach).toInt().coerceAtLeast(scopeBounds.top)
        val right = ceil(maxR + reach).toInt().coerceAtMost(scopeBounds.right)
        val bottom = ceil(maxB + reach).toInt().coerceAtMost(scopeBounds.bottom)
        val bounds = IntRect(left, top, right, bottom)
        if (bounds.isEmpty) return

        val appearanceChanged = appearance != cachedAppearance || density != cachedDensity
        if (appearanceChanged) {
            shader.setGlassAppearanceUniforms(this, appearance)
            cachedAppearance = appearance
            cachedDensity = density
        }
        val geometryChanged = buffers.update(
            members = members,
            groupMergePx = groupMergePx,
            origin = Offset(bounds.left.toFloat(), bounds.top.toFloat()),
        )
        if (geometryChanged) {
            shader.uploadGlassGeometryUniforms(buffers)
        }
        val blurChanged = blurRadiusPx != cachedBlurRadiusPx
        if (blurChanged) {
            cachedBlurRadiusPx = blurRadiusPx
            cachedBlurEffect = if (blurRadiusPx > 0f) glassBlurRenderEffect(blurRadiusPx) else null
        }
        val effect = if (cachedComposeEffect != null && !appearanceChanged && !geometryChanged && !blurChanged) {
            cachedComposeEffect!!
        } else {
            glassShaderRenderEffect(shader, cachedBlurEffect).asComposeRenderEffect().also {
                cachedComposeEffect = it
            }
        }
        with(surface) { draw(bounds, effect) }
    }

    override fun release() {
        cachedComposeEffect = null
        cachedBlurEffect = null
        surface.release()
    }
}
