@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package icu.samoilov.archiver.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.CarveView
import icu.samoilov.archiver.MendView
import icu.samoilov.archiver.Preview
import icu.samoilov.archiver.R
import icu.samoilov.archiver.engine.Mending

@Composable
internal fun ProtectDialog(model: ArchiverModel, files: List<java.io.File>) {
    val context = LocalContext.current
    var percent by remember { mutableIntStateOf(15) }
    val total by produceState(0L, files) { value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { files.sumOf { it.length() } } }
    val close = { model.rescue.protecting = null }
    AlertDialog(
        onDismissRequest = close, title = { Text(stringResource(R.string.mend_protect)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(pluralStringResource(R.plurals.files, files.size, files.size) + " · " + size(context, total), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(stringResource(R.string.mend_about))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (n in listOf(5, 15, 30, 50)) FilterChip(percent == n, { percent = n }, { Text("$n %") })
                }
                Text(stringResource(R.string.mend_takes, size(context, total * percent / 100)), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton({ model.rescue.protect(files, percent) }) { Text(stringResource(R.string.mend_do)) } },
        dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
internal fun MendScreen(model: ArchiverModel, tool: MendView, snackbar: @Composable () -> Unit) {
    val state = tool.state ?: return
    Scaffold(
        topBar = { Bar(tool.file.name, model.tools::back) },
        bottomBar = {
            val saved = tool.saved
            if (saved != null) Bottom { Button({ model.tools.show(saved) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.mend_open)) } }
            else if (!state.whole && state.written.isEmpty() && (state.can || state.items.any { it.health == Mending.Health.Damaged && it.lost == 0L })) Bottom { Button({ model.rescue.mend(tool) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.mend_mend)) } }
        },
        snackbarHost = snackbar,
    ) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize()) {
            item {
                Column(Modifier.padding(16.dp, 8.dp), Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(when {
                        tool.saved != null -> R.string.mend_saved
                        state.whole -> R.string.mend_whole
                        state.can -> R.string.mend_can
                        else -> R.string.mend_cannot
                    }), style = MaterialTheme.typography.titleMedium, color = if (!state.whole && !state.can && tool.saved == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                    if (!state.whole) Text(stringResource(R.string.mend_blocks, state.needed, state.spare), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
            }
            items(state.items) { item ->
                FileRow(item.name, false, when {
                    item.name in state.written -> stringResource(R.string.mend_done)
                    item.health == Mending.Health.Whole -> stringResource(R.string.mend_ok)
                    item.health == Mending.Health.Missing -> stringResource(R.string.mend_missing)
                    else -> stringResource(R.string.mend_damaged, item.lost, item.slices)
                }) {}
            }
        }
    }
}

@Composable
internal fun CarveScreen(model: ArchiverModel, tool: CarveView, snackbar: @Composable () -> Unit) {
    val context = LocalContext.current
    Scaffold(
        topBar = { Bar(stringResource(R.string.carve_title), model.tools::back) },
        bottomBar = { Bottom { Button({ model.tools.show(tool.folder) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.mend_open)) } } },
        snackbarHost = snackbar,
    ) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize()) {
            item {
                Column(Modifier.padding(16.dp, 8.dp), Arrangement.spacedBy(8.dp)) {
                    Text(pluralStringResource(R.plurals.files, tool.found.size, tool.found.size) + " · " + size(context, tool.found.sumOf { it.size }), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.carve_about), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    if (tool.problems.isNotEmpty()) Text(stringResource(R.string.carve_left, tool.problems.size), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
            }
            items(tool.found) { piece ->
                FileRow(piece.name.substringAfterLast('/').ifEmpty { piece.file }, false, listOfNotNull(piece.file.takeIf { piece.name.isNotEmpty() }, if (piece.whole) null else stringResource(R.string.carve_part)).joinToString(" · "), size = size(context, piece.size)) {
                    val file = tool.folder.resolve(piece.file)
                    if (Preview.shows(file.name)) model.showing.look(file, listOf(file)) else model.tools.show(file)
                }
            }
        }
    }
}
