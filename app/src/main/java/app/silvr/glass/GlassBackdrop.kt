/*
 * Adapted from MaterialGlass (https://github.com/Rahkeen/MaterialGlass)
 * Copyright (c) 2026 Rikin Marfatia — MIT License (see LICENSE-MaterialGlass-MIT.txt)
 * Modified for Silvr: API 31+ guarded RenderEffect surface for minSdk 29 safety.
 */
package app.silvr.glass

import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.RenderEffect as ComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.unit.IntRect

internal interface GlassBackdrop {
    fun ContentDrawScope.drawScopeContent()

    fun createSurface(): Surface

    fun release()

    interface Surface {
        @RequiresApi(Build.VERSION_CODES.S)
        fun DrawScope.draw(bounds: IntRect, effect: ComposeRenderEffect)

        fun release()
    }
}

internal fun createGlassBackdrop(graphicsContext: GraphicsContext): GlassBackdrop =
    CapturedGlassBackdrop(graphicsContext)

private class CapturedGlassBackdrop(
    private val graphicsContext: GraphicsContext,
) : GlassBackdrop {
    private val contentLayer = graphicsContext.createGraphicsLayer()

    override fun ContentDrawScope.drawScopeContent() {
        contentLayer.record { this@drawScopeContent.drawContent() }
        drawLayer(contentLayer)
    }

    override fun createSurface(): GlassBackdrop.Surface = object : GlassBackdrop.Surface {
        private val layer = graphicsContext.createGraphicsLayer()

        @RequiresApi(Build.VERSION_CODES.S)
        override fun DrawScope.draw(bounds: IntRect, effect: ComposeRenderEffect) {
            val left = bounds.left.toFloat()
            val top = bounds.top.toFloat()
            layer.record(size = bounds.size) {
                translate(-left, -top) { drawLayer(contentLayer) }
            }
            if (layer.renderEffect !== effect) {
                layer.renderEffect = effect
            }
            translate(left, top) { drawLayer(layer) }
        }

        override fun release() = graphicsContext.releaseGraphicsLayer(layer)
    }

    override fun release() = graphicsContext.releaseGraphicsLayer(contentLayer)
}
