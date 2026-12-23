package app.silvr.film

import app.silvr.capture.readDngColor
import app.silvr.capture.readDngFacts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LabWhiteBalanceTest {
    private fun mv(m: DoubleArray, v: DoubleArray) = DoubleArray(3) { r ->
        m[3 * r] * v[0] + m[3 * r + 1] * v[1] + m[3 * r + 2] * v[2]
    }

    private fun mv(m: FloatArray, v: FloatArray) = FloatArray(3) { r ->
        m[3 * r] * v[0] + m[3 * r + 1] * v[1] + m[3 * r + 2] * v[2]
    }

    private fun mm(a: DoubleArray, b: DoubleArray) = DoubleArray(9) { i ->
        val r = i / 3
        val c = i % 3
        a[3 * r] * b[c] + a[3 * r + 1] * b[3 + c] + a[3 * r + 2] * b[6 + c]
    }

    private fun inverse(m: DoubleArray): DoubleArray {
        val det = m[0] * (m[4] * m[8] - m[5] * m[7]) - m[1] * (m[3] * m[8] - m[5] * m[6]) + m[2] * (m[3] * m[7] - m[4] * m[6])
        val inv = doubleArrayOf(
            m[4] * m[8] - m[5] * m[7], m[2] * m[7] - m[1] * m[8], m[1] * m[5] - m[2] * m[4],
            m[5] * m[6] - m[3] * m[8], m[0] * m[8] - m[2] * m[6], m[2] * m[3] - m[0] * m[5],
            m[3] * m[7] - m[4] * m[6], m[1] * m[6] - m[0] * m[7], m[0] * m[4] - m[1] * m[3],
        )
        return DoubleArray(9) { inv[it] / det }
    }

    /** Plausible phone XYZ → camera matrices for illuminant A and D65 (row-major). */
    private val matrixA = floatArrayOf(0.98f, -0.36f, -0.05f, -0.45f, 1.25f, 0.16f, -0.08f, 0.21f, 0.52f)
    private val matrixD65 = floatArrayOf(0.92f, -0.31f, -0.08f, -0.42f, 1.21f, 0.19f, -0.06f, 0.16f, 0.61f)
    private val calibration = IlluminantCalibration(2856f, matrixA, 6504f, matrixD65)

    /** The camera's grey under light at [kelvin], through the matrix interpolated there. */
    private fun neutralUnder(kelvin: Int): FloatArray {
        val wp = LabWhiteBalance.whitepoint(kelvin.toDouble())
        val response = mv(calibration.matrix(kelvin), FloatArray(3) { wp[it].toFloat() })
        return FloatArray(3) { response[it] / response[1] }
    }

    private fun sampleDng(): File {
        val url = javaClass.classLoader?.getResource("burst-sample/frame-0.dng")
        if (url != null) return File(url.toURI())
        return File("src/test/resources/burst-sample/frame-0.dng").also {
            assertTrue("Expected sample DNG at ${it.absolutePath}", it.exists())
        }
    }

    @Test
    fun adjustmentRepeatsNegsCustomWhiteBalance() {
        // negs' own test values (white_balance.rs), generated with colour-science in Python.
        for ((t, expected) in listOf(
            2850.0 to doubleArrayOf(1.09784235, 1.0, 0.35530371),
            6504.0 to doubleArrayOf(0.95015469, 1.0, 1.08825907),
        )) {
            val wp = LabWhiteBalance.whitepoint(t)
            for (i in 0 until 3) assertEquals("whitepoint($t)[$i]", expected[i], wp[i], 1e-8)
        }
        val matrix = LabWhiteBalance.adjustmentMatrix(3200.0, 0.85)
        for ((input, expected) in listOf(
            doubleArrayOf(0.12, 0.18, 0.09) to doubleArrayOf(0.05512882, 0.16371677, 0.25686877),
            doubleArrayOf(0.25, 0.05, 0.14) to doubleArrayOf(0.19382519, 0.04054611, 0.35510906),
        )) {
            val out = mv(matrix, input)
            for (i in 0 until 3) assertEquals(expected[i], out[i], 3e-5)
        }
    }

    @Test
    fun castMatrixIsNegsCast() {
        // negs' cast_matrix: undoing the light's Custom correction, then applying the film's.
        for ((film, light) in listOf(3473.0 to 3000.0, 5500.0 to 2856.0, 6330.0 to 8000.0)) {
            val composed = mm(LabWhiteBalance.adjustmentMatrix(film, 1.0), inverse(LabWhiteBalance.adjustmentMatrix(light, 1.0)))
            val cast = LabWhiteBalance.castMatrix(film, light)
            for (i in 0 until 9) assertEquals("$film/$light [$i]", composed[i], cast[i], 1e-9)
        }
        val same = LabWhiteBalance.castMatrix(LabWhiteBalance.Cast(5500f, 5500f))
        for (i in 0 until 9) assertEquals(if (i % 4 == 0) 1f else 0f, same[i], 1e-6f)
    }

    @Test
    fun sceneKelvinFindsTheLightTheCameraTookAsWhite() {
        for (kelvin in listOf(2856, 3200, 3500, 4500, 5500, 6504, 8000)) {
            val found = LabWhiteBalance.sceneKelvin(DngColor(neutralUnder(kelvin), calibration))!!
            assertEquals("light at $kelvin K", kelvin.toFloat(), found, kelvin * 0.01f)
        }
    }

    @Test
    fun printKeepsAShareOfTheCastInMireds() {
        val film = LabWhiteBalance.FILM_BALANCE_K
        assertEquals(film, LabWhiteBalance.print(film), 0.01f)
        // 3000 K: 333.3 mireds, the film 181.8; 30% of the difference stays: 287.9 mireds.
        assertEquals(1e6f / (181.818f + 0.7f * (333.333f - 181.818f)), LabWhiteBalance.print(3000f), 1f)
        // 8000 K shade: 15% of the cool cast stays.
        assertEquals(1e6f / (181.818f + 0.85f * (125f - 181.818f)), LabWhiteBalance.print(8000f), 1f)
        assertEquals(film, LabWhiteBalance.print(3000f, keepWarm = 1f), 0.01f)
        assertEquals(3000f, LabWhiteBalance.print(3000f, keepWarm = 0f), 0.01f)
    }

    @Test
    fun negativesKeepPartOfTheCastAndSlidesAllOfIt() {
        val tungsten = DngColor(neutralUnder(3000), calibration)
        val light = LabWhiteBalance.sceneKelvin(tungsten)!!
        val negative = LabWhiteBalance.forNegative(tungsten)!!
        assertEquals(light, negative.light, 0f)
        assertEquals(LabWhiteBalance.print(light), negative.film, 0f)
        val slide = LabWhiteBalance.forFilmBalance(tungsten)!!
        assertEquals(LabWhiteBalance.Cast(LabWhiteBalance.FILM_BALANCE_K, light), slide)

        // On As shot's grey, the negative's cast is warm but less so than the slide's.
        val grey = floatArrayOf(0.2f, 0.2f, 0.2f)
        val printed = mv(LabWhiteBalance.castMatrix(negative), grey)
        val exposed = mv(LabWhiteBalance.castMatrix(slide), grey)
        assertTrue("negative stays warm: ${printed.toList()}", printed[0] > printed[1] && printed[1] > printed[2])
        assertTrue("slide is warmer still", exposed[0] / exposed[2] > printed[0] / printed[2])
    }

    @Test
    fun unusableNeutralsGiveNoCast() {
        assertNull(LabWhiteBalance.sceneKelvin(DngColor(floatArrayOf(0f, 1f, 0.5f), calibration)))
        assertNull(LabWhiteBalance.sceneKelvin(DngColor(floatArrayOf(Float.NaN, 1f, 0.5f), calibration)))
        assertNull(LabWhiteBalance.sceneKelvin(DngColor(floatArrayOf(0.5f, 1f), calibration)))
        assertNull(LabWhiteBalance.forNegative(DngColor(floatArrayOf(0f, 1f, 0.5f), calibration)))

        val singular = IlluminantCalibration(2856f, FloatArray(9), 6504f, FloatArray(9))
        assertNull(LabWhiteBalance.sceneKelvin(DngColor(floatArrayOf(0.5f, 1f, 0.6f), singular)))
        assertNull(LabWhiteBalance.forNegative(DngColor(floatArrayOf(0.5f, 1f, 0.6f), singular)))
    }

    @Test
    fun realPocoDngGetsALabCast() {
        val color = readDngColor(sampleDng())
        assertNotNull("frame-0.dng has AsShotNeutral and two ColorMatrix tags", color)
        val light = LabWhiteBalance.sceneKelvin(color!!)!!
        assertTrue("scene light in a sane range, got $light K", light in 2000f..10000f)
        val cast = LabWhiteBalance.forNegative(color)!!
        val film = 1e6f / LabWhiteBalance.FILM_BALANCE_K
        assertTrue(
            "Lab's film balance (${cast.film} K) lies between the light ($light K) and 5500 K",
            kotlin.math.abs(1e6f / cast.film - film) <= kotlin.math.abs(1e6f / light - film) + 0.01f,
        )
        val longSide = readDngFacts(sampleDng())?.longSide
        assertNotNull("frame-0.dng has its size", longSide)
        assertEquals("the sample is a 512×384 cut of a POCO RAW", 512, longSide)
    }
}
