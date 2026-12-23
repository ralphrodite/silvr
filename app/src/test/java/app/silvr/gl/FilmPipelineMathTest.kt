package app.silvr.gl

import app.silvr.film.FilmStock
import app.silvr.film.Grain
import app.silvr.film.Halation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FilmPipelineMathTest {
    private fun testStock(
        filmFormatMm: Float = 35f,
        renormalize: Boolean = true,
        bounces: Int = 3,
        bounceDecay: Float = 0.55f,
        scatterCoreUm: FloatArray = floatArrayOf(8f, 10f, 12f),
        scatterTailUm: FloatArray = floatArrayOf(20f, 25f, 30f),
        scatterTailWeight: FloatArray = floatArrayOf(0.2f, 0.25f, 0.3f),
    ) = FilmStock(
        id = "test_stock",
        name = "Kodak Test 400",
        printName = "Test Paper",
        lutFile = "test.png",
        lutSize = 33,
        lutColumns = 6,
        stopsAboveMidgray = 4f,
        cine = false,
        reversal = false,
        filmFormatMm = filmFormatMm,
        halation = Halation(
            strength = floatArrayOf(0.45f, 0.12f, 0.03f),
            firstSigmaUm = floatArrayOf(120f, 80f, 40f),
            bounces = bounces,
            bounceDecay = bounceDecay,
            renormalize = renormalize,
            scatterCoreUm = scatterCoreUm,
            scatterTailUm = scatterTailUm,
            scatterTailWeight = scatterTailWeight,
        ),
        grain = Grain(
            particleAreaUm2 = 12f,
            particleScale = floatArrayOf(1.2f, 1.0f, 1.4f),
            uniformity = floatArrayOf(1f, 1f, 1f),
            blurPx = 0.85f,
        ),
    )

    @Test
    fun haloWeightsPreserveEnergyWhenRenormalized() {
        val stock = testStock(renormalize = true)
        val weights = FilmPipeline.haloWeights(stock, amount = 1.25f)
        assertEquals(4, weights.size)
        for (c in 0 until 3) {
            val bounceSum = weights[0][c] + weights[1][c] + weights[2][c]
            val norm = weights[3][c]
            assertEquals(1f, (1f + bounceSum) * norm, 1e-5f)
            assertTrue(weights[0][c] > weights[1][c])
            assertTrue(weights[1][c] > weights[2][c])
        }

        val off = FilmPipeline.haloWeights(stock, amount = 0f)
        for (c in 0 until 3) {
            assertEquals(0f, off[0][c], 1e-6f)
            assertEquals(0f, off[1][c], 1e-6f)
            assertEquals(0f, off[2][c], 1e-6f)
            assertEquals(1f, off[3][c], 1e-6f)
        }
    }

    @Test
    fun scatterStepCutsOffCoarsePreviewsAndRespectsFrameAspect() {
        val stock = testStock()
        // At tiny resolution pixel pitch (~54.7 um) exceeds scatter sigma (~19.7 um) -> sigmaPx < 0.45 -> disabled
        val coarseUm = FilmPipeline.pixelPitchUm(stock, 640, 480)
        assertEquals(0f to 0f, FilmPipeline.scatterStep(stock, coarseUm, 640, 480))

        // At 4000x3000 pixel pitch is 8.75 um -> sigmaPx > 0.45 -> positive UV step matching 4:3 aspect
        val fullUm = FilmPipeline.pixelPitchUm(stock, 4000, 3000)
        val (dx, dy) = FilmPipeline.scatterStep(stock, fullUm, 4000, 3000)
        assertTrue(dx > 0f && dy > 0f)
        assertEquals(dx * 4000f, dy * 3000f, 1e-5f)
    }

    @Test
    fun grainSigmaScalesInverselyWithFilmFormatAndBlurWeightsNormalize() {
        val stock35 = testStock(filmFormatMm = 35f)
        val stock120 = testStock(filmFormatMm = 60f)

        val um35 = FilmPipeline.pixelPitchUm(stock35, 4000, 3000)
        val um120 = FilmPipeline.pixelPitchUm(stock120, 4000, 3000)
        val sigma35 = FilmPipeline.grainSigma(stock35, 1f, um35)
        val sigma120 = FilmPipeline.grainSigma(stock120, 1f, um120)

        for (c in 0 until 3) {
            assertEquals(35f / 60f, sigma120[c] / sigma35[c], 1e-5f)
        }
        val zero = FilmPipeline.grainSigma(stock35, 0f, um35)
        for (c in 0 until 3) assertEquals(0f, zero[c], 1e-6f)

        val (center, neighbor) = FilmPipeline.grainBlurWeights(stock35)
        assertTrue(center > neighbor && neighbor > 0f)
        assertEquals(1f, center + 4f * neighbor, 1e-6f)
    }

    @Test
    fun gaussianKernelNormalizesToUnityAcrossSigmas() {
        for (sigma in floatArrayOf(1.5f, 6.0f, 24.0f)) {
            val kernel = GaussianKernel.of(sigma)
            assertTrue(kernel.taps in 1..8)
            var sum = kernel.center.toDouble()
            for (i in 0 until kernel.taps) {
                sum += 2.0 * kernel.weights[i].toDouble()
                if (i > 0) {
                    assertTrue(
                        "Kernel offsets must strictly increase for sigma=$sigma",
                        kernel.offsets[i] > kernel.offsets[i - 1],
                    )
                }
            }
            assertEquals("Kernel sum must equal 1 for sigma=$sigma", 1f, sum.toFloat(), 1e-5f)
        }
        for (bad in floatArrayOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            val kernel = GaussianKernel.of(bad)
            assertEquals("Identity center for sigma=$bad", 1f, kernel.center, 1e-6f)
            assertEquals("Zero taps for sigma=$bad", 0, kernel.taps)
        }
    }

    @Test
    fun extraCatalogStocksScaleGrainByRmsAndClampSubPixelParticles() {
        val catalog = app.silvr.TestCatalog.catalog()
        val bakedTemplate = testStock().let {
            FilmStock(
                id = "kodak_portra_400",
                name = it.name,
                printName = it.printName,
                lutFile = it.lutFile,
                lutSize = it.lutSize,
                lutColumns = it.lutColumns,
                stopsAboveMidgray = it.stopsAboveMidgray,
                cine = false,
                reversal = false,
                filmFormatMm = 35f,
                halation = it.halation,
                grain = Grain(
                    particleAreaUm2 = 0.2f,
                    particleScale = floatArrayOf(1.6f, 1.6f, 3.2f),
                    uniformity = floatArrayOf(0.97f, 0.99f, 0.97f),
                    blurPx = 0.65f,
                ),
            )
        }
        val stocks = app.silvr.film.FilmLibrary.withNegs(listOf(bakedTemplate), catalog)
        val hp5 = stocks.first { it.id == "ilford_hp5_plus" }
        assertTrue(hp5.grain.particleScale[0] > bakedTemplate.grain.particleScale[0])
        assertEquals(0.6f, hp5.grain.uniformity[0], 1e-5f)

        val tinyPixelSigma = FilmPipeline.grainSigma(hp5, grainAmount = 2f, pixelUm = 0.5f)
        for (c in 0 until 3) {
            assertTrue("Expected finite bounded sigma, got ${tinyPixelSigma[c]}", tinyPixelSigma[c].isFinite() && tinyPixelSigma[c] <= 2.5f)
        }
    }

    @Test
    fun filmFormatOverrideScalesLiveViewfinderPitchAndGrainAcrossFormats() {
        val stock35 = testStock(filmFormatMm = 35f)
        val um16 = FilmPipeline.pixelPitchUm(app.silvr.film.FilmFormat.Cine16.mm, 1200, 1600)
        val um35 = FilmPipeline.pixelPitchUm(app.silvr.film.FilmFormat.Small.mm, 1200, 1600)
        val um120 = FilmPipeline.pixelPitchUm(app.silvr.film.FilmFormat.Medium.mm, 1200, 1600)
        val um45 = FilmPipeline.pixelPitchUm(app.silvr.film.FilmFormat.Large.mm, 1200, 1600)

        assertTrue(um16 < um35 && um35 < um120 && um120 < um45)
        val g16 = FilmPipeline.grainSigma(stock35, 1f, um16)[1]
        val g35 = FilmPipeline.grainSigma(stock35, 1f, um35)[1]
        val g120 = FilmPipeline.grainSigma(stock35, 1f, um120)[1]
        val g45 = FilmPipeline.grainSigma(stock35, 1f, um45)[1]
        assertTrue("16 mm grain ($g16) > 35 mm ($g35) > 120 ($g120) > 4x5 ($g45)", g16 > g35 && g35 > g120 && g120 > g45)
        assertEquals(35f / 120f, g45 / g35, 1e-4f)
    }
}
