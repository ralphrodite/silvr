package app.silvr.ui

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Silvr Expressive's design rules (`DESIGN.md`) over every Kotlin file
 * under `app/src/main/java/app/silvr/ui/`, plus WCAG AA contrast for the warm tokens and every
 * film-tinted scheme.
 */
class DesignLintTest {

    private val uiDir: File by lazy {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        listOf(
            File(cwd, "app/src/main/java/app/silvr/ui"),
            File(cwd, "src/main/java/app/silvr/ui"),
            File(cwd.parentFile, "app/src/main/java/app/silvr/ui"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/main/java/app/silvr/ui from $cwd")
    }

    private val resDir: File by lazy {
        File(uiDir.parentFile?.parentFile?.parentFile?.parentFile, "res").also {
            assertTrue("Could not locate app/src/main/res from $uiDir", it.isDirectory)
        }
    }

    /** Every `.kt` file under `ui/`, with its path relative to `ui/` ("Theme.kt", "darkroom/DarkroomChrome.kt"). */
    private fun uiFiles(): List<Pair<String, File>> =
        uiDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it.relativeTo(uiDir).invariantSeparatorsPath to it }
            .sortedBy { it.first }
            .toList()

    private fun stripComments(src: String): String {
        val noBlock = Regex("/\\*[\\s\\S]*?\\*/").replace(src, "")
        return Regex("//[^\\n]*").replace(noBlock, "")
    }

    private fun scan(regex: Regex, allowed: (path: String, line: String) -> Boolean): List<String> {
        val violations = mutableListOf<String>()
        for ((path, file) in uiFiles()) {
            stripComments(file.readText()).lines().forEachIndexed { idx, line ->
                if (regex.containsMatchIn(line) && !allowed(path, line)) violations += "$path:${idx + 1}: ${line.trim()}"
            }
        }
        return violations
    }

    private fun assertNone(message: String, violations: List<String>) =
        assertTrue("$message:\n${violations.joinToString("\n")}", violations.isEmpty())

    // ---- Code rules ---------------------------------------------------------------------------

    @Test
    fun noRawColorHexOutsideThemeAndFilmPalette() = assertNone(
        "Found Color(0x..) outside Theme.kt / FilmPalette.kt",
        scan(Regex("""Color\s*\(\s*0x""")) { path, _ -> path == "Theme.kt" || path == "FilmPalette.kt" },
    )

    @Test
    fun noDropShadowsInUi() = assertNone(
        "Found Modifier.shadow in ui/ (separate layers with the tonal surface steps)",
        scan(Regex("""\.shadow\s*\(""")) { _, _ -> false },
    )

    @Test
    fun noGradientsInUi() = assertNone(
        "Found gradients in ui/ (Silvr Expressive is flat and tonal)",
        scan(Regex("""Brush\.[A-Za-z]*Gradient""")) { _, _ -> false },
    )

    @Test
    fun noRoundedCornerShapeLiteralsOutsideTheme() = assertNone(
        "Found numeric RoundedCornerShape(...) outside Theme.kt (use SilvrShape)",
        scan(Regex("""RoundedCornerShape\s*\(\s*\d""")) { path, _ -> path == "Theme.kt" },
    )

    @Test
    fun dpLiteralsOnlyInThemeAndOnTheFourDpGrid() {
        val dpRegex = Regex("""(?<![A-Za-z0-9_.])(\d+(?:\.\d+)?)\.dp\b""")
        val strokes = setOf("0.5", "1", "2")
        val violations = mutableListOf<String>()
        for ((path, file) in uiFiles()) {
            stripComments(file.readText()).lines().forEachIndexed { idx, line ->
                dpRegex.findAll(line).forEach { m ->
                    val value = m.groupValues[1]
                    val onGrid = value in strokes || value.toIntOrNull()?.let { it % 4 == 0 } == true
                    when {
                        path != "Theme.kt" -> violations += "$path:${idx + 1} raw ${value}.dp (use Space or SilvrSize): ${line.trim()}"
                        !onGrid -> violations += "Theme.kt:${idx + 1} ${value}.dp is off the 4 dp grid: ${line.trim()}"
                    }
                }
            }
        }
        assertNone("Found raw or off-grid .dp literals", violations)
    }

    @Test
    fun noForcedAllCapsInTheKits() = assertNone(
        "Found .uppercase() in ui/expressive/ (the Sentence-Case Rule)",
        scan(Regex("""\.uppercase\s*\(""")) { path, _ -> !path.startsWith("expressive/") },
    )

    @Test
    fun noUnicodeGlyphIconsInUi() = assertNone(
        "Found Unicode triangle/chevron glyph icon in ui/ (use Material Symbols from Symbols.kt)",
        scan(Regex("""["'][▾▸▼▲‹›]["']""")) { _, _ -> false },
    )

    @Test
    fun materialShapesOnlyInKit() = assertNone(
        "Found MaterialShapes, RoundedPolygon or Morph outside ui/expressive/ (keep the shape vocabulary in the kit)",
        scan(Regex("""MaterialShapes\.|RoundedPolygon|\bMorph\(""")) { path, _ -> path.startsWith("expressive/") },
    )

    @Test
    fun photoScreensUseTheMatte() {
        val photoScreens = listOf("ViewerScreen.kt", "EditorScreen.kt")
        val missing = photoScreens.filterNot { name -> File(uiDir, name).readText().contains("SilvrColors.photoMatte") }
        assertNone("Photo screens not on the neutral matte (SilvrColors.photoMatte)", missing)
    }

    @Test
    fun noDarkroomKitLeft() {
        assertTrue("ui/darkroom/ must be deleted", !File(uiDir, "darkroom").exists())
        val legacyRegex = Regex("""\b(ui\.darkroom|DarkroomColors|DarkroomSize|DarkroomShape|darkroomColorScheme|DarkroomScreen|DarkroomTopBar|DarkroomBottomSheet|DarkroomAlertDialog|DarkroomSection|DarkroomRow|DarkroomSwitchRow|DarkroomSelector|DarkroomSelectorRow|DarkroomDestructiveButton|DarkroomPillButton|DarkroomShutter|HistogramSpark|DevelopingBadge)\b""")
        assertNone("Found legacy Darkroom symbols or ui.darkroom imports", scan(legacyRegex) { _, _ -> false })
    }

    @Test
    fun noLegacySpringsOrKitBasicTextLeft() {
        assertTrue("ui/Motion.kt must stay deleted (use MaterialTheme.motionScheme)", !File(uiDir, "Motion.kt").exists())
        assertTrue("ui/Kit.kt must stay deleted (PredictiveBackScreen lives in ui/expressive/)", !File(uiDir, "Kit.kt").exists())
        val legacyMotionRegex = Regex("""\b(Springs\.|PressHighlight)\b""")
        assertNone("Found legacy Springs or PressHighlight in ui/", scan(legacyMotionRegex) { _, _ -> false })
        assertNone("UI files must not shadow Material3 Text", scan(Regex("""\bfun\s+Text\s*\(""")) { _, _ -> false })
    }

    // ---- Colour ---------------------------------------------------------------------------------

    @Test
    fun silvrInkPairsMeetWcagAa() {
        val c = SilvrColors
        val pairs = listOf(
            Triple("onLive on live", c.onLive, c.live),
            Triple("onLiveContainer on liveContainer", c.onLiveContainer, c.liveContainer),
            Triple("onError on error", c.onError, c.error),
            Triple("onErrorContainer on errorContainer", c.onErrorContainer, c.errorContainer),
            Triple("onPhotoMatte on photoMatte", c.onPhotoMatte, c.photoMatte),
            Triple("onPhotoMatteVariant on photoMatte", c.onPhotoMatteVariant, c.photoMatte),
            Triple("onPhotoMatte on photoMatteGlass", c.onPhotoMatte, c.photoMatteGlass),
            Triple("onPhotoMatteVariant on photoMatteGlass", c.onPhotoMatteVariant, c.photoMatteGlass),
            Triple("live on photoMatte", c.live, c.photoMatte),
            Triple("error on photoMatte", c.error, c.photoMatte),
        )
        val failing = pairs.mapNotNull { (name, ink, surface) ->
            val ratio = FilmPalette.contrast(ink, surface)
            if (ratio < 4.5f) "$name ($ratio)" else null
        }
        assertNone("Fixed semantic ink pairs under 4.5:1", failing)
    }

    @Test
    fun photoMatteIsAchromatic() {
        val neutrals = listOf(
            "photoMatte" to SilvrColors.photoMatte,
            "photoMatteGlass" to SilvrColors.photoMatteGlass,
            "onPhotoMatte" to SilvrColors.onPhotoMatte,
            "onPhotoMatteVariant" to SilvrColors.onPhotoMatteVariant,
        )
        val tinted = neutrals.filterNot { (_, c) -> c.red == c.green && c.green == c.blue }
            .map { (name, c) -> "$name (${c.red}, ${c.green}, ${c.blue})" }
        assertNone("The Neutral Matte Rule: the matte and its inks must be R = G = B", tinted)
    }

    @Test
    fun allFilmTintedSchemesMeetWcagAa() {
        val failing = mutableListOf<String>()
        for (theme in (FilmPalette.allThemes + FilmPalette.Default)) {
            val s = silvrColorScheme(theme)
            val surfaces = listOf(
                "surface" to s.surface,
                "surfaceLowest" to s.surfaceContainerLowest,
                "surfaceLow" to s.surfaceContainerLow,
                "surfaceContainer" to s.surfaceContainer,
                "surfaceHigh" to s.surfaceContainerHigh,
                "surfaceHighest" to s.surfaceContainerHighest,
            )
            val checks = buildList {
                for ((name, bg) in surfaces) {
                    add("onSurface on $name" to FilmPalette.contrast(s.onSurface, bg))
                    add("onSurfaceVariant on $name" to FilmPalette.contrast(s.onSurfaceVariant, bg))
                }
                for ((name, bg) in surfaces.take(4)) {
                    add("live on $name" to FilmPalette.contrast(SilvrColors.live, bg))
                    add("error on $name" to FilmPalette.contrast(SilvrColors.error, bg))
                }
                add("onSecondaryContainer on secondaryContainer" to FilmPalette.contrast(s.onSecondaryContainer, s.secondaryContainer))
                add("primary on surface" to FilmPalette.contrast(s.primary, s.surface))
                add("primary on surfaceContainer" to FilmPalette.contrast(s.primary, s.surfaceContainer))
                add("onPrimary on primary" to FilmPalette.contrast(s.onPrimary, s.primary))
                add("onPrimaryContainer on primaryContainer" to FilmPalette.contrast(s.onPrimaryContainer, s.primaryContainer))
            }
            checks.filter { it.second < 4.5f }.forEach { (name, ratio) -> failing += "${theme.code} $name ($ratio)" }
        }
        assertNone("Dynamic film schemes under 4.5:1", failing)
    }

    @Test
    fun bwFilmSchemesAreNeutralGraphiteAndChromaticStocksDiverge() {
        val bwIds = listOf(
            "kodak_trix",
            "kodak_trix400_d76_8min",
            "kodak_tmax_100",
            "kodak_doublex",
            "ilford_hp5_plus",
            "ilford_fp4_plus",
            "ilford_delta_3200",
            "fujifilm_acros_100_ii",
        )
        val tinted = mutableListOf<String>()
        for (id in bwIds) {
            val s = silvrColorScheme(FilmPalette.forId(id, bw = true))
            val neutrals = listOf(
                "surface" to s.surface,
                "surfaceLow" to s.surfaceContainerLow,
                "surfaceContainer" to s.surfaceContainer,
                "surfaceHigh" to s.surfaceContainerHigh,
                "onSurface" to s.onSurface,
                "onSurfaceVariant" to s.onSurfaceVariant,
            )
            for ((role, c) in neutrals) {
                val spread = maxOf(c.red, c.green, c.blue) - minOf(c.red, c.green, c.blue)
                if (spread > 0.02f) tinted += "$id $role spread=$spread"
            }
        }
        assertNone("B&W stocks must generate neutral graphite surfaces", tinted)

        val portra = silvrColorScheme(FilmPalette.forId("kodak_portra_400"))
        val ektachrome = silvrColorScheme(FilmPalette.forId("kodak_ektachrome_100"))
        val fuji = silvrColorScheme(FilmPalette.forId("fujifilm_c200"))
        assertTrue("Portra 400 and Ektachrome 100 surfaces must diverge", portra.surface != ektachrome.surface)
        assertTrue("Portra 400 and Fuji C200 surfaces must diverge", portra.surface != fuji.surface)
        assertTrue("Ektachrome 100 and Fuji C200 onSurface shutters must diverge", ektachrome.onSurface != fuji.onSurface)
    }

    @Test
    fun filmTintStaysApartFromLive() {
        val tooClose = (FilmPalette.allThemes + FilmPalette.Default).mapNotNull { theme ->
            val scheme = silvrColorScheme(theme)
            val distance = FilmPalette.oklabDistance(scheme.primary, SilvrColors.live)
            if (distance < MIN_TINT_TO_LIVE) "${theme.code} (${"%.1f".format(distance)})" else null
        }
        assertNone("Film tints closer than $MIN_TINT_TO_LIVE to the amber live colour (OKLab x100)", tooClose)
    }

    // ---- Type and icons -------------------------------------------------------------------------

    @Test
    fun themeUsesGoogleSansFlexAndMaterialExpressive() {
        val themeText = File(uiDir, "Theme.kt").readText()
        assertTrue("Theme.kt must use MaterialExpressiveTheme", themeText.contains("MaterialExpressiveTheme("))
        assertTrue("Theme.kt must use MotionScheme.expressive()", themeText.contains("MotionScheme.expressive()"))
        assertTrue("Theme.kt must use darkColorScheme", themeText.contains("darkColorScheme("))
        assertTrue("Theme.kt must load R.font.google_sans_flex", themeText.contains("R.font.google_sans_flex"))
        assertTrue("res/font/google_sans_flex.ttf must exist", File(resDir, "font/google_sans_flex.ttf").isFile)
        for (old in listOf("SF-Pro.ttf", "ChakraPetch", "Helvetica", "FontFamily.SansSerif")) {
            assertTrue("Theme.kt must not reference $old", !themeText.contains(old))
        }
    }

    @Test
    fun noAppleSfSymbolsInDrawablesOrRegistry() {
        val sfFiles = File(resDir, "drawable").listFiles()
            ?.filter { it.isFile && it.extension == "xml" }
            ?.filter { val text = it.readText(); text.contains("SF Symbol") || text.contains("SFSymbolsFallback") }
            ?.map { it.name }
            .orEmpty()
        assertNone("Found Apple SF Symbol drawables", sfFiles)

        val symbolsText = File(uiDir, "Symbols.kt").readText()
        assertTrue("Symbols.kt must not reference SFSymbolsFallback", !symbolsText.contains("SFSymbolsFallback"))
        assertTrue("Symbols.kt must not carry appleName", !symbolsText.contains("appleName"))
    }

    @Test
    fun iconsAreMaterialSymbols() {
        val strays = File(resDir, "drawable").listFiles()
            ?.filter { it.isFile && it.name.startsWith("ic_") && it.extension == "xml" && !it.name.startsWith("ic_launcher") }
            ?.filterNot { val text = it.readText(); text.contains("Material Symbols Rounded") && text.contains("Apache License 2.0") }
            ?.map { it.name }
            .orEmpty()
        assertNone("Icons not written by tools/assets/icons/material_symbols.py", strays)
    }

    @Test
    fun oklabDistanceMatchesKnownPairs() {
        // Portra 400's tint against amber, worked out by hand on 2026-12-01 (plan, "Colour").
        val portra = FilmPalette.oklabDistance(Color(0xFFF28842), SilvrColors.live)
        assertTrue("Portra 400 tint to live should be about 9.3, got $portra", portra in 8.8f..9.8f)
        assertTrue("A colour is 0 from itself", FilmPalette.oklabDistance(SilvrColors.live, SilvrColors.live) < 0.001f)
    }
}
