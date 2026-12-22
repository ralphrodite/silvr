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
import kotlin.math.ln
import kotlin.math.roundToInt

/** A film look as a 3D LUT: RGB8, red fastest, then green, then blue. [key] names what made it. */
class Lut(val key: String, val size: Int, val volume: ByteBuffer)

/**
 * The live viewfinder's LUTs. A stock with a baked LUT shows it at once; negs then exports
 * the stock's colour and tone on its paper (no grain or halation: the viewfinder adds its
 * own), which matches what develops, and covers every negs stock. Exports are cached, so
 * each film and paper is made once.
 */
class LutCache(
    private val context: Context,
    private val engine: NegsEngine,
    private val catalog: suspend () -> NegsCatalog,
) {
    // v3: authentic per-stock target print papers replace uniform kodak_supra_endura.
    private val dir = File(context.filesDir, "luts-negs-v3").apply {
        mkdirs()
        File(context.filesDir, "luts-negs-v2").deleteRecursively()
        File(context.filesDir, "luts-negs").deleteRecursively()
    }
    private val exportLock = Mutex()

    /** The LUT shipped in the APK, if the stock has one. */
    fun baked(stock: FilmStock): Lut? =
        if (stock.baked) Lut("baked:${stock.id}", stock.lutSize, FilmLibrary.lutVolume(context, stock)) else null

    /** negs' LUT for [stock] if it was exported before, without asking the engine. */
    suspend fun cachedNegs(stock: FilmStock): Lut? {
        val paper = catalog().paperFor(stock.id)
        val file = File(dir, "${stock.id}__$paper.rgb")
        return if (file.length() == (SIZE * SIZE * SIZE * 3).toLong()) Lut("negs:${stock.id}:$paper", SIZE, read(file)) else null
    }

    /** negs' LUT for [stock] on its paper, exported on first use. */
    suspend fun negs(stock: FilmStock): Lut {
        val catalog = catalog()
        val paper = catalog.paperFor(stock.id)
        val key = "negs:${stock.id}:$paper"
        val file = File(dir, "${stock.id}__$paper.rgb")
        val bytes = SIZE * SIZE * SIZE * 3
        if (file.length() == bytes.toLong()) return Lut(key, SIZE, read(file))

        return exportLock.withLock {
            if (file.length() == bytes.toLong()) return@withLock Lut(key, SIZE, read(file))
            val token = UUID.randomUUID().toString()
            val cube = File(engine.scratch, "lut-${stock.id}-$token.cube")
            // Baked LUTs take linear light where 1.0 is 4 stops over middle grey; negs' LUT takes
            // sRGB with white at 1.0, so expose it up to match: 0.18 × 2⁴ = 2.88.
            val params = JSONObject()
                .put("camera", JSONObject().put("exposure_compensation_ev", HEADROOM_EV.toDouble()))
                // Or the print would cancel the headroom exposure (see Recipe.enlarger).
                .put("enlarger", JSONObject().put("print_exposure_compensation", false))
            if (catalog.positive(stock.id)) params.put("io", JSONObject().put("scan_film", true))
            val temp = File(dir, "${file.name}.$token.tmp")
            try {
                engine.session.withLock {
                    engine.exportLut(stock.id, paper, cube, SIZE, params)
                }
                val volume = parseCube(cube)
                temp.outputStream().channel.use { it.write(volume.duplicate()) }
                if (!temp.renameTo(file)) {
                    file.delete()
                    temp.renameTo(file)
                }
                Lut(key, SIZE, volume)
            } finally {
                cube.delete()
                temp.delete()
            }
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
        val HEADROOM_EV = (ln(0.18 * 16.0) / ln(2.0)).toFloat()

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
