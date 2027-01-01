@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package icu.samoilov.archiver.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.Parcel
import icu.samoilov.archiver.R
import icu.samoilov.archiver.Tools

@Composable
private fun Part(text: Int) = Text(stringResource(text), Modifier.padding(top = 12.dp).semantics { heading() }, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)

@Composable
private fun Small(text: String) = Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)

@Composable
private fun Check(text: Int, on: Boolean, change: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(on, role = Role.Checkbox, onValueChange = change), verticalAlignment = Alignment.CenterVertically,
) { Checkbox(on, null, Modifier.padding(end = 12.dp)); Text(stringResource(text)) }

@Composable
private fun <T> Chips(options: List<T>, chosen: T, label: @Composable (T) -> String, choose: (T) -> Unit) = FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    for (option in options) FilterChip(option == chosen, { choose(option) }, { Text(label(option)) })
}

@Composable
internal fun ParcelScreen(model: ArchiverModel, tool: Tools.ParcelView, snackbar: @Composable () -> Unit) {
    val context = LocalContext.current
    val tools = model.tools
    val parcel = tool.parcel
    val change = { new: Parcel -> tool.parcel = new }
    var shown by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf<String?>(null) }
    var dropping by remember { mutableStateOf<Parcel?>(null) }
    Scaffold(
        topBar = { Bar(stringResource(R.string.parcel), tools::back) },
        bottomBar = {
            Bottom {
                Buttons(
                    { OutlinedButton({ tools.send(tool, false) }, it, enabled = tool.ready) { Text(stringResource(R.string.save)) } },
                    { Button({ tools.send(tool, true) }, it, enabled = tool.ready) { Text(stringResource(R.string.share)) } },
                )
            }
        },
        snackbarHost = snackbar,
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
            Text(pluralStringResource(R.plurals.files, tool.files.size, tool.files.size) + " · " + size(context, tool.size), color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (tools.recipes.isNotEmpty()) {
                Part(R.string.recipes)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (recipe in tools.recipes) {
                        val fits = recipe.shape != Parcel.Shape.Pdf || tool.allPhotos
                        InputChip(recipe == parcel, { change(recipe) }, { Text(recipe.name) }, enabled = fits, trailingIcon = {
                            IconButton({ dropping = recipe }, Modifier.size(32.dp)) { Icon(Icons.Outlined.Close, stringResource(R.string.recipe_drop, recipe.name), Modifier.size(18.dp)) }
                        })
                    }
                }
            }
            if (tool.photos > 0) {
                Part(R.string.parcel_photos)
                Check(R.string.lighter_remove, parcel.clean) { change(parcel.copy(clean = it)) }
                Chips(listOf(0, 2560, 1600), parcel.side, { if (it == 0) stringResource(R.string.lighter_same) else stringResource(R.string.lighter_pixels, it) }) { change(parcel.copy(side = it)) }
                OutlinedTextField(parcel.mark, { change(parcel.copy(mark = it.filterNot { c -> c < ' ' }.take(80))) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.parcel_mark)) },
                    supportingText = { Text(stringResource(R.string.parcel_mark_text)) }, singleLine = true)
            }
            if (parcel.clean && !tool.allPhotos) Small(stringResource(R.string.parcel_only_photos))
            Part(R.string.parcel_shape)
            Chips(Parcel.Shape.entries.filter { it != Parcel.Shape.Pdf || tool.allPhotos }, parcel.shape, {
                when (it) { Parcel.Shape.Separate -> stringResource(R.string.parcel_separate); Parcel.Shape.Pdf -> "PDF"; Parcel.Shape.Zip -> "ZIP"; Parcel.Shape.Seven -> "7z"; Parcel.Shape.Page -> "HTML" }
            }) { change(parcel.copy(shape = it)) }
            if (parcel.shape == Parcel.Shape.Page) Small(stringResource(R.string.capsule_text))
            if (parcel.archive || parcel.asks) {
                if (parcel.archive) Check(R.string.parcel_password, parcel.locked) { change(parcel.copy(locked = it)) }
                if (parcel.asks) {
                    PasswordField(tool.password, stringResource(R.string.password), shown, { shown = !shown }) { tool.password = it }
                    Small(stringResource(R.string.parcel_password_text))
                }
            }
            if (parcel.shape != Parcel.Shape.Separate || parcel.sums) OutlinedTextField(tool.name, { tool.name = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.name)) }, singleLine = true)
            Part(if (parcel.archive) R.string.parcel_piece else R.string.parcel_limit)
            Chips(listOf(0L, 10_000_000L, 20_000_000L, 50_000_000L, 100_000_000L) + if (parcel.archive) listOf(1_900_000_000L) else emptyList(), parcel.limit, { if (it == 0L) stringResource(if (parcel.archive) R.string.parcel_whole else R.string.parcel_any) else size(context, it) }) { change(parcel.copy(limit = it)) }
            if (parcel.limit > 0) Small(stringResource(if (parcel.archive) R.string.parcel_piece_text else R.string.parcel_limit_text))
            Check(R.string.parcel_sums, parcel.sums) { change(parcel.copy(sums = it)) }
            Check(R.string.card, parcel.card) { change(parcel.copy(card = it)) }
            TextButton({ naming = parcel.name }) { Icon(Icons.Outlined.BookmarkAdd, null); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.recipe_keep)) }
            Spacer(Modifier.height(8.dp))
        }
    }
    naming?.let { name ->
        AlertDialog(
            onDismissRequest = { naming = null }, title = { Text(stringResource(R.string.recipe_keep)) },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { naming = it.filterNot { c -> c < ' ' }.take(30) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.name)) }, singleLine = true)
                Small(stringResource(R.string.recipe_text))
            } },
            confirmButton = { TextButton({ tools.keep(tool, name.trim()); naming = null }, enabled = name.isNotBlank()) { Text(stringResource(R.string.save)) } },
            dismissButton = { TextButton({ naming = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    dropping?.let { Sure(stringResource(R.string.recipe_drop_sure, it.name), R.string.delete, { dropping = null }) { tools.forget(it) } }
}
