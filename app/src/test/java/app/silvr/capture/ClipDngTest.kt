package app.silvr.capture

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A RAW clip frame becomes the same DNG on the phone as `tools/dev/slvraw_to_dng.py` makes on the PC.
 * The fixture (`raw-clip/`) is a 16×8 version 3 clip written by Python with the POCO X7 Pro's own
 * colour matrices, frame 0 carrying full metadata and a 3×3 lens-shading map, frame 1 none; the
 * expected DNG is the Python tool's output for frame 0. The Python path is the one checked against
 * the phone's negs (`docs/research/video-mode.md`).
 */
class ClipDngTest {
    private fun resource(name: String) = File(checkNotNull(javaClass.classLoader?.getResource("raw-clip/$name")) { name }.toURI())

    @Test
    fun theReaderFindsTheHeaderFramesAndMetadata() {
        ClipReader(resource("sample.slvraw")).use { clip ->
            val h = clip.header
            assertEquals(16 to 8, h.width to h.height)
            assertEquals(3, h.cfa)
            assertEquals(6400, h.isoCeiling)
            assertEquals("Xiaomi", h.colour.make)
            assertEquals("2412DPC0AG", h.colour.model)
            assertEquals(21 to 17, h.colour.illuminant1 to h.colour.illuminant2)
            assertEquals(6, h.colour.orientation)
            assertEquals(listOf(0, 1), clip.frames.map { it.index })
            val meta = checkNotNull(clip.meta(clip.frames[0]))
            assertEquals(20_020_000L, meta.exposureNs)
            assertEquals(110, meta.iso)
            assertEquals(3 to 3, meta.lsmWidth to meta.lsmHeight)
            assertNull(clip.meta(clip.frames[1]))
            val mosaic = clip.mosaic(clip.frames[0])
            assertEquals(16 * 8, mosaic.size)
            assertTrue(mosaic.all { it in 64..1023 })
        }
    }

    @Test
    fun aFrameWritesTheSameDngAsThePythonTool() {
        val expected = resource("sample-frame0.dng").readBytes()
        val actual = ClipReader(resource("sample.slvraw")).use { clip ->
            val frame = clip.frames[0]
            ClipDng.write(clip.header, clip.meta(frame), clip.mosaic(frame))
        }
        assertEquals(expected.size, actual.size)
        assertArrayEquals(expected, actual)
    }

    @Test
    fun aFrameWithoutMetadataStillWritesADng() {
        val dng = ClipReader(resource("sample.slvraw")).use { clip ->
            val frame = clip.frames[1]
            ClipDng.write(clip.header, clip.meta(frame), clip.mosaic(frame))
        }
        // A little-endian TIFF whose single strip, the mosaic, ends the file.
        assertEquals(listOf('I'.code, 'I'.code, 42, 0), dng.take(4).map { it.toInt() })
        assertEquals(16 * 8 * 2, dng.size - stripOffset(dng))
    }

    /** StripOffsets (273) from the first IFD. */
    private fun stripOffset(dng: ByteArray): Int {
        val b = java.nio.ByteBuffer.wrap(dng).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val ifd = b.getInt(4)
        val n = b.getShort(ifd).toInt()
        for (i in 0 until n) {
            val at = ifd + 2 + 12 * i
            if (b.getShort(at).toInt() == 273) return b.getInt(at + 8)
        }
        error("no StripOffsets")
    }
}
