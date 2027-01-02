package icu.samoilov.archiver.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import icu.samoilov.archiver.*
import icu.samoilov.archiver.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.File

@Composable
private fun Choice(label: String, chosen: Boolean, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(chosen, role = Role.RadioButton, onClick = choose),
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton(chosen, null, Modifier.padding(8.dp))
        Text(label)
    }
}

@Composable
internal fun LighterDialog(model: ArchiverModel, files: List<File>) {
    val context = LocalContext.current
    var options by remember(files) { mutableStateOf(PhotoSize()) }
    val current = remember(files) { model.documents.current() }
    val close = { model.lighter = null }
    if (!current()) { LaunchedEffect(Unit) { close() }; return }
    fun make(share: Boolean) {
        close()
        if (current()) model.lighten(files, options, share)
    }
    val count = pluralStringResource(R.plurals.lighter_count, files.size, files.size)
    val estimate by key(files, options) { produceState<Result<Pair<Long, Long>>?>(null) {
        delay(150)
        try { value = Result.success(estimate(files, options)) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { value = Result.failure(e) }
        catch (e: OutOfMemoryError) { value = Result.failure(e) }
    } }
    val sizes = estimate?.getOrNull()
    val settings = @Composable {
        Text(stringResource(R.string.lighter), style = MaterialTheme.typography.titleLarge)
        Text(stringResource(R.string.lighter_side), style = MaterialTheme.typography.labelLarge)
        for (side in listOf(1600, 2560, 0)) {
            val name = if (side == 0) stringResource(R.string.lighter_same) else stringResource(R.string.lighter_pixels, side)
            Choice(name, options.limit == side) { options = options.copy(limit = side) }
        }
        Text(stringResource(R.string.lighter_quality), style = MaterialTheme.typography.labelLarge)
        Choice(stringResource(R.string.lighter_small), options.quality == 70) { options = options.copy(quality = 70) }
        Choice(stringResource(R.string.lighter_normal), options.quality == 85) { options = options.copy(quality = 85) }
    }
    val actions = @Composable {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(options.remove, role = Role.Checkbox) { options = options.copy(remove = it) },
            verticalAlignment = Alignment.CenterVertically) {
            Checkbox(options.remove, null, Modifier.padding(8.dp))
            Text(stringResource(R.string.lighter_remove))
        }
        Text(when {
            estimate == null -> count
            estimate?.exceptionOrNull() is LargePhoto -> stringResource(R.string.lighter_too_large, files.first().name)
            sizes == null -> stringResource(R.string.lighter_failed, files.first().name)
            else -> stringResource(R.string.lighter_estimate, count, size(context, sizes.first), size(context, sizes.second))
        }, Modifier.padding(vertical = 12.dp))
        val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        Button({ make(false) }, button) { Text(stringResource(R.string.lighter_save)) }
        OutlinedButton({ make(true) }, button) { Text(stringResource(R.string.share)) }
        TextButton(close, button) { Text(stringResource(R.string.cancel)) }
    }
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        BoxWithConstraints(Modifier.safeDrawingPadding().padding(12.dp)) {
            val low = maxHeight < 480.dp && maxWidth > maxHeight
            Surface(Modifier.widthIn(max = if (low) 760.dp else 420.dp), shape = MaterialTheme.shapes.extraLarge) {
                val column = Modifier.verticalScroll(rememberScrollState()).padding(16.dp)
                if (low) Row {
                    Column(column.weight(1f)) { settings() }
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp)) { actions() }
                } else Column(column) { settings(); actions() }
            }
        }
    }
}
