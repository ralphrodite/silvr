package app.silvr.film

import android.content.Context
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** spektrafilm's back-reflection halation and in-emulsion scatter, in microns on the film plane. */
class Halation(
    val strength: FloatArray,
    val firstSigmaUm: FloatArray,
    val bounces: Int,
    val bounceDecay: Float,
    val renormalize: Boolean,
    val scatterCoreUm: FloatArray,
    val scatterTailUm: FloatArray,
    val scatterTailWeight: FloatArray,
)

/** spektrafilm's grain model inputs. Particle areas are per layer (red, green, blue sensitive). */
class Grain(
    val particleAreaUm2: Float,
    val particleScale: FloatArray,
    val uniformity: FloatArray,
    val blurPx: Float,
)

internal val FILM_MAKERS = setOf(
    "kodak", "fujifilm", "fuji", "ilford", "agfa", "lomography", "cinestill",
    "rollei", "foma", "harman", "kentmere", "adox", "polaroid", "eastman",
)

/** How each of [FILM_MAKERS] is written, for a stock whose name leaves its maker out. */
private val FILM_MAKER_NAMES = mapOf(
    "kodak" to "Kodak", "fujifilm" to "Fujifilm", "fuji" to "Fuji", "ilford" to "Ilford",
    "agfa" to "Agfa", "lomography" to "Lomography", "cinestill" to "CineStill", "rollei" to "Rollei",
    "foma" to "Foma", "harman" to "Harman", "kentmere" to "Kentmere", "adox" to "Adox",
    "polaroid" to "Polaroid", "eastman" to "Eastman",
)

internal val TUNGSTEN_STOCK_IDS = setOf(
    "cinestill_800t",
    "fujifilm_eterna_500",
    "fujifilm_eterna_vivid_500",
    "kodak_vision3_200t",
    "kodak_vision3_500t",
)

/** Film speeds of four digits, ISO 1000 to 6400 in third stops (any other four-digit number in a name is a catalogue number). */
private val FOUR_DIGIT_SPEEDS = setOf(1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400)

/**
 * Box speeds the name can't give: stocks whose names carry Kodak's catalogue number instead
 * (daylight ratings), FP4 and HP5 (whose number is the emulsion's, not its speed), and
 * LomoChrome's, rated ISO 100 to 400 and named without one.
 */
internal val NAMED_BOX_SPEEDS = mapOf(
    "kodak_aerocolor_2460" to 125,
    "kodak_aerochrome_1443" to 200,
    "kodak_doublex" to 250,
    "kodak_trix" to 200,
    "ilford_fp4_plus" to 125,
    "ilford_hp5_plus" to 400,
    "lomography_lomochrome_metropolis" to 100,
    "lomography_lomochrome_turquoise" to 100,
)

/**
 * A film's box speed from its [id] and display [name] (see [FilmStock.iso]): 800 for "Kodak Portra
 * 800 (Push 1)", 125 for "Kodak Aerocolor IV 2460", 400 when the name gives none.
 */
internal fun boxSpeedOf(id: String, name: String): Int {
    NAMED_BOX_SPEEDS[id]?.let { return it }
    val maker = name.substringBefore(' ')
    val model = (if (' ' in name && maker.lowercase() in FILM_MAKERS) name.substringAfter(' ') else name).replace("(", "").replace(")", "")
    // A suffix of up to two capitals: 800T, 400D, 100F, 160NS, 400H.
    return Regex("""(\d{2,4})[A-Z]{0,2}\b""").findAll(model).map { it.groupValues[1].toInt() }
        .lastOrNull { it >= 25 && (it < 1000 || it in FOUR_DIGIT_SPEEDS) } ?: 400
}

class FilmStock(
    val id: String,
    /** spektrafilm's display name, e.g. "Kodak Portra 800 (Push 1)". */
    val name: String,
    val printName: String,
    val lutFile: String,
    val lutSize: Int,
    val lutColumns: Int,
    /** Exposure the LUT bakes in: source white lands this many stops above 0.18. */
    val stopsAboveMidgray: Float,
    val cine: Boolean,
    /** Slide film, scanned directly rather than printed. */
    val reversal: Boolean,
    val filmFormatMm: Float,
    val halation: Halation,
    val grain: Grain,
    val bw: Boolean = false,
    val tungsten: Boolean = id in TUNGSTEN_STOCK_IDS,
) {
    /** Ships a LUT in the APK; otherwise the viewfinder waits for negs' export. */
    val baked: Boolean get() = lutFile.isNotEmpty()

    private val firstWord: String = name.substringBefore(' ')
    private val hasMaker: Boolean = ' ' in name && firstWord.lowercase() in FILM_MAKERS

    /**
     * The maker: the name's first word ("Kodak Portra 400"), or for a name that leaves it out
     * ("LomoChrome Metropolis") the maker the id starts with (`lomography_…`), else empty.
     */
    val brand: String = if (hasMaker) firstWord else FILM_MAKER_NAMES[id.substringBefore('_')].orEmpty()

    /** Name without the maker prefix when present, e.g. "Portra 800 Push 1" or "Infrared Color creative". */
    val model: String = (if (hasMaker) name.substringAfter(' ') else name).replace("(", "").replace(")", "")

    /**
     * Box speed parsed from the name, e.g. 800 for "Portra 800 (Push 1)", 500 for "Vision3 500T".
     * Stocks named by Kodak's catalogue number ("Aerocolor IV 2460") take theirs from
     * [NAMED_BOX_SPEEDS]; a four-digit number that is no film speed is never read as one.
     */
    val iso: Int = boxSpeedOf(id, name)

    /** Linear gain from a source whose white is 1.0 into the LUT's input domain. */
    val lutInputScale: Float = 1f / (0.18f * Math.pow(2.0, stopsAboveMidgray.toDouble()).toFloat())
}

object FilmLibrary {
    private const val DIR = "luts"

    /**
     * The baked stocks plus every other film negs has. Those get negs' LUT in the
     * viewfinder, their own halation strength, and grain and halation shape from a baked
     * stock of the same kind (the viewfinder's effects are an approximation either way).
     */
    fun withNegs(baked: List<FilmStock>, catalog: app.silvr.engine.NegsCatalog): List<FilmStock> {
        fun template(positive: Boolean) =
            baked.firstOrNull { it.id == if (positive) "fujifilm_provia_100f" else "kodak_portra_400" } ?: baked.first()
        val extra = catalog.profiles.values.filter { p -> !p.paper && baked.none { it.id == p.id } }.map { p ->
            val t = template(p.positive)
            val templateRms = catalog.profiles[t.id]?.granularity?.firstOrNull()?.takeIf { it > 0.0 } ?: REFERENCE_RMS_GRANULARITY
            FilmStock(
                id = p.id,
                name = p.name,
                printName = if (p.positive) "Scanned transparency" else catalog.profiles[catalog.paperFor(p.id)]?.name ?: "",
                lutFile = "",
                lutSize = app.silvr.film.LutCache.SIZE,
                lutColumns = 0,
                stopsAboveMidgray = 4f,
                cine = p.cine,
                reversal = p.positive,
                filmFormatMm = 35f,
                halation = Halation(
                    strength = p.halationStrength ?: t.halation.strength,
                    firstSigmaUm = p.halationFirstSigmaUm ?: t.halation.firstSigmaUm,
                    bounces = t.halation.bounces,
                    bounceDecay = t.halation.bounceDecay,
                    renormalize = t.halation.renormalize,
                    scatterCoreUm = t.halation.scatterCoreUm,
                    scatterTailUm = t.halation.scatterTailUm,
                    scatterTailWeight = t.halation.scatterTailWeight,
                ),
                grain = grainFor(p, t.grain, templateRms),
                bw = p.bw,
                tungsten = p.tungsten || p.id in TUNGSTEN_STOCK_IDS,
            )
        }
        return sorted(baked + extra)
    }

    internal fun grainFor(
        p: app.silvr.engine.NegsCatalog.Profile,
        template: Grain,
        templateRms: Double = REFERENCE_RMS_GRANULARITY,
    ): Grain {
        val baseRms = templateRms.takeIf { it > 0.0 } ?: REFERENCE_RMS_GRANULARITY
        val rms = p.granularity?.takeIf { it.size >= 3 }
        val scales = if (rms != null) {
            val uniformChannels = !p.bw && kotlin.math.abs(rms[0] - rms[1]) < 1e-3 && kotlin.math.abs(rms[1] - rms[2]) < 1e-3
            FloatArray(3) { c ->
                val base = if (uniformChannels) template.particleScale[c] else template.particleScale[0]
                val ratio = (rms[c] / baseRms).toFloat().coerceAtLeast(0.1f)
                base * ratio * ratio
            }
        } else {
            template.particleScale
        }
        return Grain(
            particleAreaUm2 = template.particleAreaUm2,
            particleScale = scales,
            uniformity = p.grainUniformity?.takeIf { it.size >= 3 } ?: template.uniformity,
            blurPx = template.blurPx,
        )
    }

    private const val REFERENCE_RMS_GRANULARITY = 4.5

    /** Negatives, slides, cinema, then black and white; by name within each. */
    fun sorted(stocks: List<FilmStock>): List<FilmStock> = stocks.sortedWith(
        compareBy<FilmStock> {
            when {
                it.bw -> 3
                it.cine -> 2
                it.reversal -> 1
                else -> 0
            }
        }.thenBy { it.name },
    )

    fun load(context: Context): List<FilmStock> {
        val json = context.assets.open("$DIR/manifest.json").bufferedReader().use { it.readText() }
        val array = JSONArray(json)
        return sorted((0 until array.length()).map { parse(array.getJSONObject(it)) })
    }

    /**
     * Decodes a stock's tiled PNG into an RGB8 volume ordered red-fastest, then green, then blue,
     * which is the layout glTexImage3D expects.
     */
    fun lutVolume(context: Context, stock: FilmStock): ByteBuffer {
        val options = BitmapFactory.Options().apply {
            inScaled = false
            inPremultiplied = false
        }
        val bitmap = context.assets.open("$DIR/${stock.lutFile}").use { BitmapFactory.decodeStream(it, null, options) }
            ?: error("Can't decode LUT ${stock.lutFile}")
        val n = stock.lutSize
        val cols = stock.lutColumns
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val volume = ByteBuffer.allocateDirect(n * n * n * 3).order(ByteOrder.nativeOrder())
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
            val x = (b % cols) * n + r
            val y = (b / cols) * n + g
            val argb = pixels[y * bitmap.width + x]
            volume.put((argb shr 16 and 0xFF).toByte())
            volume.put((argb shr 8 and 0xFF).toByte())
            volume.put((argb and 0xFF).toByte())
        }
        bitmap.recycle()
        volume.flip()
        return volume
    }

    private fun parse(o: JSONObject): FilmStock {
        val h = o.getJSONObject("halation")
        val g = o.getJSONObject("grain")
        return FilmStock(
            id = o.getString("id"),
            name = o.getString("name"),
            printName = o.getString("printName"),
            lutFile = o.getString("file"),
            lutSize = o.getInt("size"),
            lutColumns = o.getInt("cols"),
            stopsAboveMidgray = o.getDouble("stopsAboveMidgray").toFloat(),
            cine = o.getString("use") == "cine",
            reversal = o.optString("type") == "positive",
            filmFormatMm = o.getDouble("filmFormatMm").toFloat(),
            halation = Halation(
                strength = h.floats("halation_strength"),
                firstSigmaUm = h.floats("halation_first_sigma_um"),
                bounces = h.getInt("halation_n_bounces"),
                bounceDecay = h.getDouble("halation_bounce_decay").toFloat(),
                renormalize = h.getBoolean("halation_renormalize"),
                scatterCoreUm = h.floats("scatter_core_um"),
                scatterTailUm = h.floats("scatter_tail_um"),
                scatterTailWeight = h.floats("scatter_tail_weight"),
            ),
            grain = Grain(
                particleAreaUm2 = g.getDouble("particle_area_um2").toFloat(),
                particleScale = g.floats("particle_scale"),
                uniformity = g.floats("uniformity"),
                blurPx = g.getDouble("blur").toFloat(),
            ),
        )
    }

    private fun JSONObject.floats(key: String): FloatArray {
        val a = getJSONArray(key)
        return FloatArray(a.length()) { a.getDouble(it).toFloat() }
    }
}
