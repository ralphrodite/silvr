package app.silvr.film

import android.content.Context
import app.silvr.engine.NegsCatalog
import app.silvr.engine.NegsEngine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.math.ln
import kotlin.math.roundToInt

/** A film look as a 3D LUT: RGB8, red fastest, then green, then blue. [key] names what made it. */
class Lut(val key: String, val size: Int, val volume: ByteBuffer)

/** Bounded access-order LRU cache of parsed 3D LUTs (~108 KB per 33³ RGB8 entry). */
internal class LutMemoryLru(private val maxEntries: Int = MAX_MEMORY_ENTRIES) {
    private val map = object : LinkedHashMap<String, Lut>(maxEntries + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Lut>?): Boolean = size > maxEntries
    }

    @Synchronized fun get(key: String): Lut? = map[key]

    @Synchronized fun put(lut: Lut): Lut {
        map[lut.key] = lut
        return lut
    }

    @Synchronized fun size(): Int = map.size

    @Synchronized fun keys(): List<String> = map.keys.toList()

    companion object {
        const val MAX_MEMORY_ENTRIES = 10
    }
}

/**
 * The live viewfinder's LUTs. A stock with a baked LUT shows it at once; negs then exports
 * the stock's colour and tone on its paper (no grain or halation: the viewfinder adds its
 * own), which matches what develops, and covers every negs stock. Exports are cached on disk
 * (each film and paper made once) and the most recently used [LutMemoryLru.MAX_MEMORY_ENTRIES]
 * volumes stay resident in RAM so swiping between stocks needs zero disk reads.
 */
class LutCache(
    private val context: Context,
    private val engine: NegsEngine,
    private val catalog: suspend () -> NegsCatalog,
) {
    // v3: authentic per-stock target print papers replace uniform kodak_supra_endura.
    private val dir = File(context.filesDir, "luts-negs-v3")
    private val exportLock = Mutex()
    private val memory = LutMemoryLru()

    init {
        // Offload legacy v1/v2 directory deletion and dir creation off the Main thread at startup.
        val filesDir = context.filesDir
        thread(name = "lut-cleanup", isDaemon = true) {
            dir.mkdirs()
            try { File(filesDir, "luts-negs-v2").deleteRecursively() } catch (_: Throwable) {}
            try { File(filesDir, "luts-negs").deleteRecursively() } catch (_: Throwable) {}
        }
    }

    /** The LUT shipped in the APK, if the stock has one. */
    fun baked(stock: FilmStock): Lut? {
        if (!stock.baked) return null
        val key = "baked:${stock.id}"
        memory.get(key)?.let { return it }
        return memory.put(Lut(key, stock.lutSize, FilmLibrary.lutVolume(context, stock)))
    }

    /** negs' LUT for [stock] if it was exported before, without asking the engine. */
    suspend fun cachedNegs(stock: FilmStock): Lut? {
        val paper = catalog().paperFor(stock.id)
        val key = "negs:${stock.id}:$paper"
        memory.get(key)?.let { return it }
        val file = File(dir, "${stock.id}__$paper.rgb")
        return if (file.length() == EXPECTED_BYTES) memory.put(Lut(key, SIZE, read(file))) else null
    }

    /**
     * Ensures negs' LUT for [stock] exists on disk without reading the `.rgb` volume into RAM or
     * polluting the active 10-entry in-memory LRU (used by background pre-export in `CameraScreen`).
     */
    suspend fun ensureExported(stock: FilmStock) {
        val cat = catalog()
        val paper = cat.paperFor(stock.id)
        val file = File(dir, "${stock.id}__$paper.rgb")
        if (file.length() == EXPECTED_BYTES) return
        exportToDisk(stock.id, paper, cat.positive(stock.id), file)
    }

    /** negs' LUT for [stock] on its paper, exported on first use. */
    suspend fun negs(stock: FilmStock): Lut {
        val cat = catalog()
        val paper = cat.paperFor(stock.id)
        val key = "negs:${stock.id}:$paper"
        memory.get(key)?.let { return it }
        val file = File(dir, "${stock.id}__$paper.rgb")
        if (file.length() == EXPECTED_BYTES) return memory.put(Lut(key, SIZE, read(file)))
        val volume = exportToDisk(stock.id, paper, cat.positive(stock.id), file) ?: read(file)
        return memory.put(Lut(key, SIZE, volume))
    }

    /** Exports [stockId] on [paper] to [file] under [exportLock]; returns the parsed volume if exported now, or null if already on disk. */
    private suspend fun exportToDisk(stockId: String, paper: String, positive: Boolean, file: File): ByteBuffer? =
        exportLock.withLock {
            if (file.length() == EXPECTED_BYTES) return@withLock null
            dir.mkdirs()
            val token = UUID.randomUUID().toString()
            val cube = File(engine.scratch, "lut-$stockId-$token.cube")
            // Baked LUTs take linear light where 1.0 is 4 stops over middle grey; negs' LUT takes
            // sRGB with white at 1.0, so expose it up to match: 0.18 × 2⁴ = 2.88.
            val params = JSONObject()
                .put("camera", JSONObject().put("exposure_compensation_ev", HEADROOM_EV.toDouble()))
                // Or the print would cancel the headroom exposure (see Recipe.enlarger).
                .put("enlarger", JSONObject().put("print_exposure_compensation", false))
            if (positive) params.put("io", JSONObject().put("scan_film", true))
            val temp = File(dir, "${file.name}.$token.tmp")
            try {
                engine.session.withLock {
                    engine.exportLut(stockId, paper, cube, SIZE, params)
                }
                val volume = parseCube(cube)
                temp.outputStream().channel.use { it.write(volume.duplicate()) }
                if (!temp.renameTo(file)) {
                    file.delete()
                    temp.renameTo(file)
                }
                volume
            } finally {
                cube.delete()
                temp.delete()
            }
        }

    private fun read(file: File): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(file.length().toInt()).order(ByteOrder.nativeOrder())
        file.inputStream().channel.use { channel ->
            while (buffer.hasRemaining()) if (channel.read(buffer) < 0) break
        }
        buffer.flip()
        return buffer
    }

    companion object {
        const val SIZE = 33
        const val EXPECTED_BYTES = (SIZE * SIZE * SIZE * 3).toLong()
        val HEADROOM_EV = (ln(0.18 * 16.0) / ln(2.0)).toFloat()

        /**
         * Pure file-existence + atomic-write helper for zero-read [ensureExported] semantics,
         * testable on JVM without Android `Context` or `NegsEngine`.
         */
        internal suspend fun ensureExportedFile(
            file: File,
            expectedBytes: Long = EXPECTED_BYTES,
            export: suspend () -> ByteBuffer,
        ): Boolean {
            if (file.length() == expectedBytes) return false
            file.parentFile?.mkdirs()
            val volume = export()
            val temp = File(file.parentFile, "${file.name}.${UUID.randomUUID()}.tmp")
            try {
                temp.outputStream().channel.use { it.write(volume.duplicate().apply { rewind() }) }
                if (!temp.renameTo(file)) {
                    file.delete()
                    temp.renameTo(file)
                }
            } finally {
                temp.delete()
            }
            return true
        }

        /** A .cube file's table (red fastest, as .cube orders it) as RGB8. */
        fun parseCube(file: File): ByteBuffer {
            var size = 0
            var buffer: ByteBuffer? = null
            file.forEachLine { raw ->
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) return@forEachLine
                if (line.startsWith("LUT_3D_SIZE")) {
                    size = line.substringAfter("LUT_3D_SIZE").trim().toInt()
                    require(size in 1..129) { "Invalid LUT_3D_SIZE $size" }
                    buffer = ByteBuffer.allocateDirect(size * size * size * 3).order(ByteOrder.nativeOrder())
                    return@forEachLine
                }
                if (line[0].isLetter()) return@forEachLine
                val out = buffer ?: error("LUT data before LUT_3D_SIZE")
                val parts = line.split(' ', '\t').filter { it.isNotEmpty() }
                check(parts.size >= 3) { "Malformed .cube row: $line" }
                check(out.remaining() >= 3) { "LUT has more than ${size * size * size} entries" }
                for (i in 0 until 3) {
                    out.put((parts[i].toFloat().coerceIn(0f, 1f) * 255f).roundToInt().toByte())
                }
            }
            val out = buffer ?: error("Not a 3D .cube LUT")
            check(out.position() == size * size * size * 3) { "LUT has ${out.position() / 3} entries, expected ${size * size * size}" }
            out.flip()
            return out
        }
    }
}
