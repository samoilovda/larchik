@file:OptIn(ExperimentalMaterial3Api::class)

package icu.samoilov.archiver.ui

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.R
import icu.samoilov.archiver.Storage
import icu.samoilov.archiver.engine.Entry
import icu.samoilov.archiver.engine.Listing
import icu.samoilov.archiver.engine.NameEncoding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** How many files the result shows. */
private const val FIRST = 5
/** More finds than this help nobody. */
private const val FOUND = 500

/** Archives first: people come here with one they have just been sent. */
@Composable
fun HomeScreen(model: ArchiverModel, snackbar: @Composable () -> Unit) = Scaffold(
    topBar = {
        if (model.selected.isNotEmpty()) PickedBar(model, model.recent.orEmpty().map { it.file.path })
        else Bar(stringResource(R.string.app_name), null) {
            DetailsButton(model.detailed, model::showDetails)
            IconButton({ model.about = true }) { Icon(Icons.Outlined.Info, stringResource(R.string.about)) }
        }
    },
    bottomBar = {
        if (model.selected.isNotEmpty()) Bottom {
            Button(model::extractSelected, Modifier.fillMaxWidth()) { Text(stringResource(R.string.extract_selected, model.selected.size)) }
        } else Bottom {
            Buttons(
                { OutlinedButton({ model.browse() }, it) { Text(stringResource(R.string.all_files)) } },
                { Button({ model.browse(choose = true) }, it) { Text(stringResource(R.string.compress_files)) } },
            )
        }
    },
    snackbarHost = snackbar,
) { padding ->
    val context = LocalContext.current
    val recent = model.recent
    val detailed = model.detailed
    when {
        recent == null -> {}
        recent.isEmpty() -> Column(Modifier.padding(padding).fillMaxSize().padding(32.dp), Arrangement.spacedBy(16.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
            Mark()
            Text(stringResource(R.string.no_archives), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        else -> LazyColumn(Modifier.padding(padding).fillMaxSize(), model.list("")) {
            item {
                if (detailed) Summary(stringResource(R.string.sum_archives, recent.size) + " · " + size(context, recent.sumOf { it.file.length() }))
            }
            val now = System.currentTimeMillis()
            for ((age, found) in recent.groupBy { Storage.age(it.added, now) }) {
            item(age) { Text(stringResource(when (age) { Storage.Age.Today -> R.string.today; Storage.Age.Week -> R.string.this_week; Storage.Age.Earlier -> R.string.earlier }), Modifier.padding(16.dp, 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary) }
            items(found, key = { it.file.path }) { (file, added) ->
                val from = if (detailed) exactDate(added) + " · " + place(file.parentFile!!) else file.parentFile?.name.orEmpty() + " · " + date(context, added)
                FileRow(file.name, false, from, if (detailed) number(file.length()) else size(context, file.length()), detailed = detailed,
                    picked = if (model.selected.isNotEmpty()) file.path in model.selected else null, onPick = { model.toggle(file.path) },
                ) { if (model.selected.isNotEmpty()) model.toggle(file.path) else model.openArchive(file) }
            }
            }
        }
    }
}

@Composable
fun ArchiveScreen(model: ArchiverModel, open: ArchiverModel.OpenArchive, snackbar: @Composable () -> Unit) {
    val context = LocalContext.current
    val detailed = model.detailed
    var finding by remember(open.source) { mutableStateOf<String?>(null) }
    val wanted = finding?.trim().orEmpty()
    val shown = remember(open, model.order, wanted) {
        if (wanted.isEmpty()) open.shown(model.order)
        else open.content.entries.asSequence().filter { !it.isFolder && it.path.substringAfterLast('/').contains(wanted, ignoreCase = true) }.take(FOUND).toList()
    }
    val totals = remember(open) { Listing.totals(open.content.entries, open.path) }
    val target = remember(open, model.selected) { model.destination(open, model.selected) }
    val picking = model.selected.isNotEmpty()
    Scaffold(
        topBar = {
            if (picking) PickedBar(model, shown.map { it.path })
            else Bar(open.path.substringAfterLast('/').ifEmpty { open.source.name }, { model.back() }) {
                IconButton({ finding = if (finding == null) "" else null }) { Icon(if (finding == null) Icons.Outlined.Search else Icons.Outlined.SearchOff, stringResource(if (finding == null) R.string.find else R.string.stop_finding)) }
                OrderButton(model.order, model::sortBy)
                DetailsButton(detailed, model::showDetails)
                More { item(R.string.test, Icons.Outlined.Verified) { model.test() } }
            }
        },
        bottomBar = {
            val where = @Composable { modifier: Modifier -> Where(target, modifier, model.hasAccess, model::pickFolder) }
            val extract = @Composable { modifier: Modifier ->
                Button({ model.extract() }, modifier) { Text(if (picking) stringResource(R.string.extract_selected, model.selected.size) else stringResource(R.string.extract_all)) }
            }
            Bottom {
                if (largeText()) { where(Modifier.fillMaxWidth()); extract(Modifier.fillMaxWidth()) }
                else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) { where(Modifier.weight(1f)); extract(Modifier) }
            }
        },
        snackbarHost = snackbar,
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            finding?.let { text ->
                val focus = remember { FocusRequester() }
                LaunchedEffect(Unit) { focus.requestFocus() }
                OutlinedTextField(text, { finding = it }, Modifier.fillMaxWidth().padding(16.dp, 4.dp).focusRequester(focus), placeholder = { Text(stringResource(R.string.find)) }, singleLine = true)
            }
            if (open.path.isNotEmpty() && wanted.isEmpty()) {
                val names = open.path.split('/').dropLast(1)
                Crumbs(listOf(open.source.name to { model.goTo("") }) + names.mapIndexed { i, name -> name to { model.goTo(names.take(i + 1).joinToString("/")) } })
            }
            open.content.encoding?.let {
                // One under the other when they do not fit: past the edge nobody would look for the button.
                FlowRow {
                    Encodings(it, open.content.sample, R.string.names, R.string.names_title, model::chooseEncoding)
                    AssistChip(model::askRenew, { Text(stringResource(R.string.renew)) }, Modifier.padding(horizontal = 16.dp))
                }
            }
            if (detailed) Summary(remember(open.content) { summary(context, open.source, open.content.entries) })
            if (shown.isEmpty()) Nothing(stringResource(if (wanted.isEmpty()) R.string.empty else R.string.not_found), Modifier)
            else key(open.source, open.path, wanted) {
                LazyColumn(Modifier.fillMaxSize(), if (wanted.isEmpty()) model.list("${open.source}/${open.path}") else rememberLazyListState()) {
                    items(shown, key = { it.path }) { entry ->
                        val inside = totals[entry.path]
                        val bytes = if (entry.isFolder) inside?.size else entry.size
                        FileRow(
                            entry.path.substringAfterLast('/'), entry.isFolder,
                            details = when {
                                entry.isFolder -> (inside?.files ?: 0).let { pluralStringResource(R.plurals.files, it, it) }
                                wanted.isNotEmpty() -> entry.path.substringBeforeLast('/', "")
                                detailed -> facts(entry)
                                else -> entry.modified.orEmpty()
                            },
                            size = if (bytes == null || entry.isFolder && !detailed) "" else if (detailed) number(bytes) else size(context, bytes),
                            locked = entry.encrypted, detailed = detailed, picked = if (picking) model.isPicked(entry.path) else null, onPick = { model.toggle(entry.path) },
                        ) { if (picking) model.toggle(entry.path) else model.openEntry(entry, shown) }
                    }
                }
            }
        }
    }
}

/** Where the files go, and a way to change it. Without the access to all files there is only one place. */
@Composable
fun Where(target: File, modifier: Modifier, changeable: Boolean, change: () -> Unit) =
    Column(modifier.clip(MaterialTheme.shapes.small).clickable(changeable, role = Role.Button, onClick = change).heightIn(min = 48.dp).padding(4.dp), Arrangement.Center) {
        Text(stringResource(R.string.goes_to, place(target)), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
        if (changeable) Text(stringResource(R.string.another_folder), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    }

/** 2026-12-30 19:22 · 28% · Deflate · 1A2B3C4D */
private fun facts(entry: Entry): String {
    val size = entry.size ?: 0
    return listOfNotNull(entry.modified, entry.packed?.takeIf { size > 0 }?.let { "${it * 100 / size}%" }, entry.method, entry.crc).joinToString(" · ")
}

/** 7Z · 311 · 19 MB → 6 MB · 32% · LZMA2 */
private fun summary(context: Context, source: File, entries: List<Entry>): String {
    val files = entries.filter { !it.isFolder }
    val size = files.sumOf { it.size ?: 0 }
    val packed = source.length()
    return listOfNotNull(
        source.extension.uppercase().ifEmpty { null }, context.getString(R.string.sum_files, files.size), size(context, size) + " → " + size(context, packed),
        if (size > 0) "${packed * 100 / size}%" else null, files.mapNotNull { it.method }.distinct().take(3).joinToString(", ").ifEmpty { null },
    ).joinToString(" · ")
}

/** Shows a name or a line from this very archive in every encoding: the right one is the one that reads. */
@Composable
fun Encodings(current: NameEncoding, sample: String?, @StringRes label: Int, @StringRes title: Int, choose: (NameEncoding) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.padding(horizontal = 16.dp)) {
        AssistChip({ open = true }, { Text(stringResource(label, current.label)) }, leadingIcon = { Icon(Icons.Outlined.Translate, null, Modifier.size(18.dp)) })
    }
    if (open) ModalBottomSheet({ open = false }) {
        val options = remember(sample) {
            NameEncoding.available.map { it to sample?.let(it::read) }.sortedBy { (encoding, text) -> if (encoding == current) 0 else if (text != null && '\uFFFD' in text) 2 else 1 }
        }
        Text(stringResource(title), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.titleLarge)
        if (sample != null) Text(stringResource(R.string.names_hint), Modifier.padding(16.dp, 4.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn {
            items(options) { (encoding, text) ->
                Row(
                    Modifier.fillMaxWidth().selectable(encoding == current, role = Role.RadioButton) { open = false; if (encoding != current) choose(encoding) }.heightIn(min = 56.dp).padding(16.dp, 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        if (text != null) Text(text, maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
                        Text(encoding.label, style = if (text == null) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (encoding == current) Icon(Icons.Outlined.Check, null, tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

@Composable
fun PickerScreen(model: ArchiverModel, picker: ArchiverModel.Picker, snackbar: @Composable () -> Unit) {
    var naming by remember { mutableStateOf(false) }
    Scaffold(
        topBar = {
            Bar(model.title(picker.folder), { model.back() }) {
                IconButton({ naming = true }) { Icon(Icons.Outlined.CreateNewFolder, stringResource(R.string.new_folder)) }
            }
        },
        bottomBar = {
            Bottom {
                Buttons(
                    { OutlinedButton(model::cancelPicking, it) { Text(stringResource(R.string.cancel)) } },
                    { Button(model::placeHere, it) { Text(stringResource(if (model.creating != null) R.string.this_folder else R.string.extract_here)) } },
                )
            }
        },
        snackbarHost = snackbar,
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (picker.folder != model.root) Crumbs(generateSequence(model.up(picker.folder), model::up).toList().asReversed().map { up -> model.title(up) to { model.pickIn(up) } })
            else if (model.quick.isNotEmpty()) QuickFolders(model.quick, model::pickIn)
            if (picker.folders.isEmpty()) Nothing(stringResource(R.string.no_folders), Modifier)
            else LazyColumn(Modifier.fillMaxSize()) {
                items(picker.folders, key = { it.path }) { FileRow(model.title(it), true, "", card = model.cards.any { card -> card.folder == it }) { model.pickIn(it) } }
            }
        }
    }
    if (naming) {
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { naming = false },
            title = { Text(stringResource(R.string.new_folder)) },
            text = { OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.name)) }, singleLine = true) },
            confirmButton = { TextButton({ naming = false; model.newFolder(name.trim()) }, enabled = goodName(name)) { Text(stringResource(R.string.ok)) } },
            dismissButton = { TextButton({ naming = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
fun ResultScreen(model: ArchiverModel, result: ArchiverModel.Result, snackbar: @Composable () -> Unit) {
    var deleting by remember { mutableStateOf(false) }
    val context = LocalContext.current
    Scaffold(
        topBar = { Bar("", { model.back() }) },
        bottomBar = {
            Bottom {
                val folder = @Composable { modifier: Modifier -> Button(model::openPlace, modifier) { Text(stringResource(R.string.open_folder)) } }
                if (result.files.size in 1..ArchiverModel.SHARED) Buttons({ OutlinedButton(model::share, it) { Text(stringResource(R.string.share)) } }, folder)
                else folder(Modifier.fillMaxWidth())
                if (result.archives.isNotEmpty()) TextButton({ deleting = true }, Modifier.fillMaxWidth()) { Text(stringResource(if (result.archives.size > 1) R.string.delete_archives else R.string.delete_archive), color = MaterialTheme.colorScheme.error) }
            }
        },
        snackbarHost = snackbar,
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()), Arrangement.Center) {
        Column(Modifier.fillMaxWidth().padding(24.dp), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally) {
            // How to open the pieces of a new archive is advice, not trouble.
            val whole = result.note == null || result.created
            Icon(if (whole) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline, null, Modifier.size(56.dp), if (whole) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary)
            Text(
                if (result.created) stringResource(R.string.created) else pluralStringResource(R.plurals.extracted, result.files.size, result.files.size),
                style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center,
            )
            result.done?.let { (done, all) -> Text(stringResource(R.string.archives_done, done, all)) }
            Text(place(result.place), textAlign = TextAlign.Center)
            if (result.created) Text(size(context, result.files.sumOf { it.length() }), color = MaterialTheme.colorScheme.onSurfaceVariant)
            result.note?.let { Text(it, Modifier.padding(top = 8.dp), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
            // What people came for is one tap away.
            if (!result.created) {
                result.files.take(FIRST).forEach { file ->
                    val folder = file.parentFile!!.toRelativeString(result.place)
                    FileRow(file.name, false, folder, size(context, file.length())) { model.openResult(file) }
                }
                if (result.files.size > FIRST) Text(stringResource(R.string.more, result.files.size - FIRST), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    val archives = result.archives
    if (deleting && archives.isNotEmpty()) AlertDialog(
        onDismissRequest = { deleting = false },
        title = { Text(size(context, archives.sumOf { it.length() }).let { size -> archives.singleOrNull()?.let { stringResource(R.string.delete_sure, "${it.name} ($size)") } ?: stringResource(R.string.delete_all_sure, archives.size, size) }) },
        text = { Text(stringResource(R.string.delete_forever)) },
        confirmButton = { TextButton({ deleting = false; model.deleteArchives() }) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton({ deleting = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
fun AboutScreen(back: () -> Unit) {
    val context = LocalContext.current
    val sections by produceState(emptyList<Pair<String, String>>()) {
        value = withContext(Dispatchers.IO) {
            context.assets.open("licenses.txt").bufferedReader().readText().removePrefix("=== ").split("\n=== ").map { it.substringBefore('\n') to it.substringAfter('\n').trim() }
        }
    }
    var shown by remember { mutableStateOf<String?>(null) }
    Scaffold(topBar = { Bar(stringResource(R.string.about), back) }) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize()) {
            item {
                Column(Modifier.padding(16.dp), Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall)
                    Text(stringResource(R.string.version, remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }))
                    Text(stringResource(R.string.licenses), Modifier.padding(top = 16.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                }
            }
            items(sections) { (title, text) ->
                Column(Modifier.fillMaxWidth().clickable(role = Role.Button) { shown = if (shown == title) null else title }) {
                    Text(title, Modifier.heightIn(min = 48.dp).wrapContentHeight().padding(16.dp, 8.dp))
                    if (shown == title) Text(text, Modifier.padding(16.dp, 0.dp, 16.dp, 16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    HorizontalDivider()
                }
            }
        }
    }
}
