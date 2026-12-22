package app.silvr.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import app.silvr.engine.NegsCatalog
import app.silvr.film.EditPreset
import app.silvr.film.EditorSceneAnalysis
import app.silvr.film.RecipeCodec
import app.silvr.film.StockAdvice
import app.silvr.film.UserRecipe
import app.silvr.ui.expressive.ListGroup
import app.silvr.ui.expressive.ListRow
import app.silvr.ui.expressive.SilvrDialog
import app.silvr.ui.expressive.SilvrSheet
import app.silvr.ui.expressive.StatusDot
import app.silvr.ui.expressive.SwitchRow
import java.util.Locale

// Silvr Expressive editor sheets (docs/plan-ui-rebuild-m3-expressive.md, Phase D):
// print paper, looks & recipes, save look, and scene-based film advisor built on ui/expressive/.

/** Print paper picker for negative films: Auto ([autoPaper]) or any of [papers]. */
@Composable
internal fun PaperSheet(
    papers: List<NegsCatalog.Profile>,
    current: String?,
    autoPaper: String?,
    onPick: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val primary = MaterialTheme.colorScheme.primary
    SilvrSheet("Print paper", onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = SilvrSize.SheetMaxHeight)
                .verticalScroll(rememberScrollState())
                .padding(bottom = Space.x4),
        ) {
            ListGroup(count = papers.size + 1) { index, shape ->
                if (index == 0) {
                    ListRow(
                        title = "Auto",
                        shape = shape,
                        description = autoPaper?.let { "Matched paper for this film: $it" },
                        value = if (current == null) "In use" else null,
                        valueColor = primary,
                        onClick = { onPick(null) },
                    )
                } else {
                    val paper = papers[index - 1]
                    ListRow(
                        title = paper.shortName(),
                        shape = shape,
                        value = if (current == paper.id) "In use" else null,
                        valueColor = primary,
                        onClick = { onPick(paper.id) },
                    )
                }
            }
        }
    }
}

/**
 * Looks sheet: keep-balance switch, saved looks (tap to apply, Delete with confirmation dialog),
 * built-in presets, and recipe actions (save, copy, paste, start over).
 */
@Composable
internal fun LooksSheet(
    keepBalance: Boolean,
    onKeepBalance: (Boolean) -> Unit,
    saved: List<UserRecipe>,
    presets: List<EditPreset>,
    catalog: NegsCatalog,
    onApplySaved: (UserRecipe) -> Unit,
    onDeleteSaved: (UserRecipe) -> Unit,
    onApplyPreset: (EditPreset) -> Unit,
    onSaveLook: () -> Unit,
    onCopy: () -> Unit,
    onPaste: () -> Unit,
    canStartOver: Boolean,
    onStartOver: () -> Unit,
    onDismiss: () -> Unit,
) {
    var pendingDeleteLook by remember { mutableStateOf<UserRecipe?>(null) }
    SilvrSheet("Looks", onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = SilvrSize.SheetMaxHeight)
                .verticalScroll(rememberScrollState())
                .padding(bottom = Space.x4),
            verticalArrangement = Arrangement.spacedBy(Space.x2),
        ) {
            ListGroup(count = 1) { _, shape ->
                SwitchRow(
                    title = "Keep exposure and warmth",
                    checked = keepBalance,
                    onCheckedChange = onKeepBalance,
                    shape = shape,
                    description = "Looks and films leave your exposure and white balance as they are.",
                )
            }
            if (saved.isNotEmpty()) {
                ListGroup(count = saved.size, title = "Your looks") { index, shape ->
                    val look = saved[index]
                    ListRow(
                        title = look.name,
                        shape = shape,
                        description = "${catalog.profiles[look.recipe.film]?.name ?: look.recipe.film} · ${formatEv(look.recipe.rating)} EV",
                        onClick = { onApplySaved(look) },
                        trailing = {
                            TextButton(
                                onClick = { pendingDeleteLook = look },
                                colors = ButtonDefaults.textButtonColors(contentColor = SilvrColors.error),
                                modifier = Modifier
                                    .defaultMinSize(minHeight = SilvrSize.TouchTarget)
                                    .semantics { contentDescription = "Delete ${look.name}" },
                            ) {
                                Text("Delete", style = MaterialTheme.typography.labelLarge)
                            }
                        },
                    )
                }
            }
            ListGroup(count = presets.size, title = "Presets") { index, shape ->
                val preset = presets[index]
                ListRow(
                    title = preset.label,
                    shape = shape,
                    description = preset.summary,
                    onClick = { onApplyPreset(preset) },
                )
            }
            ListGroup(count = 4, title = "Recipe") { index, shape ->
                when (index) {
                    0 -> ListRow(
                        title = "Save this look",
                        shape = shape,
                        description = "Keeps the film, tone, grain and print balance under a name.",
                        onClick = onSaveLook,
                    )
                    1 -> ListRow(
                        title = "Copy recipe",
                        shape = shape,
                        description = "As text, to paste on another photo or phone.",
                        onClick = onCopy,
                    )
                    2 -> ListRow(
                        title = "Paste recipe",
                        shape = shape,
                        description = "From text you copied.",
                        onClick = onPaste,
                    )
                    else -> ListRow(
                        title = "Start over",
                        shape = shape,
                        description = if (canStartOver) "Back to the photo as it was shot. Undo brings the edits back." else "Nothing to undo yet.",
                        onClick = if (canStartOver) onStartOver else null,
                    )
                }
            }
        }
    }
    pendingDeleteLook?.let { doomed ->
        SilvrDialog(
            title = "Delete \"${doomed.name}\"?",
            message = "This saved look will be permanently removed.",
            onDismiss = { pendingDeleteLook = null },
            confirmLabel = "Delete",
            onConfirm = {
                pendingDeleteLook = null
                onDeleteSaved(doomed)
            },
            destructive = true,
        )
    }
}

/** Names the current look before saving it to Looks. */
@Composable
internal fun SaveRecipeDialog(
    initialName: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    val reducedMotion = rememberReducedMotion()
    var name by remember { mutableStateOf(initialName) }
    SilvrSheet("Save look", onDismiss) {
        Text(
            "Saves this film, tone, grain and print balance to Looks.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
        OutlinedTextField(
            value = name,
            onValueChange = { if (it.length <= RecipeCodec.MAX_NAME_LENGTH) name = it },
            singleLine = true,
            label = { Text("Look name") },
            shape = SilvrShape.Medium,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "Look name" },
        )
        Button(
            onClick = { onSave(name) },
            enabled = name.isNotBlank(),
            shapes = ButtonDefaults.shapes(
                shape = SilvrShape.Full,
                pressedShape = if (reducedMotion) SilvrShape.Full else SilvrShape.Medium,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = SilvrSize.ButtonHeight)
                .padding(bottom = Space.x4)
                .semantics { contentDescription = "Save the look" },
        ) {
            Text("Save look", style = MaterialTheme.typography.labelLarge)
        }
    }
}

/**
 * Maps [advice], [advisorOpen], and the user's [passiveHintsEnabled] (`Settings -> Film advisor`)
 * preference into Editor UI state: turning off the setting hides passive strip markers, warning
 * banner, and warning indicator, while still allowing the user to open the advisor sheet on demand.
 */
internal data class EditorAdvisorPresentation(
    val canOpen: Boolean,
    val recommendedIds: Set<String>,
    val passiveWarning: String?,
    val adviseLedOn: Boolean,
)

internal fun resolveEditorAdvisorPresentation(
    advice: StockAdvice?,
    advisorOpen: Boolean,
    passiveHintsEnabled: Boolean,
): EditorAdvisorPresentation {
    if (advice == null) {
        return EditorAdvisorPresentation(
            canOpen = false,
            recommendedIds = emptySet(),
            passiveWarning = null,
            adviseLedOn = false,
        )
    }
    val passiveWarning = if (passiveHintsEnabled) advice.activeWarning else null
    val recommendedIds = if (passiveHintsEnabled) advice.picks.mapTo(hashSetOf()) { it.stock.id } else emptySet()
    return EditorAdvisorPresentation(
        canOpen = true,
        recommendedIds = recommendedIds,
        passiveWarning = passiveWarning,
        adviseLedOn = advisorOpen || passiveWarning != null,
    )
}

/**
 * Scene-based Film Advisor sheet: clean telemetry summary (condition, confidence, EV100, ambient
 * Kelvin, dynamic range, faces, and any film warning) followed by three recommended stocks to
 * apply with one tap.
 */
@Composable
internal fun AdvisorSheet(
    analysis: EditorSceneAnalysis,
    advice: StockAdvice,
    currentFilmId: String,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    SilvrSheet("Film advisor", onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = SilvrSize.SheetMaxHeight)
                .verticalScroll(rememberScrollState())
                .padding(bottom = Space.x4),
            verticalArrangement = Arrangement.spacedBy(Space.x3),
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = SilvrShape.LargeIncreased,
                color = scheme.surfaceContainerHigh,
            ) {
                Column(Modifier.padding(Space.x4), verticalArrangement = Arrangement.spacedBy(Space.x3)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Surface(
                            shape = SilvrShape.Full,
                            color = scheme.primaryContainer,
                        ) {
                            val conditionLabel = advice.condition.label
                                .split(" · ")
                                .joinToString(" · ") { part -> part.trim().lowercase().replaceFirstChar { it.uppercase() } }
                            Text(
                                conditionLabel,
                                Modifier.padding(horizontal = Space.x3, vertical = Space.x1),
                                color = scheme.onPrimaryContainer,
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                        Text(
                            advice.confidence.label,
                            color = scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(Space.x4),
                    ) {
                        TelemetryStat("EV100", "%.1f".format(Locale.US, advice.ev100), "Exposure value %.1f".format(Locale.US, advice.ev100))
                        advice.kelvin?.let { kelvin ->
                            TelemetryStat("Light", "${kelvin}K", "$kelvin Kelvin")
                        }
                        TelemetryStat("Range", "%.1f EV".format(Locale.US, analysis.inputs.dynamicRangeEv), "Dynamic range %.1f stops".format(Locale.US, analysis.inputs.dynamicRangeEv))
                        if (analysis.inputs.faceCount > 0) {
                            val faces = analysis.inputs.faceCount
                            TelemetryStat("Faces", faces.toString(), if (faces == 1) "1 face" else "$faces faces")
                        }
                    }
                    val warning = advice.activeWarning
                    if (warning != null) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = SilvrShape.Medium,
                            color = SilvrColors.liveContainer,
                        ) {
                            Row(
                                Modifier.padding(horizontal = Space.x3, vertical = Space.x2),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Space.x2),
                            ) {
                                StatusDot(live = true)
                                Text(
                                    warning,
                                    color = SilvrColors.onLiveContainer,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    } else {
                        Text(
                            if (advice.currentIsStrongMatch) "Current film fits this scene." else "Suggested stocks for this light.",
                            color = scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }

            ListGroup(count = advice.picks.size, title = "Recommended films") { index, shape ->
                val pick = advice.picks[index]
                val stock = pick.stock
                val theme = remember(stock.id) {
                    FilmPalette.forId(id = stock.id, name = stock.name, bw = stock.bw, reversal = stock.reversal, cine = stock.cine)
                }
                val detail = buildList {
                    add(pick.reason)
                    add(stock.process())
                    if (!pick.reason.contains("ISO", ignoreCase = true)) add("ISO ${stock.iso}")
                }.joinToString(" · ")
                ListRow(
                    title = stock.name,
                    shape = shape,
                    description = detail,
                    value = if (stock.id == currentFilmId) "In use" else null,
                    valueColor = scheme.primary,
                    leadingContent = {
                        Box(
                            Modifier
                                .size(SilvrSize.SwatchLarge)
                                .clip(SilvrShape.Full)
                                .background(theme.accent),
                        )
                    },
                    onClick = { onPick(stock.id) },
                )
            }

            val sourceNote = if (analysis.refinedWithPixels) {
                analysis.source.label
            } else {
                "${analysis.source.label} (refining tone…)"
            }
            Text(
                sourceNote,
                color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun TelemetryStat(label: String, value: String, description: String) {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.semantics(mergeDescendants = true) { contentDescription = description }) {
        Text(label, color = scheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
        Text(value, color = scheme.onSurface, style = Silvr.tabular.medium)
    }
}
