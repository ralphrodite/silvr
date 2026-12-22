package app.silvr.ui

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import app.silvr.film.FilmStock
import kotlin.math.cbrt
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Film-adaptive chromatic identity for every film stock.
 *
 * Keeps the surrounding workspace neutral obsidian (`#121215` / `#1A1A20`) so
 * frame color judgement stays calibrated, while tinting active controls,
 * canisters, dials, and primary actions to match the loaded emulsion.
 */
@Immutable
data class FilmTheme(
    val code: String,
    val accent: Color,
    val onAccent: Color,
    val canisterLeft: Color,
    val canisterMid: Color,
    val canisterRight: Color,
    val summary: String,
)

object FilmPalette {
    val ObsidianCanvas = Color(0xFF121215)
    private val PureWhite = Color(0xFFFFFFFF)

    val Default = build(
        code = "KP4",
        accent = Color(0xFFF27929),
        canisterLeft = Color(0xFFD8B085),
        canisterMid = Color(0xFFE69142),
        canisterRight = Color(0xFFA84D15),
        summary = "Warm natural skin tones, soft shadow roll-off, paired with Endura darkroom paper.",
    )

    internal val allThemes: Collection<FilmTheme> get() = EXACT.values

    fun forStock(stock: FilmStock?): FilmTheme {
        if (stock == null) return Default
        return forId(
            id = stock.id,
            name = stock.name,
            bw = stock.bw,
            reversal = stock.reversal,
            cine = stock.cine,
            printName = stock.printName,
        )
    }

    fun forId(
        id: String,
        name: String = id,
        bw: Boolean = false,
        reversal: Boolean = false,
        cine: Boolean = false,
        printName: String = "",
    ): FilmTheme {
        EXACT[id]?.let { return it }
        return fallbackFor(id, name, bw, reversal, cine, printName)
    }

    private fun build(
        code: String,
        accent: Color,
        canisterLeft: Color,
        canisterMid: Color,
        canisterRight: Color,
        summary: String,
    ): FilmTheme {
        val onAccent = if (contrast(accent, ObsidianCanvas) >= contrast(accent, PureWhite)) {
            ObsidianCanvas
        } else {
            PureWhite
        }
        return FilmTheme(
            code = code,
            accent = accent,
            onAccent = onAccent,
            canisterLeft = canisterLeft,
            canisterMid = canisterMid,
            canisterRight = canisterRight,
            summary = summary,
        )
    }

    private fun fallbackFor(
        id: String,
        name: String,
        bw: Boolean,
        reversal: Boolean,
        cine: Boolean,
        printName: String,
    ): FilmTheme {
        val code = deriveCode(id, name)
        val paperNote = if (printName.isNotBlank()) " Printed via $printName." else ""
        return when {
            bw -> build(
                code = code,
                accent = Color(0xFFD8D6D0),
                canisterLeft = Color(0xFFAEB1B8),
                canisterMid = Color(0xFF6B6E75),
                canisterRight = Color(0xFF2B2D32),
                summary = "Classic silver-gelatin monochrome curve with structured grain.$paperNote",
            )
            cine -> build(
                code = code,
                accent = Color(0xFF6BB4FF),
                canisterLeft = Color(0xFF96AAC0),
                canisterMid = Color(0xFF4F6F92),
                canisterRight = Color(0xFF233346),
                summary = "Motion-picture color negative with wide highlight latitude.$paperNote",
            )
            reversal -> build(
                code = code,
                accent = Color(0xFF5FA8FF),
                canisterLeft = Color(0xFFB5CAE3),
                canisterMid = Color(0xFF547EB0),
                canisterRight = Color(0xFF264062),
                summary = "Crisp positive reversal slide film with rich micro-contrast.$paperNote",
            )
            id.startsWith("fuji") -> build(
                code = code,
                accent = Color(0xFF4DD98A),
                canisterLeft = Color(0xFF96CBB0),
                canisterMid = Color(0xFF2F8456),
                canisterRight = Color(0xFF154028),
                summary = "Signature cool greens and clean tonal separation.$paperNote",
            )
            else -> build(
                code = code,
                accent = Color(0xFFF08C36),
                canisterLeft = Color(0xFFDFB880),
                canisterMid = Color(0xFFD48134),
                canisterRight = Color(0xFF7D4115),
                summary = "Balanced daylight color negative emulsion with organic grain.$paperNote",
            )
        }
    }

    private fun deriveCode(id: String, name: String): String {
        val clean = name.uppercase()
            .replace("KODAK", "K")
            .replace("FUJIFILM", "F")
            .replace("ILFORD", "I")
            .replace("AGFA", "A")
            .replace("CINESTILL", "C")
            .replace("LOMOGRAPHY", "L")
            .replace("LOMOCHROME", "LM")
            .replace("HARMAN", "H")
            .replace("FOTUFILM", "IR")
        val tokens = clean.split(Regex("[^A-Z0-9]+")).filter { it.isNotEmpty() }
        val letters = tokens.firstOrNull()?.take(2) ?: id.take(2).uppercase()
        val digits = tokens.drop(1).firstOrNull { it.any(Char::isDigit) }?.take(2)
            ?: tokens.drop(1).firstOrNull()?.take(2).orEmpty()
        return (letters + digits).take(4).ifEmpty { "FLM" }
    }

    /** WCAG relative contrast ratio between two opaque colors. */
    internal fun contrast(a: Color, b: Color): Float {
        val l1 = a.luminance()
        val l2 = b.luminance()
        val hi = max(l1, l2) + 0.05f
        val lo = min(l1, l2) + 0.05f
        return hi / lo
    }

    /** Perceptual distance between two colours: Euclidean in OKLab, times 100 (about 1 = just visible). */
    internal fun oklabDistance(a: Color, b: Color): Float {
        val x = oklab(a)
        val y = oklab(b)
        return (100 * sqrt((x[0] - y[0]).pow(2) + (x[1] - y[1]).pow(2) + (x[2] - y[2]).pow(2))).toFloat()
    }

    /**
     * Generates a Material 3 dark tonal colour at perceptual lightness [lightness] (0..1) and
     * target chroma [targetChroma] matching [seed]'s OKLab hue. Chroma scales down cleanly for
     * near-achromatic seeds (B&W stocks) so monochrome films yield pure neutral graphite.
     */
    internal fun tonalColor(seed: Color, lightness: Float, targetChroma: Float): Color {
        val lab = oklab(seed)
        val seedChroma = sqrt(lab[1] * lab[1] + lab[2] * lab[2])
        val scale = (seedChroma / 0.09).coerceIn(0.0, 1.0)
        val a = if (seedChroma > 1e-6) (lab[1] / seedChroma) * targetChroma * scale else 0.0
        val b = if (seedChroma > 1e-6) (lab[2] / seedChroma) * targetChroma * scale else 0.0
        return oklabToColor(lightness.toDouble(), a, b)
    }

    private fun linear(c: Float): Double = if (c <= 0.04045f) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)

    private fun srgb(c: Double): Float {
        val clamped = c.coerceIn(0.0, 1.0)
        return (if (clamped <= 0.0031308) 12.92 * clamped else 1.055 * clamped.pow(1.0 / 2.4) - 0.055).toFloat()
    }

    private fun oklab(color: Color): DoubleArray {
        val r = linear(color.red)
        val g = linear(color.green)
        val b = linear(color.blue)
        val l = cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)
        val m = cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)
        val s = cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)
        return doubleArrayOf(
            0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s,
            1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s,
            0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s,
        )
    }

    private fun oklabToColor(L: Double, a: Double, b: Double): Color {
        val l_ = L + 0.3963377774 * a + 0.2158037573 * b
        val m_ = L - 0.1055613458 * a - 0.0638541728 * b
        val s_ = L - 0.0894841775 * a - 1.2914855480 * b
        val l = l_ * l_ * l_
        val m = m_ * m_ * m_
        val s = s_ * s_ * s_
        val r = +4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s
        val g = -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s
        val bl = -0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s
        return Color(red = srgb(r), green = srgb(g), blue = srgb(bl), alpha = 1f)
    }

    private val EXACT: Map<String, FilmTheme> = mapOf(
        // Kodak Portra
        "kodak_portra_400" to Default,
        "kodak_portra_160" to build(
            code = "KP1",
            accent = Color(0xFFE8A670),
            canisterLeft = Color(0xFFE0C2AA),
            canisterMid = Color(0xFFC98B5A),
            canisterRight = Color(0xFF7A4929),
            summary = "Fine-grain portrait negative with delicate warm sandstone tones and open shadows.",
        ),
        "kodak_portra_800" to build(
            code = "KP8",
            accent = Color(0xFFF2AE3C),
            canisterLeft = Color(0xFFDFBE76),
            canisterMid = Color(0xFFD18A26),
            canisterRight = Color(0xFF7D4B12),
            summary = "High-speed low-light portrait negative with rich amber highlights.",
        ),
        "kodak_portra_800_push1" to build(
            code = "P8+1",
            accent = Color(0xFFF49D37),
            canisterLeft = Color(0xFFDCB46E),
            canisterMid = Color(0xFFCC7D20),
            canisterRight = Color(0xFF783E0E),
            summary = "Portra 800 pushed +1 stop for punchier contrast and expressive grain.",
        ),
        "kodak_portra_800_push2" to build(
            code = "P8+2",
            accent = Color(0xFFF58838),
            canisterLeft = Color(0xFFD7A568),
            canisterMid = Color(0xFFC56B1E),
            canisterRight = Color(0xFF70320C),
            summary = "Portra 800 pushed +2 stops with deep shadows and pronounced amber punch.",
        ),

        // Kodak Consumer & Vivid
        "kodak_gold_200" to build(
            code = "KG2",
            accent = Color(0xFFF2C13A),
            canisterLeft = Color(0xFFEAD074),
            canisterMid = Color(0xFFD29B22),
            canisterRight = Color(0xFF7A530B),
            summary = "Nostalgic golden-hour warmth with glowing yellows and gentle contrast.",
        ),
        "kodak_ultramax_400" to build(
            code = "UM4",
            accent = Color(0xFFF28E36),
            canisterLeft = Color(0xFFE5A760),
            canisterMid = Color(0xFFDF6F22),
            canisterRight = Color(0xFF8A350C),
            summary = "Punchy everyday 400-speed color negative with vibrant blues and reds.",
        ),
        "kodak_ektar_100" to build(
            code = "EK1",
            accent = Color(0xFFFF6542),
            canisterLeft = Color(0xFFE58C75),
            canisterMid = Color(0xFFC93C28),
            canisterRight = Color(0xFF6B180E),
            summary = "Ultra-vivid commercial landscape negative with deep vermilion saturation.",
        ),
        "kodak_kodacolor_100" to build(
            code = "KC1",
            accent = Color(0xFFEBA94A),
            canisterLeft = Color(0xFFE2C382),
            canisterMid = Color(0xFFC78532),
            canisterRight = Color(0xFF6D4211),
            summary = "Classic consumer negative with balanced sunny rendering and soft grain.",
        ),
        "kodak_aerocolor_2460" to build(
            code = "AC2",
            accent = Color(0xFFEB8D54),
            canisterLeft = Color(0xFFDFB095),
            canisterMid = Color(0xFFC26940),
            canisterRight = Color(0xFF632D19),
            summary = "Maskless aerial emulsion with translucent reds and clean highlight separation.",
        ),

        // Kodak Reversal / Slide
        "kodak_ektachrome_100" to build(
            code = "KE1",
            accent = Color(0xFF5FA8FF),
            canisterLeft = Color(0xFFB6CCE6),
            canisterMid = Color(0xFF5982B5),
            canisterRight = Color(0xFF294469),
            summary = "Razor-sharp daylight reversal slide with cool neutral whites and crisp blues.",
        ),
        "kodak_kodachrome_25" to build(
            code = "K25",
            accent = Color(0xFFF07C48),
            canisterLeft = Color(0xFFDED2BA),
            canisterMid = Color(0xFFC76038),
            canisterRight = Color(0xFF6A2916),
            summary = "Ultra-fine archival slide film with iconic sculpted reds and neutral skies.",
        ),
        "kodak_kodachrome_64" to build(
            code = "K64",
            accent = Color(0xFFF28E49),
            canisterLeft = Color(0xFFE0CEB2),
            canisterMid = Color(0xFFC96B32),
            canisterRight = Color(0xFF6D3314),
            summary = "Documentary color slide legend with punchy contrast and warm amber earths.",
        ),
        "kodak_kodachrome_200" to build(
            code = "K200",
            accent = Color(0xFFF09D46),
            canisterLeft = Color(0xFFDCC3A3),
            canisterMid = Color(0xFFBF7430),
            canisterRight = Color(0xFF683913),
            summary = "High-speed grainy Kodachrome with gritty texture and rich shadow density.",
        ),

        // Kodak Cinema
        "kodak_vision3_50d" to build(
            code = "V50D",
            accent = Color(0xFFF0B44A),
            canisterLeft = Color(0xFFB5ABA0),
            canisterMid = Color(0xFF8C7346),
            canisterRight = Color(0xFF42341D),
            summary = "Fine-grain daylight motion picture stock with clean roll-off in harsh sun.",
        ),
        "kodak_vision3_250d" to build(
            code = "V25D",
            accent = Color(0xFFEB9E42),
            canisterLeft = Color(0xFFA8A095),
            canisterMid = Color(0xFF8A6736),
            canisterRight = Color(0xFF412D14),
            summary = "Versatile cinema daylight emulsion with rich midtones and wide latitude.",
        ),
        "kodak_vision3_200t" to build(
            code = "V20T",
            accent = Color(0xFF6BB8FF),
            canisterLeft = Color(0xFF9EB3C8),
            canisterMid = Color(0xFF4F7297),
            canisterRight = Color(0xFF22354A),
            summary = "Balanced tungsten cinema negative yielding cool teal-blue night scenes.",
        ),
        "kodak_vision3_500t" to build(
            code = "V50T",
            accent = Color(0xFF70A8FF),
            canisterLeft = Color(0xFF94A7C2),
            canisterMid = Color(0xFF4A6794),
            canisterRight = Color(0xFF1F2F49),
            summary = "Low-light tungsten motion picture negative with crisp cyan shadow bias.",
        ),
        "kodak_verita_200d" to build(
            code = "VR2",
            accent = Color(0xFFEAA450),
            canisterLeft = Color(0xFFC2B39C),
            canisterMid = Color(0xFF8C6B42),
            canisterRight = Color(0xFF42301A),
            summary = "Experimental cinema daylight print profile with subtle vintage patina.",
        ),

        // CineStill
        "cinestill_800t" to build(
            code = "CS8",
            accent = Color(0xFFFF6E40),
            canisterLeft = Color(0xFF8C8F98),
            canisterMid = Color(0xFF9E3A2B),
            canisterRight = Color(0xFF3E1612),
            summary = "Tungsten night stock stripped of remjet for signature crimson-amber highlight halation.",
        ),
        "cinestill_400d" to build(
            code = "CS4",
            accent = Color(0xFFF29C4B),
            canisterLeft = Color(0xFFA2A0A5),
            canisterMid = Color(0xFFB3692C),
            canisterRight = Color(0xFF4B2A10),
            summary = "Daylight dynamic color film with subtle red glow around speculars.",
        ),

        // Fujifilm Color Negative
        "fujifilm_c200" to build(
            code = "FC2",
            accent = Color(0xFF46DC8B),
            canisterLeft = Color(0xFF9ED4B6),
            canisterMid = Color(0xFF2E8557),
            canisterRight = Color(0xFF143E27),
            summary = "Fresh green-emerald daylight negative with crisp skin neutrality.",
        ),
        "fujifilm_superia_200" to build(
            code = "FS2",
            accent = Color(0xFF4CD693),
            canisterLeft = Color(0xFF98CEB4),
            canisterMid = Color(0xFF2D7D59),
            canisterRight = Color(0xFF143C29),
            summary = "Fourth-layer consumer film tuned for mixed indoor fluorescent light.",
        ),
        "fujifilm_xtra_400" to build(
            code = "FX4",
            accent = Color(0xFF63E098),
            canisterLeft = Color(0xFFA6D9BE),
            canisterMid = Color(0xFF34915E),
            canisterRight = Color(0xFF16422A),
            summary = "Punchy 400-speed street stock with cool shadow depth and lively foliage.",
        ),
        "fujifilm_pro_400h" to build(
            code = "FP4H",
            accent = Color(0xFF56D4C2),
            canisterLeft = Color(0xFFBCE0DA),
            canisterMid = Color(0xFF449D91),
            canisterRight = Color(0xFF1D4B45),
            summary = "Airy pastel portrait film with luminous overexposure headroom and mint-cyan greens.",
        ),
        "fujifilm_pro_160ns" to build(
            code = "FP1",
            accent = Color(0xFF5FD4B2),
            canisterLeft = Color(0xFFC2E2D8),
            canisterMid = Color(0xFF459A81),
            canisterRight = Color(0xFF1E483C),
            summary = "Silky studio negative delivering restrained saturation and smooth skin gradations.",
        ),
        "fujifilm_reala_100" to build(
            code = "FR1",
            accent = Color(0xFF5ED49C),
            canisterLeft = Color(0xFFB1D8C4),
            canisterMid = Color(0xFF3E8B67),
            canisterRight = Color(0xFF1B412E),
            summary = "Ultra-accurate four-emulsion daylight stock with true-to-life tonal balance.",
        ),
        "fujifilm_reala_500d" to build(
            code = "FR5",
            accent = Color(0xFF60CEAA),
            canisterLeft = Color(0xFFAECFC5),
            canisterMid = Color(0xFF42816D),
            canisterRight = Color(0xFF1D3B32),
            summary = "Clean daylight cinema emulsion balancing cool greens and neutral skin.",
        ),
        "fujifilm_eterna_500" to build(
            code = "FE5",
            accent = Color(0xFF6DC4A4),
            canisterLeft = Color(0xFFA2BFB5),
            canisterMid = Color(0xFF4B7968),
            canisterRight = Color(0xFF213830),
            summary = "Low-contrast cinema stock with muted highlights built for expressive grading.",
        ),
        "fujifilm_eterna_vivid_500" to build(
            code = "FEV",
            accent = Color(0xFF4ED99F),
            canisterLeft = Color(0xFF9ACBB8),
            canisterMid = Color(0xFF358A69),
            canisterRight = Color(0xFF164030),
            summary = "Rich dramatic cinema color with deeper blacks and vivid emerald greens.",
        ),
        "fujifilm_f64d" to build(
            code = "F64D",
            accent = Color(0xFF72C99E),
            canisterLeft = Color(0xFFA8C6B7),
            canisterMid = Color(0xFF4A7E65),
            canisterRight = Color(0xFF203A2E),
            summary = "Fine-grain Fuji daylight cinema stock with crisp edge acutance.",
        ),

        // Fujifilm Slide
        "fujifilm_provia_100f" to build(
            code = "PR1",
            accent = Color(0xFF5DC6EC),
            canisterLeft = Color(0xFFBAD4DF),
            canisterMid = Color(0xFF4B849E),
            canisterRight = Color(0xFF223F4E),
            summary = "Neutral reference daylight transparency film with icy clarity and pure whites.",
        ),
        "fujifilm_velvia_100" to build(
            code = "FV1",
            accent = Color(0xFFEB749D),
            canisterLeft = Color(0xFFD293AB),
            canisterMid = Color(0xFFA1375F),
            canisterRight = Color(0xFF4A1529),
            summary = "Deeply saturated landscape transparency with luminous magentas and inky blacks.",
        ),
        "fujifilm_velvia_50" to build(
            code = "FV5",
            accent = Color(0xFFED6C96),
            canisterLeft = Color(0xFFD68DA5),
            canisterMid = Color(0xFFA82D56),
            canisterRight = Color(0xFF4E1126),
            summary = "The classic 50-ASA landscape slide with dramatic contrast and jewel tones.",
        ),
        "fujifilm_astia_100f" to build(
            code = "FA1",
            accent = Color(0xFFE69F8A),
            canisterLeft = Color(0xFFDFC4BD),
            canisterMid = Color(0xFFA86B5D),
            canisterRight = Color(0xFF4D2922),
            summary = "Portrait slide film with forgiving dynamic range and warm champagne highlights.",
        ),

        // Agfa
        "agfa_agfachrome_50" to build(
            code = "AG5",
            accent = Color(0xFFEE8246),
            canisterLeft = Color(0xFFD8D0C8),
            canisterMid = Color(0xFFC25E32),
            canisterRight = Color(0xFF662916),
            summary = "Archival 50-speed European slide film with distinct warm earth palettes.",
        ),
        "agfa_agfachrome_100" to build(
            code = "AG1",
            accent = Color(0xFFF09048),
            canisterLeft = Color(0xFFD4C9BE),
            canisterMid = Color(0xFFBF6730),
            canisterRight = Color(0xFF632D13),
            summary = "Vintage Agfa reversal film with subtle teal blues and warm copper reds.",
        ),
        "agfa_agfachrome_200" to build(
            code = "AG2",
            accent = Color(0xFFEC9D4D),
            canisterLeft = Color(0xFFD1C2B4),
            canisterMid = Color(0xFFBA7032),
            canisterRight = Color(0xFF5D3214),
            summary = "Textured 200-speed European slide film with classic magazine tone.",
        ),

        // Specialty / Harman / Lomography / Infrared
        "harman_phoenix_200" to build(
            code = "HP2",
            accent = Color(0xFFF57E45),
            canisterLeft = Color(0xFFC9B7B3),
            canisterMid = Color(0xFFB5492B),
            canisterRight = Color(0xFF4F1B12),
            summary = "Experimental C-41 emulsion with fiery orange highlights and bold shadow bite.",
        ),
        "lomography_color_100" to build(
            code = "LC1",
            accent = Color(0xFFF28E46),
            canisterLeft = Color(0xFFE0C4AC),
            canisterMid = Color(0xFFC76D34),
            canisterRight = Color(0xFF683316),
            summary = "Sunny Lomography color negative with vivid contrast and playful punch.",
        ),
        "lomography_lomochrome_metropolis" to build(
            code = "LMM",
            accent = Color(0xFFC9BA5B),
            canisterLeft = Color(0xFFB5B29A),
            canisterMid = Color(0xFF7B7440),
            canisterRight = Color(0xFF39351B),
            summary = "Architectural desaturated palette with olive midtones and crisp highlights.",
        ),
        "lomography_lomochrome_turquoise" to build(
            code = "LMT",
            accent = Color(0xFF42DFDF),
            canisterLeft = Color(0xFF9FD9DA),
            canisterMid = Color(0xFF288B8E),
            canisterRight = Color(0xFF114042),
            summary = "Color-shifted negative turning warm skies into deep electric aqua and cobalt.",
        ),
        "kodak_aerochrome_1443" to build(
            code = "IR4",
            accent = Color(0xFFF666A2),
            canisterLeft = Color(0xFFD6A0B8),
            canisterMid = Color(0xFFB5326B),
            canisterRight = Color(0xFF56122F),
            summary = "False-color infrared reconnaissance reversal mapping foliage to vivid crimson-rose.",
        ),
        "fotufilm_infrared_color" to build(
            code = "IR1",
            accent = Color(0xFFF76898),
            canisterLeft = Color(0xFFD49FB1),
            canisterMid = Color(0xFFB4305E),
            canisterRight = Color(0xFF551129),
            summary = "Creative color-infrared emulsion shifting greens toward incandescent magenta.",
        ),

        // B&W Monochrome Silver-Gelatin Stocks
        "kodak_trix" to build(
            code = "TX4",
            accent = Color(0xFFE2E0DA),
            canisterLeft = Color(0xFFBABCB8),
            canisterMid = Color(0xFF6D706E),
            canisterRight = Color(0xFF2A2C2B),
            summary = "Iconic 400-speed photojournalism B&W with gritty cubic grain and deep blacks.",
        ),
        "kodak_trix400_d76_8min" to build(
            code = "TXD",
            accent = Color(0xFFDAD7D0),
            canisterLeft = Color(0xFFB2B0A9),
            canisterMid = Color(0xFF66655F),
            canisterRight = Color(0xFF292825),
            summary = "Tri-X 400 developed in D-76 (8 min) for silky silver midtones and classic snap.",
        ),
        "kodak_tmax_100" to build(
            code = "TM1",
            accent = Color(0xFFD4D8DE),
            canisterLeft = Color(0xFFB7BDC7),
            canisterMid = Color(0xFF68707A),
            canisterRight = Color(0xFF282D34),
            summary = "Tabular-grain studio B&W delivering razor-sharp detail and long tonal scale.",
        ),
        "kodak_doublex" to build(
            code = "DX2",
            accent = Color(0xFFCFD4DA),
            canisterLeft = Color(0xFFAEB4BD),
            canisterMid = Color(0xFF5D646E),
            canisterRight = Color(0xFF24282E),
            summary = "Motion-picture panchromatic 5222 monochrome with silver noir highlights.",
        ),
        "ilford_hp5_plus" to build(
            code = "HP5",
            accent = Color(0xFFDDDBD6),
            canisterLeft = Color(0xFFBCBAB4),
            canisterMid = Color(0xFF696B6D),
            canisterRight = Color(0xFF282A2C),
            summary = "Flexible documentary 400-ASA monochrome with smooth midtone curves.",
        ),
        "ilford_fp4_plus" to build(
            code = "FP4",
            accent = Color(0xFFD6D3C9),
            canisterLeft = Color(0xFFB9B5AA),
            canisterMid = Color(0xFF68655E),
            canisterRight = Color(0xFF292824),
            summary = "Medium-speed fine-grain landscape B&W with subtle warm cream highlights.",
        ),
        "ilford_delta_3200" to build(
            code = "D32",
            accent = Color(0xFFE6E4DF),
            canisterLeft = Color(0xFFC2C0BC),
            canisterMid = Color(0xFF5E5F63),
            canisterRight = Color(0xFF222326),
            summary = "Nocturnal high-speed emulsion with atmospheric grain and moody shadow fade.",
        ),
        "fujifilm_acros_100_ii" to build(
            code = "AC1",
            accent = Color(0xFFDAE0E4),
            canisterLeft = Color(0xFFB7C2C7),
            canisterMid = Color(0xFF5F6D73),
            canisterRight = Color(0xFF242C30),
            summary = "Orthopanchromatic fine-grain monochrome with crisp micro-contrast and luminous skies.",
        ),
    )

    val ArchivalPaperBg = Color(0xFFF4F1EA)
    val ArchivalPaperFg = Color(0xFF141518)
    val ArchivalPaperMuted = Color(0xFF63666F)
}
