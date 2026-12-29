package app.silvr.engine

import app.silvr.capture.PhotoStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NegsPhase2BTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun pipelineCacheDirectoryLivesUnderCodeCacheDir() {
        val codeCache = temp.newFolder("code_cache")
        val dir = NegsEngine.pipelineCacheDirectory(codeCache)
        assertEquals(File(codeCache, "negs-gpu"), dir)
    }

    @Test
    fun buildSaveOptionsJsonIncludesOptionalExifOverridesOnlyWhenNonEmpty() {
        val withExif = NegsEngine.buildSaveOptionsJson(
            jpegQuality = 95,
            colorSpace = "Display P3",
            imageDescription = PhotoStore.asciiExifDescription("Kodak Portra 400 · Endura"),
            software = PhotoStore.EXIF_SOFTWARE,
        )
        assertEquals(95, withExif.getInt("jpeg_quality"))
        assertTrue(withExif.getBoolean("copy_metadata"))
        assertEquals("Display P3", withExif.getString("color_space"))
        assertEquals("Kodak Portra 400 - Endura", withExif.getString("image_description"))
        assertEquals("Silvr (negs film engine)", withExif.getString("software"))

        val plain = NegsEngine.buildSaveOptionsJson(jpegQuality = 90, colorSpace = "sRGB")
        assertFalse(plain.has("image_description"))
        assertFalse(plain.has("software"))

        val blank = NegsEngine.buildSaveOptionsJson(
            jpegQuality = 90,
            colorSpace = "sRGB",
            imageDescription = "",
            software = "",
        )
        assertFalse(blank.has("image_description"))
        assertFalse(blank.has("software"))
    }

    @Test
    fun withPreviewBytesReusesDirectBufferGrowsAndRejectsTruncatedFiles() {
        val small = temp.newFile("small.rgba")
        val smallData = ByteArray(4 * 4 * 4) { (it * 7).toByte() }
        small.writeBytes(smallData)

        var firstIsDirect = false
        val gotSmall = NegsEngine.withPreviewBytes(small, smallData.size) { buf ->
            firstIsDirect = buf.isDirect
            ByteArray(buf.remaining()).also { buf.get(it) }
        }
        assertTrue("preview buffer must be direct", firstIsDirect)
        assertArrayEquals(smallData, gotSmall)

        // Larger preview grows the pooled direct buffer and reads cleanly.
        val large = temp.newFile("large.rgba")
        val largeData = ByteArray(16 * 16 * 4) { (it * 13).toByte() }
        large.writeBytes(largeData)
        val gotLarge = NegsEngine.withPreviewBytes(large, largeData.size) { buf ->
            assertTrue(buf.isDirect)
            ByteArray(buf.remaining()).also { buf.get(it) }
        }
        assertArrayEquals(largeData, gotLarge)

        // Smaller preview afterwards reuses the existing direct buffer with exact limit.
        val gotSmallAgain = NegsEngine.withPreviewBytes(small, smallData.size) { buf ->
            assertEquals(smallData.size, buf.remaining())
            ByteArray(buf.remaining()).also { buf.get(it) }
        }
        assertArrayEquals(smallData, gotSmallAgain)

        // Truncated file is rejected with IllegalArgumentException.
        val shortFile = temp.newFile("short.rgba").apply { writeBytes(ByteArray(12)) }
        assertThrows(IllegalArgumentException::class.java) {
            NegsEngine.withPreviewBytes(shortFile, 64) {}
        }
    }
}
