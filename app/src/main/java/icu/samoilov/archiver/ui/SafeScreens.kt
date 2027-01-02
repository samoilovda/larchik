@file:OptIn(ExperimentalMaterial3Api::class)

package icu.samoilov.archiver.ui

import android.text.format.DateUtils
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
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
import icu.samoilov.archiver.R
import icu.samoilov.archiver.SafeAsk
import icu.samoilov.archiver.SafeView
import icu.samoilov.archiver.Storage
import icu.samoilov.archiver.engine.SafeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@Composable
private fun Hint(text: String) = Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)

@Composable
internal fun SafeDialogs(model: ArchiverModel) {
    val safes = model.safes
    safes.asking?.let { SafeDialog(model, it) }
    safes.naming?.let { path ->
        val close = { safes.naming = null }
        if (path.isEmpty()) NameDialog(R.string.new_folder, "", close, safes::makeFolder)
        else NameDialog(R.string.rename, path.substringAfterLast('/'), close) { safes.rename(path, it) }
    }
    safes.broken?.let { ask ->
        AlertDialog(
            onDismissRequest = { safes.broken = null }, title = { Text(stringResource(R.string.safe_back_title)) }, text = { Text(stringResource(R.string.safe_back_text)) },
            confirmButton = { TextButton({ safes.goBack(ask) }) { Text(stringResource(R.string.safe_back_do)) } },
            dismissButton = { TextButton({ safes.broken = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    // Names out of a safe are not for the list of recent apps.
    val window = androidx.activity.compose.LocalActivity.current?.window
    val secret = safes.onShow
    DisposableEffect(secret) {
        if (secret) window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE) }
    }
    safes.removing?.let { Sure(stringResource(R.string.safe_remove_sure, it.size), R.string.safe_remove, { safes.removing = null }) { safes.remove(it) } }
}

/** Where to put it and the password, all in one: a safe is opened for this only. */
@Composable
private fun SafeDialog(model: ArchiverModel, ask: SafeAsk) {
    val known by key(ask) { produceState<List<File>?>(null) { value = withContext(Dispatchers.IO) { model.safes.known() } } }
    val all = known ?: return
    var safe by remember(ask) { mutableStateOf(all.firstOrNull()) }
    val first = stringResource(R.string.safe_name)
    var name by remember(ask) { mutableStateOf(first) }
    var password by remember(ask) { mutableStateOf("") }
    var again by remember(ask) { mutableStateOf("") }
    var shown by remember(ask) { mutableStateOf(false) }
    val new = safe == null
    val ready = password.isNotEmpty() && (!new || password == again && Storage.goodName(name.trim()))
    val close = { model.safes.asking = null }
    AlertDialog(
        onDismissRequest = close, title = { Text(stringResource(if (ask.snapshot) R.string.safe_shoot else R.string.safe_add)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                Text(if (ask.snapshot) model.folders.title(ask.files.single()) else pluralStringResource(R.plurals.files, ask.files.size, ask.files.size), color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (all.isNotEmpty()) for (file in all.take(5) + null) Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(safe == file, role = Role.RadioButton) { safe = file }, verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(safe == file, null, Modifier.padding(end = 12.dp))
                    Column { Text(file?.nameWithoutExtension ?: stringResource(R.string.safe_new)); if (file != null) Hint(place(file.parentFile!!)) }
                }
                if (new) OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.name)) }, singleLine = true)
                PasswordField(password, stringResource(R.string.password), shown, { shown = !shown }) { password = it }
                if (new) {
                    PasswordField(again, stringResource(R.string.once_more), shown, mismatch = again.isNotEmpty() && again != password) { again = it }
                    Hint(stringResource(R.string.safe_new_text))
                }
                Hint(stringResource(R.string.safe_trial))
            }
        },
        confirmButton = { TextButton({ model.safes.put(ask, safe, name.trim(), password) }, enabled = ready) { Text(stringResource(if (new) R.string.safe_make else R.string.safe_put_do)) } },
        dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun date(seconds: Long) = DateUtils.formatDateTime(LocalContext.current, seconds * 1000, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_ABBREV_MONTH)

@Composable
internal fun shotTitle(shot: SafeState.Snapshot) = "${shot.label}, ${date(shot.made)}"

@Composable
internal fun SafeScreen(model: ArchiverModel, tool: SafeView, snackbar: @Composable () -> Unit) {
    val context = LocalContext.current
    val safes = model.safes
    var dropping by remember { mutableStateOf<SafeState.Snapshot?>(null) }
    var renewing by remember { mutableStateOf(false) }
    Scaffold(
        topBar = {
            Bar(tool.file.nameWithoutExtension, model.tools::back) {
                More {
                    if (!safes.lent(tool)) item(R.string.safe_password, Icons.Outlined.Key) { renewing = true }
                    item(R.string.safe_test, Icons.Outlined.Verified) { safes.verify(tool) }
                    if (!safes.lent(tool)) item(R.string.safe_compact, Icons.Outlined.Compress) { safes.compact(tool) }
                }
            }
        }, snackbarHost = snackbar,
    ) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize()) {
            item {
                Column(Modifier.padding(16.dp, 8.dp), Arrangement.spacedBy(8.dp)) {
                    tool.info?.let { info ->
                        Text(pluralStringResource(R.plurals.files, info.files.toInt(), info.files.toInt()) + " · " + size(context, info.bytes))
                        Hint(stringResource(R.string.safe_size, size(context, info.size)) + if (info.free > FREE) " " + stringResource(R.string.safe_free, size(context, info.free)) else "")
                    }
                    Hint(stringResource(R.string.safe_trial))
                    if (safes.lent(tool)) Hint(stringResource(R.string.safe_lent))
                    OutlinedButton({ safes.visit(tool, null) }) { Text(stringResource(R.string.safe_now)) }
                    Text(stringResource(R.string.safe_shots), Modifier.padding(top = 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                    if (tool.snapshots?.isEmpty() == true) Hint(stringResource(R.string.safe_no_shots))
                }
            }
            val shots = tool.snapshots.orEmpty()
            itemsIndexed(shots, key = { _, it -> it.number }) { i, shot ->
                // The one before of the same folder: what has changed since.
                val older = shots.drop(i + 1).firstOrNull { it.label == shot.label }
                ListItem(
                    { Text(shotTitle(shot)) },
                    supportingContent = { Text(pluralStringResource(R.plurals.files, shot.files.toInt(), shot.files.toInt()) + " · " + size(context, shot.bytes) + if (shot.missed > 0) " · " + stringResource(R.string.safe_shot_missed, shot.missed.toInt()) else "") },
                    leadingContent = { Icon(Icons.Outlined.PhotoCamera, null) },
                    trailingContent = {
                        More {
                            item(R.string.open, Icons.Outlined.FolderOpen) { safes.visit(tool, shot) }
                            if (older != null) item(R.string.safe_changes, Icons.Outlined.Difference) { safes.compare(tool, older, shot) }
                            if (!safes.lent(tool)) item(R.string.safe_forget, Icons.Outlined.DeleteOutline) { dropping = shot }
                        }
                    },
                )
            }
        }
    }
    dropping?.let { Sure(stringResource(R.string.safe_forget_sure, shotTitle(it)), R.string.safe_forget, { dropping = null }) { safes.forget(tool, it) } }
    if (renewing) Renew({ renewing = false }) { old, new, all -> safes.password(tool, old, new, all) }
    tool.changes?.let { (shot, changes) ->
        AlertDialog(
            onDismissRequest = { tool.changes = null }, title = { Text(shotTitle(shot)) },
            text = {
                LazyColumn(Modifier.heightIn(max = 400.dp)) {
                    item { Hint(stringResource(R.string.safe_by_name, shot.label)) }
                    if (changes.isEmpty()) item { Text(stringResource(R.string.safe_same), Modifier.padding(top = 8.dp)) }
                    items(changes.take(MOST)) { Text("${when (it.sign) { '+' -> "+"; '-' -> "−"; else -> "~" }} ${it.path}", Modifier.padding(vertical = 4.dp), style = MaterialTheme.typography.bodyMedium) }
                    if (changes.size > MOST) item { Text(stringResource(R.string.more, changes.size - MOST)) }
                }
            },
            confirmButton = { TextButton({ tool.changes = null }) { Text(stringResource(R.string.ok)) } },
        )
    }
}

@Composable
private fun Renew(close: () -> Unit, act: (String, String, Boolean) -> Unit) {
    var old by remember { mutableStateOf("") }
    var new by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    var all by remember { mutableStateOf(false) }
    var shown by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = close, title = { Text(stringResource(R.string.safe_password)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                PasswordField(old, stringResource(R.string.safe_password_old), shown, { shown = !shown }) { old = it }
                PasswordField(new, stringResource(R.string.safe_password_new), shown) { new = it }
                PasswordField(again, stringResource(R.string.once_more), shown, mismatch = again.isNotEmpty() && again != new) { again = it }
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(all, role = Role.Checkbox) { all = it }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(all, null, Modifier.padding(end = 12.dp))
                    Text(stringResource(R.string.safe_password_all))
                }
                Hint(stringResource(R.string.safe_password_text))
            }
        },
        confirmButton = { TextButton({ close(); act(old, new, all) }, enabled = old.isNotEmpty() && new.isNotEmpty() && new == again) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } },
    )
}

private const val MOST = 500
/** Less than this is not worth telling. */
private const val FREE = 1_000_000L
