package app.silvr.engine

import org.json.JSONObject
import java.io.File

/**
 * negs' film and paper profiles, as its `catalog` command reports them; [dataDir] adds what
 * the catalog leaves out (whether a stock is a cinema film).
 *
 * The films and print films negs prepared itself from manufacturers' datasheets (catalog
 * `"negs_built": true`, negs 0.18 and later) are left out unless [includeNegsBuilt]: negs'
 * own apps hide them by default as less validated, and Silvr does the same for now.
 */
class NegsCatalog(json: JSONObject, dataDir: File? = null, includeNegsBuilt: Boolean = false) {
    class Profile(
        val id: String,
        val name: String,
        val paper: Boolean,
        val positive: Boolean,
        val bw: Boolean,
        /** The paper the stock is printed on by default. */
        val targetPrint: String?,
        /** The stock's own grain, σ_D × 1000 per channel. */
        val granularity: DoubleArray?,
        /** A motion-picture stock. */
        val cine: Boolean = false,
        val halationStrength: FloatArray? = null,
        val halationFirstSigmaUm: FloatArray? = null,
        /** Grain uniformity per channel. */
        val grainUniformity: FloatArray? = null,
        /** Available development time presets in minutes (B&W stocks). */
        val developmentTimes: List<Double> = emptyList(),
        /** Balanced for ~3200 K tungsten / artificial light (`T` or `BB3200` reference illuminant). */
        val tungsten: Boolean = false,
    )

    val profiles: Map<String, Profile> = buildMap {
        val array = json.getJSONArray("profiles")
        for (i in 0 until array.length()) {
            val p = array.getJSONObject(i)
            if (!includeNegsBuilt && p.optBoolean("negs_built")) continue
            val grainObj = p.optJSONObject("grain")
            val grain = grainObj?.optJSONArray("rms_granularity")
            val uniformity = grainObj?.optJSONArray("uniformity")
            val devTimesJson = p.optJSONArray("development_times")
            val halation = p.optJSONObject("halation")
            val id = p.getString("id")
            val profileText = dataDir?.let { dir ->
                runCatching { File(dir, "profiles/$id.json").readText() }.getOrNull()
            }
            val use = profileText?.let { USE.find(it)?.groupValues?.get(1) }
            val illuminant = profileText?.let { ILLUMINANT.find(it)?.groupValues?.get(1) }
            put(
                p.getString("id"),
                Profile(
                    id = p.getString("id"),
                    name = p.optString("name", p.getString("id")),
                    paper = p.optBoolean("paper"),
                    positive = p.optBoolean("positive"),
                    bw = p.optBoolean("bw"),
                    targetPrint = p.optString("target_print").takeIf { it.isNotEmpty() && it != "null" },
                    granularity = grain?.let { g -> DoubleArray(g.length()) { g.getDouble(it) } },
                    cine = use == "cine",
                    halationStrength = halation?.optJSONArray("halation_strength")?.let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } },
                    halationFirstSigmaUm = halation?.optJSONArray("halation_first_sigma_um")?.let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } },
                    grainUniformity = uniformity?.let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } },
                    developmentTimes = devTimesJson?.let { a -> List(a.length()) { a.getDouble(it) } } ?: emptyList(),
                    tungsten = illuminant == "T" || illuminant == "BB3200",
                ),
            )
        }
    }

    fun paperFor(film: String): String {
        val profile = profiles[film]
        profile?.targetPrint?.takeIf { profiles[it]?.paper == true }?.let { return it }
        if (profile?.bw == true) {
            if (profile.cine && profiles[CINE_BW_DEFAULT_PAPER]?.paper == true) {
                return CINE_BW_DEFAULT_PAPER
            }
            return BW_DEFAULT_PAPER
        }
        if (profile?.cine == true && profiles[CINE_DEFAULT_PAPER]?.paper == true) {
            return CINE_DEFAULT_PAPER
        }
        return DEFAULT_PAPER
    }

    fun positive(film: String) = profiles[film]?.positive == true

    /**
     * The papers the editor offers for [film]: the ones of its kind (colour papers and colour print
     * film for a colour negative, B&W papers for a B&W one), plus [current] when the photo already
     * uses another; by name. None for a slide film, which is scanned, not printed.
     */
    fun papersFor(film: String, current: String? = null): List<Profile> {
        val stock = profiles[film] ?: return emptyList()
        if (stock.positive) return emptyList()
        return profiles.values.filter { it.paper && (it.bw == stock.bw || it.id == current) }.sortedBy { it.name }
    }

    fun granularity(film: String) = profiles[film]?.granularity

    companion object {
        const val DEFAULT_PAPER = "kodak_supra_endura"
        const val BW_DEFAULT_PAPER = "ilford_mgrc_deluxe_grade2"
        const val CINE_DEFAULT_PAPER = "kodak_2383"
        const val CINE_BW_DEFAULT_PAPER = "kodak_2302"
        private val USE = Regex("\"use\"\\s*:\\s*\"(\\w+)\"")
        private val ILLUMINANT = Regex("\"reference_illuminant\"\\s*:\\s*\"([^\"]+)\"")
    }
}
