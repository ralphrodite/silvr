package app.silvr.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import app.silvr.capture.ContactSheetOptions
import app.silvr.capture.ContactSheetPaper
import app.silvr.capture.RollEntry
import app.silvr.engine.NegsCatalog
import app.silvr.film.UserRecipe
import app.silvr.ui.expressive.ChoiceRow
import app.silvr.ui.expressive.ConnectedChoice
import app.silvr.ui.expressive.ListGroup
import app.silvr.ui.expressive.ListRow
import app.silvr.ui.expressive.SilvrSheet
import app.silvr.ui.expressive.SwitchRow
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

// Batch actions on the film roll as Silvr Expressive bottom sheets (docs/plan-ui-rebuild-m3-expressive.md,
// phase 4): applying a look and printing/sharing a contact sheet.

@Composable
internal fun ApplyLookModal(
    targetCount: Int,
    lastEditedEntry: RollEntry?,
    savedLooks: List<UserRecipe>,
    presetLooks: List<UserRecipe>,
    catalog: NegsCatalog?,
    onPickLook: (UserRecipe) -> Unit,
    onDismiss: () -> Unit,
    skippedClips: Int = 0,
) {
    fun filmName(id: String) = catalog?.profiles?.get(id)?.name ?: id
    val countNote = if (targetCount == 1) "1 photo" else "$targetCount photos"
    SilvrSheet(title = "Apply look", onDismiss = onDismiss, note = countNote) {
        Column(verticalArrangement = Arrangement.spacedBy(Space.x1)) {
            clipSkipNote(skippedClips)?.let { skipText ->
                Text(
                    skipText,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            Text(
                "Crop and framing stay as they are.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = SilvrSize.SheetMaxHeight)
                .verticalScroll(rememberScrollState())
                .padding(bottom = Space.x4),
            verticalArrangement = Arrangement.spacedBy(Space.x2),
        ) {
            lastEditedEntry?.let { entry ->
                val recipe = entry.info.recipe
                ListGroup(count = 1) { _, shape ->
                    ListRow(
                        title = "Copy last edited look",
                        shape = shape,
                        description = "${filmName(entry.filmId)} · ${formatEv(recipe.rating)} EV · warmth ${recipe.printWarmth.roundToInt()}",
                        leading = Symbol.Style,
                        onClick = { onPickLook(UserRecipe(id = "copy_last", name = "Copy last edited look", recipe = recipe)) },
                    )
                }
            }
            if (savedLooks.isNotEmpty()) {
                ListGroup(count = savedLooks.size, title = "Your looks") { index, shape ->
                    val look = savedLooks[index]
                    ListRow(
                        title = look.name,
                        shape = shape,
                        description = "${filmName(look.recipe.film)} · ${formatEv(look.recipe.rating)} EV",
                        onClick = { onPickLook(look) },
                    )
                }
            }
            if (presetLooks.isNotEmpty()) {
                ListGroup(count = presetLooks.size, title = "Darkroom presets") { index, shape ->
                    val look = presetLooks[index]
                    ListRow(
                        title = look.name,
                        shape = shape,
                        description = filmName(look.recipe.film),
                        onClick = { onPickLook(look) },
                    )
                }
            }
        }
    }
}

@Composable
internal fun ContactSheetModal(
    entries: List<RollEntry>,
    catalog: NegsCatalog?,
    revisions: Map<String, Int>,
    initialPaper: ContactSheetPaper,
    onPaperChanged: (ContactSheetPaper) -> Unit,
    onExport: suspend (ContactSheetOptions, shareAfter: Boolean) -> Unit,
    onDismiss: () -> Unit,
    skippedClips: Int = 0,
) {
    val scope = rememberCoroutineScope()
    val defaultTitle = remember(entries) {
        entries.firstOrNull()?.let { "${formatDay(it.info.takenAt)} roll" } ?: "Silvr contact sheet"
    }
    var title by remember(entries) { mutableStateOf(defaultTitle) }
    var paper by remember(initialPaper) { mutableStateOf(initialPaper) }
    var columns by remember { mutableIntStateOf(3) }
    var showNotes by remember { mutableStateOf(true) }
    var exporting by remember { mutableStateOf(false) }

    val dark = paper == ContactSheetPaper.Darkroom
    val sheetBg = if (dark) SilvrColors.photoMatte else FilmPalette.ArchivalPaperBg
    val sheetFg = if (dark) SilvrColors.onPhotoMatte else FilmPalette.ArchivalPaperFg
    val sheetMuted = if (dark) SilvrColors.onPhotoMatteVariant else FilmPalette.ArchivalPaperMuted

    fun export(share: Boolean) {
        if (exporting) return
        exporting = true
        val opts = ContactSheetOptions(title = title, paper = paper, columns = columns, showNotes = showNotes)
        scope.launch {
            try {
                onExport(opts, share)
            } finally {
                exporting = false
            }
        }
    }

    val sheetNote = if (exporting) {
        "Printing…"
    } else {
        "${entries.size} ${if (entries.size == 1) "frame" else "frames"}"
    }
    SilvrSheet(
        title = "Contact sheet",
        onDismiss = onDismiss,
        note = sheetNote,
        dismissEnabled = !exporting,
    ) {
        clipSkipNote(skippedClips)?.let { skipText ->
            Text(
                skipText,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium,
            )
        }
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = SilvrSize.SheetMaxHeight)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Space.x4),
        ) {
            // Live miniature proof of up to twelve frames as they will export.
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = SilvrSize.ProofMaxHeight)
                    .clip(SilvrShape.Medium)
                    .background(sheetBg)
                    .verticalScroll(rememberScrollState())
                    .padding(Space.x3)
                    .semantics(mergeDescendants = true) { contentDescription = "Proof of ${entries.size} frames, $columns across" },
                verticalArrangement = Arrangement.spacedBy(Space.x2),
            ) {
                Text(
                    title.trim().ifEmpty { "Silvr contact sheet" },
                    color = sheetFg,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                entries.take(12).chunked(columns).forEachIndexed { r, row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.x1)) {
                        for (c in 0 until columns) {
                            val item = row.getOrNull(c)
                            if (item == null) {
                                Spacer(Modifier.weight(1f))
                                continue
                            }
                            val profile = catalog?.profiles?.get(item.filmId)
                            val theme = FilmPalette.forId(
                                id = item.filmId,
                                name = profile?.name ?: item.filmId,
                                bw = profile?.bw == true,
                                reversal = profile?.positive == true,
                                cine = profile?.cine == true,
                            )
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.x1)) {
                                if (showNotes) Text("%02dA".format(r * columns + c + 1), color = sheetMuted, style = Silvr.tabular.small)
                                Thumb(item.shot, revisions[item.shot.id] ?: 0, Modifier.fillMaxWidth().aspectRatio(1f))
                                if (showNotes) Text(theme.code, color = sheetMuted, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                            }
                        }
                    }
                }
            }

            OutlinedTextField(
                value = title,
                onValueChange = { if (it.length <= 42) title = it },
                singleLine = true,
                enabled = !exporting,
                label = { Text("Roll title") },
                shape = SilvrShape.Medium,
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Roll title" },
            )

            ChoiceRow("Paper") {
                ConnectedChoice(
                    options = ContactSheetPaper.entries,
                    selected = paper,
                    label = { it.label },
                    onSelect = { next ->
                        paper = next
                        onPaperChanged(next)
                    },
                    description = "Paper",
                    enabled = { !exporting },
                )
            }
            ChoiceRow("Frames across") {
                ConnectedChoice(
                    options = listOf(3, 4),
                    selected = columns,
                    label = { "$it across" },
                    onSelect = { columns = it },
                    description = "Frames across",
                    enabled = { !exporting },
                )
            }
            ListGroup(count = 1) { _, shape ->
                SwitchRow(
                    title = "Frame notes",
                    checked = showNotes,
                    onCheckedChange = { if (!exporting) showNotes = it },
                    shape = shape,
                    description = "Print frame numbers and stock codes beneath each tile.",
                )
            }
        }

        val reducedMotion = rememberReducedMotion()
        Row(
            Modifier
                .fillMaxWidth()
                .padding(bottom = Space.x4),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.x2),
        ) {
            OutlinedButton(
                onClick = { export(share = false) },
                enabled = !exporting,
                shapes = ButtonDefaults.shapes(
                    shape = SilvrShape.Full,
                    pressedShape = if (reducedMotion) SilvrShape.Full else SilvrShape.Medium,
                ),
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = SilvrSize.ButtonHeight)
                    .semantics { contentDescription = "Save the contact sheet" },
            ) {
                Text("Save", style = MaterialTheme.typography.labelLarge)
            }
            Button(
                onClick = { export(share = true) },
                enabled = !exporting,
                shapes = ButtonDefaults.shapes(
                    shape = SilvrShape.Full,
                    pressedShape = if (reducedMotion) SilvrShape.Full else SilvrShape.Medium,
                ),
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = SilvrSize.ButtonHeight)
                    .semantics { contentDescription = "Share the contact sheet" },
            ) {
                Text("Share", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}
