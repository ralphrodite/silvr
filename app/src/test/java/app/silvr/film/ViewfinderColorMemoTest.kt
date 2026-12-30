package app.silvr.film

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ViewfinderColorMemoTest {

    private val rgbFromCamera = floatArrayOf(
        1.15f, -0.10f, -0.05f,
        -0.08f, 1.12f, -0.04f,
        0.02f, -0.14f, 1.12f,
    )

    private val ccmA = floatArrayOf(
        1.05f, -0.03f, -0.02f,
        -0.02f, 1.04f, -0.02f,
        0.01f, -0.05f, 1.04f,
    )

    private val ccmB = floatArrayOf(
        1.10f, -0.06f, -0.04f,
        -0.03f, 1.07f, -0.04f,
        0.02f, -0.06f, 1.04f,
    )

    @Test
    fun stationaryFramesHitMemoWithZeroCastRecomputes() {
        val memo = ViewfinderColorMemo(neutralEpsilon = 0.004f)
        var castCalls = 0
        val cast = LabWhiteBalance.castMatrix(LabWhiteBalance.Cast(5000f, 3400f))

        ccmA.copyInto(memo.ccmScratch)
        floatArrayOf(0.55f, 1.0f, 0.72f).copyInto(memo.neutralScratch)
        val first = memo.update(rgbFromCamera, hasNeutral = true) { castCalls++; cast }
        assertNotNull(first)
        assertEquals(1, castCalls)

        // Exact repeat -> cache hit (returns null, zero cast calls).
        val repeat = memo.update(rgbFromCamera, hasNeutral = true) { castCalls++; cast }
        assertNull(repeat)
        assertEquals(1, castCalls)

        // Sub-epsilon neutral jitter -> still cache hit.
        floatArrayOf(0.552f, 1.0f, 0.719f).copyInto(memo.neutralScratch)
        val subEps = memo.update(rgbFromCamera, hasNeutral = true) { castCalls++; cast }
        assertNull(subEps)
        assertEquals(1, castCalls)

        // CCM change alone -> recomputes correction reusing cached cast without calling computeCast.
        ccmB.copyInto(memo.ccmScratch)
        val ccmChanged = memo.update(rgbFromCamera, hasNeutral = true) { castCalls++; cast }
        assertNotNull(ccmChanged)
        assertEquals(1, castCalls)

        // Neutral moves beyond epsilon -> recomputes cast + correction.
        floatArrayOf(0.58f, 1.0f, 0.72f).copyInto(memo.neutralScratch)
        val neutralMoved = memo.update(rgbFromCamera, hasNeutral = true) { castCalls++; cast }
        assertNotNull(neutralMoved)
        assertEquals(2, castCalls)

        // Reset invalidates both CCM and neutral so identical inputs recompute.
        memo.reset()
        val afterReset = memo.update(rgbFromCamera, hasNeutral = true) { castCalls++; cast }
        assertNotNull(afterReset)
        assertEquals(3, castCalls)
    }

    @Test
    fun missingNeutralDoesNotChurnWhenCcmIsUnchanged() {
        val memo = ViewfinderColorMemo(neutralEpsilon = 0.004f)
        var castCalls = 0
        ccmA.copyInto(memo.ccmScratch)

        val first = memo.update(rgbFromCamera, hasNeutral = false) { castCalls++; null }
        assertNotNull(first)
        assertEquals(0, castCalls)

        val second = memo.update(rgbFromCamera, hasNeutral = false) { castCalls++; null }
        assertNull("null -> null neutral with identical CCM must be a cache hit", second)
        assertEquals(0, castCalls)
    }

    @Test
    fun setManualCcmSeedsCacheAndClearsCast() {
        val memo = ViewfinderColorMemo(neutralEpsilon = 0.004f)
        val cast = LabWhiteBalance.castMatrix(LabWhiteBalance.Cast(5000f, 3200f))
        ccmA.copyInto(memo.ccmScratch)
        floatArrayOf(0.55f, 1.0f, 0.72f).copyInto(memo.neutralScratch)
        assertNotNull(memo.update(rgbFromCamera, hasNeutral = true) { cast })

        memo.setManualCcm(ccmB)
        ccmB.copyInto(memo.ccmScratch)
        assertNull("manual CCM without neutral matches seeded CCM", memo.update(rgbFromCamera, hasNeutral = false) { null })
    }

    @Test
    fun castMatrixMemoReturnsBitIdenticalMatrix() {
        val cast = LabWhiteBalance.Cast(film = 4800f, light = 3100f)
        val m1 = LabWhiteBalance.castMatrix(cast)
        val m2 = LabWhiteBalance.castMatrix(cast)
        assertSame("exact float-bit key should hit memoized castMatrix", m1, m2)
        val ref = LabWhiteBalance.castMatrix(cast.film.toDouble(), cast.light.toDouble())
        val expected = FloatArray(9) { ref[it].toFloat() }
        assertArrayEquals(expected, m1, 0f)
    }

    @Test
    fun missingHalCcmStillAppliesLabCastAndHitsCacheWhenStationary() {
        val memo = ViewfinderColorMemo(neutralEpsilon = 0.004f)
        val cast = LabWhiteBalance.castMatrix(LabWhiteBalance.Cast(4500f, 3200f))
        var castCalls = 0
        floatArrayOf(0.52f, 1.0f, 0.78f).copyInto(memo.neutralScratch)

        val first = memo.update(
            rgbFromCamera = rgbFromCamera,
            hasCcm = false,
            hasNeutral = true,
            computeCast = { castCalls++; cast },
        )
        assertNotNull("Missing CCM must still publish Lab cast", first)
        assertArrayEquals(cast, first, 1e-6f)
        assertEquals(1, castCalls)

        val repeat = memo.update(
            rgbFromCamera = rgbFromCamera,
            hasCcm = false,
            hasNeutral = true,
            computeCast = { castCalls++; cast },
        )
        assertNull("Stationary missing-CCM frame must hit memo cache", repeat)
        assertEquals(1, castCalls)
    }

    @Test
    fun sceneRgbReplacesFixedD65MatrixWhenNeutralMoves() {
        val memo = ViewfinderColorMemo(neutralEpsilon = 0.004f)
        val sceneRgb = ccmB
        var sceneRgbCalls = 0
        ccmB.copyInto(memo.ccmScratch)
        floatArrayOf(0.55f, 1.0f, 0.72f).copyInto(memo.neutralScratch)

        // When computeSceneRgb returns ccmB and HAL CCM is also ccmB, base correction is identity.
        val result = memo.update(
            rgbFromCamera = rgbFromCamera,
            hasCcm = true,
            hasNeutral = true,
            computeCast = { null },
            computeSceneRgb = { sceneRgbCalls++; sceneRgb },
        )
        assertNotNull(result)
        assertEquals(1, sceneRgbCalls)
        assertArrayEquals(CameraColor.IDENTITY, result, 1e-4f)
    }
}
