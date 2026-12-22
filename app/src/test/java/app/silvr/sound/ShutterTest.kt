package app.silvr.sound

import app.silvr.film.FilmFormat
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShutterTest {
    @Test
    fun everyFormatHasItsOwnCamera() {
        val kinds = FilmFormat.entries.map(::shutterKindFor)
        assertEquals(FilmFormat.entries.size, kinds.toSet().size)
        assertEquals(ShutterKind.FocalPlaneSlr, shutterKindFor(FilmFormat.Small))
        assertEquals(ShutterKind.LargeFormatLeaf, shutterKindFor(FilmFormat.Large))
        assertFalse(ShutterKind.LargeFormatLeaf.winds)
        assertTrue(ShutterKind.entries.filter { it != ShutterKind.LargeFormatLeaf }.all { it.winds })
    }

    @Test
    fun longExposuresAndBurstsSplit() {
        assertFalse(ShutterTiming.splits(1_000_000_000L / 30, burst = false))
        assertFalse(ShutterTiming.splits(ShutterTiming.SPLIT_EXPOSURE_NS - 1, burst = false))
        assertTrue(ShutterTiming.splits(ShutterTiming.SPLIT_EXPOSURE_NS, burst = false))
        assertTrue(ShutterTiming.splits(250_000_000L, burst = false))
        // A burst always opens and closes apart, however short its frames.
        assertTrue(ShutterTiming.splits(1_000_000L, burst = true))
        assertTrue(ShutterTiming.splits(0L, burst = true))

        assertEquals(250L, ShutterTiming.exposureMs(250_000_000L))
        assertEquals(1L, ShutterTiming.exposureMs(1_000_000L))
        assertEquals(0L, ShutterTiming.exposureMs(-5L))
        assertEquals(67L, ShutterTiming.exposureMs(ShutterTiming.SPLIT_EXPOSURE_NS))
    }

    private fun sequence(split: Boolean): Pair<ShutterSequence, MutableList<ShutterClip>> {
        val played = mutableListOf<ShutterClip>()
        return ShutterSequence(split) { played += it } to played
    }

    @Test
    fun aShortShutterIsOneSoundThenTheWind() {
        val (seq, played) = sequence(split = false)
        assertFalse(seq.readyToWind)
        seq.press()
        seq.press() // a second press of the same release is ignored
        assertEquals(listOf(ShutterClip.Whole), played)
        assertFalse(seq.exposureEnded()) // already closed
        assertTrue(seq.readyToWind)
        seq.wind()
        seq.wind()
        assertFalse(seq.finish())
        assertEquals(listOf(ShutterClip.Whole, ShutterClip.Wind), played)
    }

    @Test
    fun aSplitShutterClosesWhenTheExposureEnds() {
        val (seq, played) = sequence(split = true)
        seq.press()
        assertEquals(listOf(ShutterClip.Open), played)
        assertFalse(seq.readyToWind) // still exposing: no wind yet
        assertTrue(seq.exposureEnded())
        assertFalse(seq.exposureEnded())
        assertFalse(seq.finish())
        // The capture finishing before the wind's delay still lets it wind.
        seq.wind()
        assertEquals(listOf(ShutterClip.Open, ShutterClip.Close, ShutterClip.Wind), played)
    }

    @Test
    fun aFailedCaptureClosesAndDoesNotWind() {
        val (seq, played) = sequence(split = true)
        seq.press()
        assertTrue(seq.finish())
        // An exposure-end arriving after the failure changes nothing.
        assertFalse(seq.exposureEnded())
        assertFalse(seq.readyToWind)
        seq.wind()
        assertEquals(listOf(ShutterClip.Open, ShutterClip.Close), played)

        val (short, shortPlayed) = sequence(split = false)
        short.press()
        assertFalse(short.finish())
        short.exposureEnded()
        short.wind()
        assertEquals(listOf(ShutterClip.Whole), shortPlayed)
    }

    @Test
    fun nothingPlaysBeforeThePress() {
        val (seq, played) = sequence(split = true)
        assertFalse(seq.exposureEnded())
        assertFalse(seq.finish())
        seq.wind()
        assertTrue(played.isEmpty())
    }

    @Test
    fun hapticPatternsAreValidAndWithinExpectedBounds() {
        for (kind in ShutterKind.entries) {
            for (clip in listOf(ShutterClip.Whole, ShutterClip.Open, ShutterClip.Close)) {
                val p = ShutterFeel.pattern(kind, clip)
                assertNotNull("$kind $clip", p)
                p!!
                assertTrue("$kind $clip hits straight away", p.pulses().first().first <= 40)
                assertTrue("$kind $clip is short", p.durationMs <= 130)
            }
            val wind = ShutterFeel.pattern(kind, ShutterClip.Wind)
            assertEquals("$kind wind", kind.winds, wind != null)
            if (wind != null) {
                assertTrue("$kind wind ends with a hit", wind.amplitudes.last() > 0)
                assertTrue("$kind wind length", wind.durationMs in 200..700)
            }
        }
        val p = HapticPattern.of(10 to 200, 30 to 0, 12 to 150)
        assertEquals(52L, p.durationMs)
        assertEquals(listOf(Triple(0L, 10L, 200), Triple(40L, 12L, 150)), p.pulses())
    }

    @Test
    fun hapticPatternAtPlacesPulsesAtTheirTimes() {
        val p = HapticPattern.at(Triple(8, 12, 230), Triple(46, 18, 190))
        assertArrayEquals(longArrayOf(8, 12, 26, 18), p.timingsMs)
        assertArrayEquals(intArrayOf(0, 230, 0, 190), p.amplitudes)
        assertEquals(listOf(Triple(8L, 12L, 230), Triple(46L, 18L, 190)), p.pulses())
        val ticks = HapticPattern.ticks(5, 80, 0, 20)
        assertEquals(listOf(Triple(0L, 5L, 80), Triple(20L, 5L, 80)), ticks.pulses())
    }

    @Test(expected = IllegalArgumentException::class)
    fun hapticPatternAtRejectsOverlaps() {
        HapticPattern.at(Triple(0, 10, 100), Triple(5, 10, 100))
    }

    @Test(expected = IllegalArgumentException::class)
    fun hapticPatternRejectsBadAmplitudes() {
        HapticPattern.of(10 to 300)
    }

    @Test
    fun everyVoiceRecordingSlotIsDefinedAndUnique() {
        for (kind in ShutterKind.entries) {
            for (clip in ShutterClip.entries) {
                val expected = clip != ShutterClip.Wind || kind.winds
                assertEquals("$kind $clip", expected, ShutterRecording.of(kind, clip) != null)
            }
        }
        val keys = ShutterRecording.entries.map { it.kind to it.clip }
        assertEquals(keys.size, keys.toSet().size)
        val files = ShutterRecording.entries.map { it.file }
        assertEquals(files.size, files.toSet().size)
    }

    /** Validates any optional drop-in WAV clips bundled under `assets/sounds/`. */
    @Test
    fun optionalAssetRecordingsAreValidWhenPresent() {
        val legacyRaw = File("src/main/res/raw").listFiles { f -> f.name.startsWith("shutter_") }.orEmpty()
        assertTrue("Legacy res/raw shutter WAVs must not be bundled", legacyRaw.isEmpty())

        val soundsDir = File("src/main/assets/${ShutterRecording.ASSET_DIR}")
        val wavFiles = soundsDir.listFiles { f -> f.extension.equals("wav", ignoreCase = true) }.orEmpty()
        if (wavFiles.isEmpty()) return

        val known = ShutterRecording.entries.associateBy { it.file }
        for (file in wavFiles) {
            val recording = known[file.nameWithoutExtension]
            assertNotNull("Unknown shutter WAV in assets/sounds: ${file.name}", recording)
            val samples = readWav(file, recording!!)
            val ms = samples.size * 1000.0 / SAMPLE_RATE
            val peak = samples.maxOf { abs(it) }
            assertTrue("$recording is $ms ms", ms >= 5.0)
            assertTrue("$recording peak $peak", peak in 0.05f..0.95f)
            assertEquals("$recording first sample faded", 0f, samples.first(), 0.002f)
            assertEquals("$recording last sample faded", 0f, samples.last(), 0.002f)
            val haptic = ShutterFeel.pattern(recording.kind, recording.clip)!!
            assertTrue("$recording: haptic ${haptic.durationMs} ms, sound $ms ms", haptic.durationMs <= ms)
        }
    }

    private fun readWav(file: File, r: ShutterRecording): FloatArray {
        val bytes = file.readBytes()
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("$r is a WAV", "RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
        assertEquals("$r is PCM", 1, b.getShort(20).toInt())
        assertEquals("$r is mono", 1, b.getShort(22).toInt())
        assertEquals("$r rate", SAMPLE_RATE, b.getInt(24))
        assertEquals("$r is 16-bit", 16, b.getShort(34).toInt())
        assertEquals("$r data chunk", "data", String(bytes, 36, 4, Charsets.US_ASCII))
        val n = b.getInt(40) / 2
        assertEquals("$r length", 44 + n * 2, bytes.size)
        return FloatArray(n) { b.getShort(44 + it * 2) / Short.MAX_VALUE.toFloat() }
    }

    private companion object {
        const val SAMPLE_RATE = 48_000
    }
}
