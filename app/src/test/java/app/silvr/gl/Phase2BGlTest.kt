package app.silvr.gl

import app.silvr.film.FilmStock
import app.silvr.film.Grain
import app.silvr.film.Halation
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Test

class Phase2BGlTest {

    @Test
    fun pboSlotQueueMaintainsFifoDoubleBufferingWithoutStallOrFenceLeak() {
        val q = PboSlotQueue()
        assertEquals(0, q.pendingCount)
        assertEquals(-1, q.oldestPendingSlot())

        // Enqueue slot 0, then slot 1.
        val s0 = q.nextWritableSlot()
        assertEquals(0, s0)
        q.markEnqueued(s0, 101L)
        assertEquals(1, q.pendingCount)
        assertEquals(0, q.oldestPendingSlot())

        val s1 = q.nextWritableSlot()
        assertEquals(1, s1)
        q.markEnqueued(s1, 202L)
        assertEquals(2, q.pendingCount)
        // Both slots busy -> nextWritableSlot returns -1 instead of overwriting an in-flight PBO.
        assertEquals(-1, q.nextWritableSlot())
        assertEquals(0, q.oldestPendingSlot())

        // Complete slot 0 -> frees slot 0 while slot 1 becomes FIFO oldest.
        assertEquals(101L, q.completeOldest())
        assertEquals(1, q.pendingCount)
        assertEquals(1, q.oldestPendingSlot())
        assertEquals(0, q.nextWritableSlot())

        // Enqueue into freed slot 0, then discardAll (teardown / disable) -> returns both fences in order.
        q.markEnqueued(0, 303L)
        val deleted = mutableListOf<Long>()
        q.discardAll { deleted += it }
        assertEquals(listOf(202L, 303L), deleted)
        assertEquals(0, q.pendingCount)
        assertEquals(-1, q.oldestPendingSlot())
        assertEquals(0, q.nextWritableSlot())
    }

    @Test
    fun filmPipelineInPlaceFillMatchesAllocatingReferenceBitForBit() {
        val stock = FilmStock(
            id = "cache_test",
            name = "Cache Test",
            printName = "Test Paper",
            lutFile = "test.png",
            lutSize = 33,
            lutColumns = 6,
            stopsAboveMidgray = 4f,
            cine = false,
            reversal = false,
            filmFormatMm = 35f,
            halation = Halation(
                strength = floatArrayOf(0.42f, 0.14f, 0.05f),
                firstSigmaUm = floatArrayOf(110f, 70f, 35f),
                bounces = 3,
                bounceDecay = 0.58f,
                renormalize = true,
                scatterCoreUm = floatArrayOf(8f, 10f, 12f),
                scatterTailUm = floatArrayOf(18f, 24f, 28f),
                scatterTailWeight = floatArrayOf(0.2f, 0.25f, 0.3f),
            ),
            grain = Grain(
                particleAreaUm2 = 10f,
                particleScale = floatArrayOf(1.1f, 1.0f, 1.3f),
                uniformity = floatArrayOf(1f, 1f, 1f),
                blurPx = 0.8f,
            ),
        )
        val haloBuf = Array(4) { FloatArray(3) }
        for (amount in floatArrayOf(0f, 0.5f, 1f, 1.5f)) {
            FilmPipeline.fillHaloWeights(stock, amount, haloBuf)
            val ref = FilmPipeline.haloWeights(stock, amount)
            for (k in 0 until 4) assertArrayEquals(ref[k], haloBuf[k], 0f)
        }
        val grainBuf = FloatArray(3)
        for (amount in floatArrayOf(0f, 0.75f, 1.25f)) {
            val um = FilmPipeline.pixelPitchUm(stock, 1600, 1200)
            FilmPipeline.fillGrainSigma(stock, amount, um, grainBuf)
            assertArrayEquals(FilmPipeline.grainSigma(stock, amount, um), grainBuf, 0f)
        }
        val umFull = FilmPipeline.pixelPitchUm(stock, 4000, 3000)
        val spacing = FilmPipeline.scatterSpacingPx(stock, umFull)
        val (dx, dy) = FilmPipeline.scatterStep(stock, umFull, 4000, 3000)
        assertEquals(spacing / 4000f, dx, 0f)
        assertEquals(spacing / 3000f, dy, 0f)
    }

    @Test
    fun rotationMatrixReturnsDefensiveCopyOfCachedMatrix() {
        val m90a = ViewfinderRenderer.rotationMatrix(90)
        val m90b = ViewfinderRenderer.rotationMatrix(90)
        assertNotSame(m90a, m90b)
        assertArrayEquals(m90a, m90b, 0f)
        m90a[0] = 999f
        val m90c = ViewfinderRenderer.rotationMatrix(90)
        assertEquals(0f, m90c[0], 0f)
    }
}
