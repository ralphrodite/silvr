package app.silvr.film

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer

class LutCachePerfTest {
    @get:Rule val temp = TemporaryFolder()

    private fun dummyLut(id: String): Lut =
        Lut(id, 2, ByteBuffer.allocateDirect(24).apply { put(id.hashCode().toByte()); rewind() })

    @Test
    fun lruCapsAtTenEntriesAndEvictsLeastRecentlyUsed() {
        val lru = LutMemoryLru()
        val entries = (0 until 10).map { i -> dummyLut("k$i") }
        entries.forEach { lru.put(it) }
        assertEquals(10, lru.size())

        // Touch k0 so k1 becomes the least recently used entry.
        assertSame(entries[0], lru.get("k0"))

        val k10 = dummyLut("k10")
        lru.put(k10)
        assertEquals(10, lru.size())
        assertNotNull("recently touched k0 must stay resident", lru.get("k0"))
        assertNull("least recently used k1 must be evicted", lru.get("k1"))
        assertSame(k10, lru.get("k10"))
    }

    @Test
    fun ensureExportedFileSkipsExistingAndExportsMissingOrTruncated() = runBlocking {
        val dir = temp.newFolder("luts")
        val file = File(dir, "portra__endura.rgb")
        val expected = 24L
        var exports = 0

        // Missing file -> exports atomically.
        val first = LutCache.ensureExportedFile(file, expectedBytes = expected) {
            exports++
            ByteBuffer.wrap(ByteArray(expected.toInt()) { (it + 1).toByte() })
        }
        assertTrue(first)
        assertEquals(1, exports)
        assertEquals(expected, file.length())
        assertEquals(listOf(file.name), dir.list()?.toList())

        // Already present with expected byte length -> zero-read no-op.
        val second = LutCache.ensureExportedFile(file, expectedBytes = expected) {
            exports++
            error("must not re-export when already on disk")
        }
        assertFalse(second)
        assertEquals(1, exports)

        // Truncated/corrupted file -> re-exports cleanly.
        file.writeBytes(ByteArray(4))
        val third = LutCache.ensureExportedFile(file, expectedBytes = expected) {
            exports++
            ByteBuffer.wrap(ByteArray(expected.toInt()) { 42 })
        }
        assertTrue(third)
        assertEquals(2, exports)
        assertEquals(expected, file.length())
        assertEquals(42.toByte(), file.readBytes()[0])
    }
}
