package app.silvr

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MainActivityTransitionTest {

    @Test
    fun thumbTransformOriginDefaultsToBottomRightLastShotCorner() {
        val fallback = thumbTransformOrigin(thumbRect = null, rootSize = IntSize(1220, 2712))
        assertTrue("fallback X should sit on right side of deck, got ${fallback.pivotFractionX}", fallback.pivotFractionX > 0.75f)
        assertTrue("fallback Y should sit near bottom deck, got ${fallback.pivotFractionY}", fallback.pivotFractionY > 0.8f)

        val zeroRoot = thumbTransformOrigin(thumbRect = Rect(908f, 2238f, 1116f, 2446f), rootSize = IntSize.Zero)
        assertEquals(fallback, zeroRoot)
    }

    @Test
    fun thumbTransformOriginComputesNormalizedCenterFromLiveLastShotBounds() {
        val origin = thumbTransformOrigin(
            thumbRect = Rect(left = 908f, top = 2238f, right = 1116f, bottom = 2446f),
            rootSize = IntSize(width = 1220, height = 2712),
        )
        assertEquals(1012f / 1220f, origin.pivotFractionX, 1e-4f)
        assertEquals(2342f / 2712f, origin.pivotFractionY, 1e-4f)
    }
}
