package app.silvr.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.IntOffset
import app.silvr.camera.TimerMode
import app.silvr.capture.Roll
import app.silvr.film.FilmFormat
import app.silvr.film.FilmStock
import app.silvr.gl.FocusAssistMode
import app.silvr.gl.LumaMeterMode
import app.silvr.glass.GlassCorners
import app.silvr.glass.GlassScope
import app.silvr.glass.LocalGlassConfig
import app.silvr.glass.adaptiveGlass
import app.silvr.settings.Aspect
import app.silvr.settings.ExportColorSpace
import app.silvr.settings.GlassEffectMode
import app.silvr.settings.ShutterVoice
import app.silvr.settings.SilvrSettings
import app.silvr.ui.expressive.GlassActionListItem
import app.silvr.ui.expressive.GlassListDivider
import app.silvr.ui.expressive.GlassPickerListItem
import app.silvr.ui.expressive.GlassSettingsSection
import app.silvr.ui.expressive.GlassSettingsTopBar
import app.silvr.ui.expressive.GlassSwitchListItem
import app.silvr.ui.expressive.ListGroup
import app.silvr.ui.expressive.ListRow
import app.silvr.ui.expressive.SilvrDestructiveButton
import app.silvr.ui.expressive.SilvrDialog
import app.silvr.ui.expressive.SilvrSheet
import app.silvr.ui.expressive.SilvrWavyLinearProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// SG1 Settings screen: nested MaterialGlass GlassScopes (floating glass top bar refracting
// scrolling glass section cards) paired with built-in Compose M3 ListItem, DropdownMenu, and Switch.

private fun CaptureMode.note(): String = when (this) {
    // CameraController.hdrBurstPlan: 0, 0 and −2 EV; in low light 0, 0, 0 and −2 EV.
    CaptureMode.Hdr -> "Three frames, one 2 stops darker to keep highlights (four in low light), merged and developed with the film."
    CaptureMode.Night -> "Frames aligned and merged for cleaner night and indoor shots."
    CaptureMode.Raw -> "One RAW frame: the fastest, with more noise in low light."
    CaptureMode.Jpeg -> "Starts from the camera's JPEG."
}

private fun GlassEffectMode.note(): String = when (this) {
    GlassEffectMode.Full -> "Live liquid-glass refraction and blur across the viewfinder and darkroom."
    GlassEffectMode.StillOnly -> "Smoked glass over the live viewfinder and video playback for smoother preview and lower heat; full glass on still screens."
    GlassEffectMode.Reduced -> "High-contrast smoked surfaces everywhere instead of live refraction and blur."
}

@Composable
fun SettingsScreen(
    settings: SilvrSettings,
    haptics: Haptics,
    onChange: ((SilvrSettings) -> SilvrSettings) -> Unit,
    onBack: () -> Unit,
    roll: Roll,
    stocks: List<FilmStock> = emptyList(),
    defaultStock: FilmStock? = null,
    onRawFiles: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var pickingStyle by remember { mutableStateOf(false) }
    val activeStyle = stocks.firstOrNull { it.id == settings.stockId } ?: defaultStock
    var usage by remember { mutableStateOf<Roll.Usage?>(null) }
    var freed by remember { mutableStateOf<Long?>(null) }
    var confirmPurgeOld by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { usage = withContext(Dispatchers.IO) { roll.usage() } }
    val u = usage
    val reducedMotion = rememberReducedMotion()
    val slideDistance = with(LocalDensity.current) { Space.x16.roundToPx() }
    val slideSpec = if (reducedMotion) snap<IntOffset>() else MaterialTheme.motionScheme.defaultSpatialSpec()
    val fadeSpec = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.fastEffectsSpec()
    var lastActiveStyle by remember { mutableStateOf(activeStyle) }
    if (activeStyle != null) lastActiveStyle = activeStyle

    Box(Modifier.fillMaxSize()) {
        SettingsContent(
            settings = settings,
            activeStyle = activeStyle,
            stocksAvailable = stocks.isNotEmpty(),
            usage = u,
            freed = freed,
            onChange = onChange,
            onPickStyle = { pickingStyle = true },
            onRawFiles = onRawFiles,
            onPurgeOld = { confirmPurgeOld = true },
            onBack = onBack,
        )
        AnimatedVisibility(
            visible = pickingStyle && activeStyle != null && stocks.isNotEmpty(),
            enter = if (reducedMotion) fadeIn(fadeSpec) else slideInHorizontally(slideSpec) { slideDistance } + fadeIn(fadeSpec),
            exit = if (reducedMotion) fadeOut(fadeSpec) else slideOutHorizontally(slideSpec) { slideDistance } + fadeOut(fadeSpec),
            modifier = Modifier.fillMaxSize(),
        ) {
            val currentStyle = activeStyle ?: lastActiveStyle
            if (currentStyle != null && stocks.isNotEmpty()) {
                StyleSheet(
                    stocks = stocks,
                    current = currentStyle,
                    settings = settings,
                    haptics = haptics,
                    onPick = { picked -> onChange { it.copy(stockId = picked.id) } },
                    onChange = onChange,
                    onDismiss = { pickingStyle = false },
                )
            }
        }
        if (confirmPurgeOld && u != null && u.oldRawShots > 0) {
            SilvrDialog(
                title = "Purge old RAW files?",
                message = "Deletes ${u.oldRawShots} RAW ${if (u.oldRawShots == 1) "file" else "files"} (${formatBytes(u.oldRawBytes)}) over 30 days old. Gallery photos stay; RAW HDR shots can't be edited again.",
                confirmLabel = "Purge",
                onConfirm = {
                    confirmPurgeOld = false
                    scope.launch {
                        freed = withContext(Dispatchers.IO) { roll.removeOldRaws() }
                        usage = withContext(Dispatchers.IO) { roll.usage() }
                    }
                },
                onDismiss = { confirmPurgeOld = false },
                dismissLabel = "Cancel",
                destructive = true,
            )
        }
    }
}

@Composable
internal fun SettingsContent(
    settings: SilvrSettings,
    activeStyle: FilmStock?,
    stocksAvailable: Boolean,
    usage: Roll.Usage?,
    freed: Long?,
    onChange: ((SilvrSettings) -> SilvrSettings) -> Unit,
    onPickStyle: () -> Unit,
    onRawFiles: () -> Unit,
    onPurgeOld: () -> Unit,
    onBack: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val glassConfig = LocalGlassConfig.current
    var showLicenses by remember { mutableStateOf(false) }

    // Outer GlassScope hosts the floating GlassSettingsTopBar so scrolling cards genuinely refract
    // through the Back button and Settings pill; inner GlassScope renders optical glass section cards.
    GlassScope(
        modifier = Modifier
            .fillMaxSize()
            .background(SilvrColors.photoMatte),
        appearance = SilvrGlass.StillAppearance,
        config = glassConfig,
    ) {
        Box(Modifier.fillMaxSize()) {
            GlassScope(
                modifier = Modifier
                    .fillMaxSize()
                    .background(SilvrColors.photoMatte),
                appearance = SilvrGlass.SettingsCardAppearance,
                config = glassConfig,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .padding(
                            top = SilvrSize.GlassSettingsTopOffset,
                            bottom = Space.x8,
                            start = Space.x4,
                            end = Space.x4,
                        ),
                    verticalArrangement = Arrangement.spacedBy(Space.x5),
                ) {
                    StorageSummaryCard(
                        usage = usage,
                        freed = freed,
                        onRawFiles = onRawFiles,
                    )

                    val mode = captureModeOf(settings)
                    GlassSettingsSection(title = "Capture") {
                        GlassPickerListItem(
                            title = "Capture mode",
                            options = CaptureMode.entries,
                            selected = mode,
                            label = { it.label },
                            onSelect = { m -> onChange { it.withCaptureMode(m) } },
                            description = mode.note(),
                            optionNote = { it.note() },
                        )
                        GlassListDivider()
                        GlassPickerListItem(
                            title = "Self-timer",
                            options = TimerMode.entries,
                            selected = settings.timerMode,
                            label = ::timerLabel,
                            onSelect = { t -> onChange { it.copy(timerMode = t) } },
                        )
                        GlassListDivider()
                        GlassPickerListItem(
                            title = "Frame ratio",
                            options = Aspect.entries,
                            selected = settings.aspect,
                            label = { it.label },
                            onSelect = { a -> onChange { it.copy(aspect = a) } },
                        )
                        GlassListDivider()
                        GlassPickerListItem(
                            title = "Film format",
                            options = FilmFormat.entries,
                            selected = settings.filmFormat,
                            label = { it.label },
                            onSelect = { f -> onChange { it.copy(filmFormat = f) } },
                            description = "Smaller formats enlarge grain and halation; larger formats refine them.",
                        )
                    }

                    val hasStylePicker = activeStyle != null && stocksAvailable
                    GlassSettingsSection(title = "Film") {
                        if (hasStylePicker) {
                            GlassActionListItem(
                                title = "Default film",
                                value = activeStyle.label,
                                valueColor = scheme.primary,
                                description = activeStyle.brand.ifEmpty { null },
                                leading = Symbol.FilmRoll,
                                onClick = onPickStyle,
                            )
                            GlassListDivider()
                        }
                        GlassSwitchListItem(
                            title = "Lock EV and white balance",
                            checked = settings.lockBalancesAcrossStocks,
                            onCheckedChange = { v ->
                                onChange { it.copy(lockBalancesAcrossStocks = v, exposureEv = if (v) it.exposureEv else 0f) }
                            },
                            description = "Keeps them when you change film.",
                            leading = Symbol.Lock,
                        )
                        GlassListDivider()
                        GlassSwitchListItem(
                            title = "Film advisor",
                            checked = settings.stockAdvisor,
                            onCheckedChange = { v -> onChange { it.copy(stockAdvisor = v) } },
                            description = "Suggests films for the light, faces and contrast in view.",
                            leading = Symbol.Advice,
                        )
                    }

                    GlassSettingsSection(title = "Viewfinder") {
                        GlassPickerListItem(
                            title = "Exposure meter",
                            options = LumaMeterMode.entries,
                            selected = settings.lumaMeter,
                            label = ::meterLabel,
                            onSelect = { m -> onChange { it.copy(lumaMeter = m) } },
                            description = "Histogram graph, or histogram plus highlight zebra stripes.",
                        )
                        GlassListDivider()
                        GlassSwitchListItem(
                            title = "Focus peaking",
                            checked = settings.focusAssist.showPeaking,
                            onCheckedChange = { on ->
                                onChange { it.copy(focusAssist = if (on) FocusAssistMode.Peaking else FocusAssistMode.Off) }
                            },
                            description = "Highlights sharp edges briefly while you tap to focus.",
                        )
                        GlassListDivider()
                        GlassSwitchListItem(
                            title = "Grid and level",
                            checked = settings.grid,
                            onCheckedChange = { v -> onChange { it.copy(grid = v) } },
                            description = "Thirds lines and a level line over the viewfinder.",
                            leading = Symbol.GridOn,
                        )
                        GlassListDivider()
                        GlassPickerListItem(
                            title = "Glass effects",
                            options = GlassEffectMode.entries,
                            selected = settings.glassEffectMode,
                            label = { it.label },
                            onSelect = { m -> onChange { it.copy(glassEffectMode = m) } },
                            description = settings.glassEffectMode.note(),
                            optionNote = { it.note() },
                        )
                    }

                    GlassSettingsSection(title = "Saving") {
                        GlassPickerListItem(
                            title = "Colour space",
                            options = ExportColorSpace.entries,
                            selected = settings.exportColorSpace,
                            label = { it.label },
                            onSelect = { c -> onChange { it.copy(exportColorSpace = c) } },
                            description = "Display P3 keeps more colour on screens that show it.",
                        )
                        GlassListDivider()
                        GlassSwitchListItem(
                            title = "Keep camera JPEG",
                            checked = settings.keepOriginal,
                            onCheckedChange = { v -> onChange { it.copy(keepOriginal = v) } },
                            description = "Saves the photo without film beside the developed one.",
                        )
                    }

                    // Shutter sound and mechanical haptic feedback.
                    GlassSettingsSection(title = "Sound and touch") {
                        GlassSwitchListItem(
                            title = "Shutter sound",
                            checked = settings.shutterSound,
                            onCheckedChange = { v -> onChange { it.copy(shutterSound = v) } },
                            leading = Symbol.Sound,
                        )
                        GlassListDivider()
                        GlassPickerListItem(
                            title = "Shutter feel",
                            options = ShutterVoice.entries,
                            selected = settings.shutterVoice,
                            label = { it.label },
                            onSelect = { v -> onChange { it.copy(shutterVoice = v) } },
                            description = "Film camera adds format-specific mechanical haptics (and custom recordings when bundled in assets/sounds); Android uses the system click.",
                        )
                        GlassListDivider()
                        GlassSwitchListItem(
                            title = "Wind on after each shot",
                            checked = settings.filmWind,
                            onCheckedChange = { v -> onChange { it.copy(filmWind = v) } },
                            description = "Tactile film advance after each shot (with wind audio when bundled). Film camera mode only.",
                        )
                        GlassListDivider()
                        GlassSwitchListItem(
                            title = "Haptic feedback",
                            checked = settings.haptics,
                            onCheckedChange = { v -> onChange { it.copy(haptics = v) } },
                            leading = Symbol.Vibration,
                        )
                    }

                    val hasOldRaws = usage != null && usage.oldRawShots > 0
                    GlassSettingsSection(title = "Storage") {
                        GlassActionListItem(
                            title = "RAW archive",
                            description = "Kept RAWs let you edit and save shots again. Gallery photos are never touched.",
                            value = when {
                                usage == null -> null
                                usage.shots == 0 -> "Empty"
                                else -> "Open"
                            },
                            valueColor = scheme.primary,
                            leading = Symbol.Storage,
                            onClick = if (usage != null && usage.shots > 0) onRawFiles else null,
                        )
                        if (hasOldRaws) {
                            GlassListDivider()
                            GlassActionListItem(
                                title = "RAWs over 30 days old",
                                description = "${usage.oldRawShots} shot${if (usage.oldRawShots == 1) "" else "s"}, ${formatBytes(usage.oldRawBytes)}. Their gallery photos stay; RAW HDR shots can't be edited again.",
                                trailing = {
                                    SilvrDestructiveButton(
                                        label = "Purge",
                                        onClick = onPurgeOld,
                                        contentDescription = "Purge ${usage.oldRawShots} RAWs over 30 days old (${formatBytes(usage.oldRawBytes)})",
                                    )
                                },
                            )
                        }
                    }

                    GlassSettingsSection(title = "Controls") {
                        GlassActionListItem(
                            title = "Viewfinder",
                            description = "Tap to focus, pinch to zoom, drag up or down for EV, hold to compare without film.",
                        )
                        GlassListDivider()
                        GlassActionListItem(
                            title = "Controls & exposure",
                            description = "Tap the mode pill at top centre for Exposure, Mode, Format, Ratio, White balance, Timer, Grid and Meter. Flash and Settings sit beside it.",
                        )
                    }

                    GlassSettingsSection(title = "About") {
                        GlassActionListItem(
                            title = "Open-source licenses",
                            value = "GPL-3.0",
                            valueColor = scheme.primary,
                            description = "Silvr 0.1.0 · negs film engine, spektrafilm, MaterialGlass, rawler, Google Sans Flex, Material Symbols.",
                            leading = Symbol.Info,
                            onClick = { showLicenses = true },
                        )
                    }
                }
            }

            GlassSettingsTopBar(
                title = "Settings",
                onBack = onBack,
                modifier = Modifier.align(Alignment.TopCenter),
            )
        }
    }

    if (showLicenses) {
        LicensesSheet(onDismiss = { showLicenses = false })
    }
}

private data class LicenseNotice(val name: String, val license: String, val detail: String)

private val openSourceNotices = listOf(
    LicenseNotice("Silvr", "GPL-3.0-only", "Android film camera and darkroom editor."),
    LicenseNotice("negs film engine", "GPL-3.0-only", "Spectral film emulation engine by Noah Haasis, Andrea Volpato (spektrafilm), turbasvin, and yosoyelchris."),
    LicenseNotice("rawler", "LGPL-2.1", "DNG and camera RAW decoder from dnglab."),
    LicenseNotice("MaterialGlass", "MIT", "Optical AGSL liquid-glass shader and Material 3 Expressive glass components by Rikin Marfatia (Copyright © 2026)."),
    LicenseNotice("Film profiles & spectral tables", "CC BY-SA 4.0", "spektrafilm, vkdt (Johannes Hanatos), Fotufilm (MUAStudio Inc.), Athanor (Alchemy Color), and viewfinder LUTs."),
    LicenseNotice("Film borders", "MIT · CC BY-SA 4.0", "120 border from romnn/film-borders (MIT); 35 mm strip from Wikimedia Commons (CC BY-SA 4.0)."),
    LicenseNotice("Google Sans Flex & Barlow Condensed", "SIL OFL 1.1", "UI variable typeface and 35 mm edge-print font."),
    LicenseNotice("Material Symbols Rounded", "Apache-2.0", "System iconography by Google."),
    LicenseNotice("AndroidX, Compose, Media3 & Rust crates", "Apache-2.0 · MIT", "Core platform, UI, playback, and native engine libraries."),
)

@Composable
private fun LicensesSheet(onDismiss: () -> Unit) {
    SilvrSheet(
        title = "Open-source licenses",
        note = "v0.1.0",
        onDismiss = onDismiss,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(bottom = Space.x4),
        ) {
            ListGroup(count = openSourceNotices.size) { index, shape ->
                val item = openSourceNotices[index]
                ListRow(
                    title = item.name,
                    shape = shape,
                    value = item.license,
                    description = item.detail,
                )
            }
        }
    }
}

@Composable
private fun StorageSummaryCard(
    usage: Roll.Usage?,
    freed: Long?,
    onRawFiles: () -> Unit,
) {
    val haptics = LocalHaptics.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .adaptiveGlass(
                corners = GlassCorners(SilvrGlass.CornerCardLarge),
                tint = SilvrColors.photoMatteGlass.copy(alpha = SilvrGlass.TintAlphaGlassCard),
                appearance = SilvrGlass.SettingsCardAppearance,
            )
            .padding(Space.x5),
        verticalArrangement = Arrangement.spacedBy(Space.x3),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("Roll archive", color = SilvrColors.onPhotoMatteVariant, style = MaterialTheme.typography.labelMedium)
            if (usage != null && usage.shots > 0) {
                Surface(
                    shape = SilvrShape.Full,
                    color = Color.White.copy(alpha = SilvrGlass.TintAlphaGlassPill),
                    border = BorderStroke(Space.StateStroke, Color.White.copy(alpha = SilvrGlass.HairlineAlpha)),
                    modifier = Modifier.clickable(onClickLabel = "Open RAW archive") {
                        haptics?.tick()
                        onRawFiles()
                    },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = Space.x3, vertical = Space.x1),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.x1),
                    ) {
                        Text(
                            text = "RAW files",
                            style = MaterialTheme.typography.labelMedium,
                            color = SilvrColors.onPhotoMatte,
                        )
                        Icon(
                            painterResource(Symbol.ChevronForward.res),
                            contentDescription = null,
                            tint = SilvrColors.onPhotoMatteVariant,
                            modifier = Modifier.size(SilvrSize.IconCheckSmall),
                        )
                    }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                usage?.let { "${it.shots} ${if (it.shots == 1) "shot" else "shots"}" } ?: "Measuring…",
                color = SilvrColors.onPhotoMatte,
                style = Silvr.tabular.large,
            )
            Text(
                usage?.let { formatBytes(it.bytes) } ?: "–",
                color = SilvrColors.onPhotoMatteVariant,
                style = Silvr.tabular.large,
            )
        }
        if (usage == null) {
            SilvrWavyLinearProgress()
        } else if (usage.oldRawShots > 0 && usage.bytes > 0L) {
            val oldShare = (usage.oldRawBytes.toFloat() / usage.bytes).coerceIn(0.08f, 1f)
            SilvrWavyLinearProgress(
                progress = { oldShare },
                color = SilvrColors.live,
            )
        }
        Text(
            when {
                freed != null -> "Freed ${formatBytes(freed)}"
                usage == null -> "Checking storage usage…"
                usage.oldRawShots > 0 -> "${formatBytes(usage.oldRawBytes)} in RAWs over 30 days old"
                else -> "No RAWs over 30 days old"
            },
            color = if (usage != null && usage.oldRawShots > 0 && freed == null) SilvrColors.live else SilvrColors.onPhotoMatteVariant,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/** "820 MB", "2.4 GB". */
fun formatBytes(bytes: Long): String =
    if (bytes >= 1_000_000_000L) "%.1f GB".format(bytes / 1e9) else "${(bytes / 1_000_000L).coerceAtLeast(if (bytes > 0) 1 else 0)} MB"
